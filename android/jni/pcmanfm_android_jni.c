/*
 * pcmanfm_android_jni.c
 *
 * Native C core & JNI bridge for PCManFM Android (backed by headless libfm 1.4.x + GLib/GIO).
 * Full PCManFM 1.4.0 feature set:
 *   - v1 observability: stdout/stderr pipe -> logcat + pcmanfm-last.log (rotated to pcmanfm-prev.log)
 *     and ARM64 ucontext_t crash handler (PC/LR/dladdr/Insn -> pcmanfm-crash.log)
 *   - libfm directory listing, file ops (copy/move/delete/rename/mkdir/symlink/chmod),
 *     XDG Trash (trash/list/restore/empty), recursive search, properties,
 *     bookmarks (list/add/remove/rename), and full pcmanfm.conf persistence.
 */

#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>
#include <dirent.h>
#include <pwd.h>
#include <grp.h>

#include <glib.h>
#include <gio/gio.h>
#include <libfm-1.0/fm.h>

#define LOG_TAG "PCManFM"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static pthread_mutex_t g_init_mutex = PTHREAD_MUTEX_INITIALIZER;
static gboolean g_initialized = FALSE;
static char g_files_dir[1024] = {0};
static char g_cache_dir[1024] = {0};
static char g_ext_files_dir[1024] = {0};
static char g_crash_log_path[1280] = {0};
static char g_last_log_path[1280] = {0};
static char g_prev_log_path[1280] = {0};
static char g_config_path[1280] = {0};
static char g_trash_files_dir[1280] = {0};
static char g_trash_info_dir[1280] = {0};
static int g_log_fd = -1;
static int g_stdio_pipe[2] = {-1, -1};
static FmBookmarks *g_bookmarks = NULL;

/* ============================================================================
 * 1. v1 Observability: stdout/stderr Tee + ucontext ARM64 Crash Handler
 * ============================================================================ */

static void *stdio_redirect_thread(void *arg) {
    (void)arg;
    char buf[2048];
    ssize_t n;
    while ((n = read(g_stdio_pipe[0], buf, sizeof(buf) - 1)) > 0) {
        buf[n] = '\0';
        if (g_log_fd >= 0) {
            (void)write(g_log_fd, buf, (size_t)n);
        }
        char *p = buf;
        while (*p) {
            char *nl = strchr(p, '\n');
            if (nl) *nl = '\0';
            if (*p) {
                __android_log_print(ANDROID_LOG_INFO, LOG_TAG, "%s", p);
            }
            if (!nl) break;
            p = nl + 1;
        }
    }
    return NULL;
}

static void setup_stdio_logging(const char *log_dir) {
    snprintf(g_last_log_path, sizeof(g_last_log_path), "%s/pcmanfm-last.log", log_dir);
    snprintf(g_prev_log_path, sizeof(g_prev_log_path), "%s/pcmanfm-prev.log", log_dir);
    snprintf(g_crash_log_path, sizeof(g_crash_log_path), "%s/pcmanfm-crash.log", log_dir);

    struct stat st;
    if (stat(g_last_log_path, &st) == 0 && st.st_size > 0) {
        unlink(g_prev_log_path);
        rename(g_last_log_path, g_prev_log_path);
    }

    g_log_fd = open(g_last_log_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (pipe(g_stdio_pipe) == 0) {
        dup2(g_stdio_pipe[1], STDOUT_FILENO);
        dup2(g_stdio_pipe[1], STDERR_FILENO);
        setvbuf(stdout, NULL, _IOLBF, 0);
        setvbuf(stderr, NULL, _IONBF, 0);
        pthread_t tid;
        if (pthread_create(&tid, NULL, stdio_redirect_thread, NULL) == 0) {
            pthread_detach(tid);
        }
    }
}

static void crash_signal_handler(int sig, siginfo_t *info, void *uctx) {
    char msg[2048];
    int len = 0;
    uintptr_t pc = 0, lr = 0;
    uint32_t insn = 0;

#if defined(__aarch64__)
    if (uctx) {
        ucontext_t *uc = (ucontext_t *)uctx;
        pc = (uintptr_t)uc->uc_mcontext.pc;
        lr = (uintptr_t)uc->uc_mcontext.regs[30];
        if (pc >= 0x10000 && (pc & 3) == 0) {
            insn = *(const uint32_t *)pc;
        }
    }
#endif

    Dl_info pc_dl = {0}, lr_dl = {0};
    dladdr((void *)pc, &pc_dl);
    dladdr((void *)lr, &lr_dl);

    uintptr_t pc_off = pc_dl.dli_fbase ? (pc - (uintptr_t)pc_dl.dli_fbase) : 0;
    uintptr_t lr_off = lr_dl.dli_fbase ? (lr - (uintptr_t)lr_dl.dli_fbase) : 0;

    len = snprintf(
        msg, sizeof(msg),
        "Native crash caught!\n"
        "Signal: %d\n"
        "Code: %d\n"
        "Fault addr: %p\n"
        "PC: 0x%lx (off=0x%lx, mod=%s, sym=%s)\n"
        "LR: 0x%lx (off=0x%lx, mod=%s, sym=%s)\n"
        "Insn: 0x%08x\n",
        sig,
        info ? info->si_code : 0,
        info ? info->si_addr : NULL,
        (unsigned long)pc, (unsigned long)pc_off,
        pc_dl.dli_fname ? pc_dl.dli_fname : "(none)",
        pc_dl.dli_sname ? pc_dl.dli_sname : "(none)",
        (unsigned long)lr, (unsigned long)lr_off,
        lr_dl.dli_fname ? lr_dl.dli_fname : "(none)",
        lr_dl.dli_sname ? lr_dl.dli_sname : "(none)",
        insn
    );

    if (len > 0) {
        if (g_crash_log_path[0]) {
            int fd = open(g_crash_log_path, O_WRONLY | O_CREAT | O_TRUNC, 0644);
            if (fd >= 0) {
                (void)write(fd, msg, (size_t)len);
                fsync(fd);
                close(fd);
            }
        }
        if (g_log_fd >= 0) {
            (void)write(g_log_fd, msg, (size_t)len);
        }
        __android_log_print(ANDROID_LOG_FATAL, LOG_TAG, "%s", msg);
    }

    signal(sig, SIG_DFL);
    raise(sig);
}

static void install_crash_handlers(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = crash_signal_handler;
    sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigemptyset(&sa.sa_mask);
    int sigs[] = {SIGSEGV, SIGILL, SIGABRT, SIGBUS, SIGFPE};
    for (size_t i = 0; i < sizeof(sigs) / sizeof(sigs[0]); i++) {
        sigaction(sigs[i], &sa, NULL);
    }
}

/* ============================================================================
 * 2. Helpers
 * ============================================================================ */

static void format_permissions(mode_t mode, char out[11]) {
    out[0] = S_ISDIR(mode) ? 'd' :
             S_ISLNK(mode) ? 'l' :
             S_ISCHR(mode) ? 'c' :
             S_ISBLK(mode) ? 'b' :
             S_ISFIFO(mode) ? 'p' :
             S_ISSOCK(mode) ? 's' : '-';
    out[1] = (mode & S_IRUSR) ? 'r' : '-';
    out[2] = (mode & S_IWUSR) ? 'w' : '-';
    out[3] = (mode & S_IXUSR) ? 'x' : '-';
    out[4] = (mode & S_IRGRP) ? 'r' : '-';
    out[5] = (mode & S_IWGRP) ? 'w' : '-';
    out[6] = (mode & S_IXGRP) ? 'x' : '-';
    out[7] = (mode & S_IROTH) ? 'r' : '-';
    out[8] = (mode & S_IWOTH) ? 'w' : '-';
    out[9] = (mode & S_IXOTH) ? 'x' : '-';
    out[10] = '\0';
}

static void append_sanitized(GString *gs, const char *s) {
    if (!s) return;
    for (const char *p = s; *p; p++) {
        if (*p == '\t' || *p == '\n' || *p == '\r') {
            g_string_append_c(gs, ' ');
        } else {
            g_string_append_c(gs, *p);
        }
    }
}

static char *format_entry_row(const char *name, const char *full_path,
                              gboolean is_dir, goffset size, gint64 mtime,
                              const char *mime_type, const char *mime_desc,
                              gboolean is_hidden, gboolean is_symlink,
                              const char *link_target, const char *perm,
                              unsigned int mode_octal) {
    GString *gs = g_string_sized_new(256);
    append_sanitized(gs, name);
    g_string_append_c(gs, '\t');
    append_sanitized(gs, full_path);
    g_string_append_c(gs, '\t');
    g_string_append_c(gs, is_dir ? '1' : '0');
    g_string_append_c(gs, '\t');
    g_string_append_printf(gs, "%lld", (long long)size);
    g_string_append_c(gs, '\t');
    g_string_append_printf(gs, "%lld", (long long)mtime);
    g_string_append_c(gs, '\t');
    append_sanitized(gs, mime_type ? mime_type : "application/octet-stream");
    g_string_append_c(gs, '\t');
    append_sanitized(gs, mime_desc ? mime_desc : "");
    g_string_append_c(gs, '\t');
    g_string_append_c(gs, is_hidden ? '1' : '0');
    g_string_append_c(gs, '\t');
    g_string_append_c(gs, is_symlink ? '1' : '0');
    g_string_append_c(gs, '\t');
    append_sanitized(gs, link_target ? link_target : "");
    g_string_append_c(gs, '\t');
    append_sanitized(gs, perm ? perm : "----------");
    g_string_append_c(gs, '\t');
    g_string_append_printf(gs, "%u", mode_octal & 07777);
    return g_string_free(gs, FALSE);
}

static jobjectArray ptr_array_to_jstring_array(JNIEnv *env, GPtrArray *arr) {
    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray result = (*env)->NewObjectArray(env, (jsize)arr->len, str_cls, NULL);
    for (guint i = 0; i < arr->len; i++) {
        const char *s = (const char *)g_ptr_array_index(arr, i);
        jstring jstr = (*env)->NewStringUTF(env, s ? s : "");
        (*env)->SetObjectArrayElement(env, result, (jsize)i, jstr);
        (*env)->DeleteLocalRef(env, jstr);
    }
    (*env)->DeleteLocalRef(env, str_cls);
    return result;
}

/* ============================================================================
 * 3. JNI: Initialization
 * ============================================================================ */

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeInit(
    JNIEnv *env, jclass clazz,
    jstring jFilesDir, jstring jCacheDir, jstring jExtFilesDir)
{
    (void)clazz;
    pthread_mutex_lock(&g_init_mutex);
    if (!g_initialized) {
        const char *files_dir = (*env)->GetStringUTFChars(env, jFilesDir, NULL);
        const char *cache_dir = (*env)->GetStringUTFChars(env, jCacheDir, NULL);
        const char *ext_dir   = (*env)->GetStringUTFChars(env, jExtFilesDir, NULL);

        snprintf(g_files_dir, sizeof(g_files_dir), "%s", files_dir ? files_dir : "/data/local/tmp");
        snprintf(g_cache_dir, sizeof(g_cache_dir), "%s", cache_dir ? cache_dir : "/data/local/tmp");
        snprintf(g_ext_files_dir, sizeof(g_ext_files_dir), "%s",
                 (ext_dir && ext_dir[0]) ? ext_dir : g_files_dir);

        if (files_dir) (*env)->ReleaseStringUTFChars(env, jFilesDir, files_dir);
        if (cache_dir) (*env)->ReleaseStringUTFChars(env, jCacheDir, cache_dir);
        if (ext_dir)   (*env)->ReleaseStringUTFChars(env, jExtFilesDir, ext_dir);

        setup_stdio_logging(g_ext_files_dir);
        install_crash_handlers();

        char xdg_config[1152], xdg_cache[1152], xdg_data[1152], pcmanfm_cfg_dir[1200], templates_dir[1152];
        snprintf(xdg_config, sizeof(xdg_config), "%s/config", g_files_dir);
        snprintf(xdg_cache, sizeof(xdg_cache), "%s/xdg_cache", g_cache_dir);
        snprintf(xdg_data, sizeof(xdg_data), "%s/data", g_files_dir);
        snprintf(pcmanfm_cfg_dir, sizeof(pcmanfm_cfg_dir), "%s/pcmanfm/default", xdg_config);
        snprintf(g_config_path, sizeof(g_config_path), "%s/pcmanfm.conf", pcmanfm_cfg_dir);
        snprintf(templates_dir, sizeof(templates_dir), "%s/Templates", g_files_dir);
        snprintf(g_trash_files_dir, sizeof(g_trash_files_dir), "%s/Trash/files", xdg_data);
        snprintf(g_trash_info_dir, sizeof(g_trash_info_dir), "%s/Trash/info", xdg_data);

        g_mkdir_with_parents(xdg_config, 0755);
        g_mkdir_with_parents(xdg_cache, 0755);
        g_mkdir_with_parents(xdg_data, 0755);
        g_mkdir_with_parents(pcmanfm_cfg_dir, 0755);
        g_mkdir_with_parents(templates_dir, 0755);
        g_mkdir_with_parents(g_trash_files_dir, 0755);
        g_mkdir_with_parents(g_trash_info_dir, 0755);

        setenv("HOME", g_files_dir, 1);
        setenv("XDG_CONFIG_HOME", xdg_config, 1);
        setenv("XDG_CACHE_HOME", xdg_cache, 1);
        setenv("XDG_DATA_HOME", xdg_data, 1);
        setenv("TMPDIR", g_cache_dir, 1);

        printf("=== PCManFM Android Native Core Init ===\n");
        printf("libfm version: %s\n", fm_version());
        printf("GLib version: %u.%u.%u\n", glib_major_version, glib_minor_version, glib_micro_version);
        printf("HOME=%s\n", g_files_dir);
        printf("XDG_CONFIG_HOME=%s\n", xdg_config);
        printf("Trash=%s/Trash\n", xdg_data);

        if (!fm_init(NULL)) {
            ALOGE("fm_init(NULL) failed!");
        } else {
            printf("fm_init(NULL) succeeded\n");
        }

        g_bookmarks = fm_bookmarks_dup();
        g_initialized = TRUE;
    }
    pthread_mutex_unlock(&g_init_mutex);

    char ver[128];
    snprintf(ver, sizeof(ver), "PCManFM 1.4.0 / libfm %s (GLib %u.%u.%u)",
             fm_version(), glib_major_version, glib_minor_version, glib_micro_version);
    return (*env)->NewStringUTF(env, ver);
}

/* ============================================================================
 * 4. JNI: Directory Listing (libfm FmDirListJob)
 * ============================================================================ */

JNIEXPORT jobjectArray JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeListDir(
    JNIEnv *env, jclass clazz, jstring jDirPath, jboolean showHidden)
{
    (void)clazz;
    const char *dir_path = (*env)->GetStringUTFChars(env, jDirPath, NULL);
    if (!dir_path) return NULL;

    GPtrArray *rows = g_ptr_array_new_with_free_func(g_free);

    FmPath *fm_dir = fm_path_new_for_path(dir_path);
    FmDirListJob *job = fm_dir_list_job_new2(fm_dir, FM_DIR_LIST_JOB_FAST);
    gboolean ok = fm_job_run_sync(FM_JOB(job));

    if (ok) {
        FmFileInfoList *files = fm_dir_list_job_get_files(job);
        if (files) {
            GList *l;
            for (l = fm_file_info_list_peek_head_link(files); l; l = l->next) {
                FmFileInfo *fi = (FmFileInfo *)l->data;
                if (!fi) continue;
                const char *name = fm_file_info_get_name(fi);
                if (!name || strcmp(name, ".") == 0 || strcmp(name, "..") == 0) continue;

                gboolean hidden = fm_file_info_is_hidden(fi) || name[0] == '.';
                if (!showHidden && hidden) continue;

                FmPath *fp = fm_file_info_get_path(fi);
                char *full_path = fp ? fm_path_to_str(fp) : g_build_filename(dir_path, name, NULL);
                gboolean is_dir = fm_file_info_is_dir(fi);
                gboolean is_symlink = fm_file_info_is_symlink(fi);
                const char *target = is_symlink ? fm_file_info_get_target(fi) : "";
                goffset size = fm_file_info_get_size(fi);
                gint64 mtime = (gint64)fm_file_info_get_mtime(fi);
                FmMimeType *mt = fm_file_info_get_mime_type(fi);
                const char *mime_type = mt ? fm_mime_type_get_type(mt) :
                                        (is_dir ? "inode/directory" : "application/octet-stream");
                const char *mime_desc = mt ? fm_mime_type_get_desc(mt) : "";

                mode_t mode = fm_file_info_get_mode(fi);
                char perm[11] = "----------";
                format_permissions(mode, perm);

                char *row = format_entry_row(
                    name, full_path, is_dir, size, mtime,
                    mime_type, mime_desc, hidden, is_symlink, target, perm, (unsigned int)mode);
                g_ptr_array_add(rows, row);
                g_free(full_path);
            }
        }
    } else {
        DIR *d = opendir(dir_path);
        if (d) {
            struct dirent *de;
            while ((de = readdir(d)) != NULL) {
                if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
                gboolean hidden = (de->d_name[0] == '.');
                if (!showHidden && hidden) continue;

                char *full_path = g_build_filename(dir_path, de->d_name, NULL);
                struct stat st;
                gboolean is_symlink = FALSE;
                char link_buf[512] = {0};
                if (lstat(full_path, &st) == 0) {
                    mode_t lmode = st.st_mode;
                    if (S_ISLNK(st.st_mode)) {
                        is_symlink = TRUE;
                        ssize_t r = readlink(full_path, link_buf, sizeof(link_buf) - 1);
                        if (r > 0) link_buf[r] = '\0';
                        stat(full_path, &st);
                    }
                    gboolean is_dir = S_ISDIR(st.st_mode);
                    char perm[11];
                    format_permissions(lmode, perm);
                    FmMimeType *mt = is_dir ? NULL : fm_mime_type_from_file_name(de->d_name);
                    const char *mime_type = is_dir ? "inode/directory" :
                                            (mt ? fm_mime_type_get_type(mt) : "application/octet-stream");
                    const char *mime_desc = mt ? fm_mime_type_get_desc(mt) : "";
                    char *row = format_entry_row(
                        de->d_name, full_path, is_dir, (goffset)st.st_size, (gint64)st.st_mtime,
                        mime_type, mime_desc, hidden, is_symlink, link_buf, perm, (unsigned int)lmode);
                    g_ptr_array_add(rows, row);
                    if (mt) fm_mime_type_unref(mt);
                }
                g_free(full_path);
            }
            closedir(d);
        }
    }

    g_object_unref(job);
    fm_path_unref(fm_dir);
    (*env)->ReleaseStringUTFChars(env, jDirPath, dir_path);

    jobjectArray out = ptr_array_to_jstring_array(env, rows);
    g_ptr_array_free(rows, TRUE);
    return out;
}

/* ============================================================================
 * 5. JNI: File Operations (libfm FmFileOpsJob + Symlink + Chmod)
 * ============================================================================ */

typedef struct {
    JNIEnv *env;
    jobject cb;
    jmethodID on_progress;
    gboolean overwrite;
    char last_error[512];
} FileOpsCtx;

static void on_file_ops_percent(FmFileOpsJob *job, guint percent, gpointer user_data) {
    (void)job;
    FileOpsCtx *ctx = (FileOpsCtx *)user_data;
    if (ctx && ctx->cb && ctx->on_progress) {
        (*ctx->env)->CallVoidMethod(ctx->env, ctx->cb, ctx->on_progress, (jint)percent, NULL);
        if ((*ctx->env)->ExceptionCheck(ctx->env)) {
            (*ctx->env)->ExceptionClear(ctx->env);
        }
    }
}

static void on_file_ops_cur_file(FmFileOpsJob *job, const char *cur_file, gpointer user_data) {
    FileOpsCtx *ctx = (FileOpsCtx *)user_data;
    if (ctx && ctx->cb && ctx->on_progress && cur_file) {
        jstring jf = (*ctx->env)->NewStringUTF(ctx->env, cur_file);
        (*ctx->env)->CallVoidMethod(ctx->env, ctx->cb, ctx->on_progress, (jint)job->percent, jf);
        (*ctx->env)->DeleteLocalRef(ctx->env, jf);
        if ((*ctx->env)->ExceptionCheck(ctx->env)) {
            (*ctx->env)->ExceptionClear(ctx->env);
        }
    }
}

static FmFileOpOption on_file_ops_ask_rename(
    FmFileOpsJob *job, FmFileInfo *src, FmFileInfo *dest, char **new_name, gpointer user_data)
{
    (void)job;
    (void)src;
    FileOpsCtx *ctx = (FileOpsCtx *)user_data;
    if (ctx && ctx->overwrite) {
        return FM_FILE_OP_OVERWRITE;
    }
    const char *base = dest ? fm_file_info_get_name(dest) : "file";
    FmPath *dest_path = dest ? fm_file_info_get_path(dest) : NULL;
    FmPath *parent = dest_path ? fm_path_get_parent(dest_path) : NULL;
    char *parent_str = parent ? fm_path_to_str(parent) : NULL;

    const char *dot = strrchr(base, '.');
    for (int i = 1; i < 1000; i++) {
        char *cand = NULL;
        if (dot && dot != base) {
            cand = g_strdup_printf("%.*s (%d)%s", (int)(dot - base), base, i, dot);
        } else {
            cand = g_strdup_printf("%s (%d)", base, i);
        }
        if (parent_str) {
            char *full = g_build_filename(parent_str, cand, NULL);
            gboolean exists = g_file_test(full, G_FILE_TEST_EXISTS);
            g_free(full);
            if (!exists) {
                *new_name = cand;
                g_free(parent_str);
                return FM_FILE_OP_RENAME;
            }
            g_free(cand);
        } else {
            *new_name = cand;
            return FM_FILE_OP_RENAME;
        }
    }
    g_free(parent_str);
    return FM_FILE_OP_SKIP;
}

static FmJobErrorAction on_file_ops_error(
    FmJob *job, GError *err, FmJobErrorSeverity severity, gpointer user_data)
{
    (void)job;
    (void)severity;
    FileOpsCtx *ctx = (FileOpsCtx *)user_data;
    if (err && err->message) {
        ALOGE("FmFileOpsJob error: %s", err->message);
        if (ctx) {
            snprintf(ctx->last_error, sizeof(ctx->last_error), "%s", err->message);
        }
    }
    return FM_JOB_CONTINUE;
}

static jstring run_file_ops_job(
    JNIEnv *env, FmFileOpType op_type, jobjectArray jSrcPaths,
    jstring jDestDir, jboolean overwrite, jobject jCallback)
{
    jsize count = (*env)->GetArrayLength(env, jSrcPaths);
    if (count <= 0) {
        return (*env)->NewStringUTF(env, "No source files selected");
    }

    FmPathList *src_list = fm_path_list_new();
    for (jsize i = 0; i < count; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, jSrcPaths, i);
        if (!js) continue;
        const char *p = (*env)->GetStringUTFChars(env, js, NULL);
        if (p) {
            FmPath *fp = fm_path_new_for_path(p);
            fm_path_list_push_tail(src_list, fp);
            fm_path_unref(fp);
            (*env)->ReleaseStringUTFChars(env, js, p);
        }
        (*env)->DeleteLocalRef(env, js);
    }

    FmFileOpsJob *job = fm_file_ops_job_new(op_type, src_list);
    fm_path_list_unref(src_list);

    if (jDestDir != NULL) {
        const char *dest_str = (*env)->GetStringUTFChars(env, jDestDir, NULL);
        if (dest_str) {
            FmPath *dest_path = fm_path_new_for_path(dest_str);
            fm_file_ops_job_set_dest(job, dest_path);
            fm_path_unref(dest_path);
            (*env)->ReleaseStringUTFChars(env, jDestDir, dest_str);
        }
    }

    FileOpsCtx ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.env = env;
    ctx.cb = jCallback;
    ctx.overwrite = overwrite ? TRUE : FALSE;
    if (jCallback) {
        jclass cb_cls = (*env)->GetObjectClass(env, jCallback);
        ctx.on_progress = (*env)->GetMethodID(env, cb_cls, "onProgress", "(ILjava/lang/String;)V");
        (*env)->DeleteLocalRef(env, cb_cls);
    }

    g_signal_connect(job, "percent", G_CALLBACK(on_file_ops_percent), &ctx);
    g_signal_connect(job, "cur-file", G_CALLBACK(on_file_ops_cur_file), &ctx);
    g_signal_connect(job, "ask-rename", G_CALLBACK(on_file_ops_ask_rename), &ctx);
    g_signal_connect(job, "error", G_CALLBACK(on_file_ops_error), &ctx);

    gboolean ok = fm_job_run_sync(FM_JOB(job));
    g_object_unref(job);

    if (ctx.last_error[0]) {
        return (*env)->NewStringUTF(env, ctx.last_error);
    }
    if (!ok) {
        return (*env)->NewStringUTF(env, "File operation failed");
    }
    return NULL;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeCopyFiles(
    JNIEnv *env, jclass clazz, jobjectArray jSrcPaths, jstring jDestDir,
    jboolean overwrite, jobject jCallback)
{
    (void)clazz;
    return run_file_ops_job(env, FM_FILE_OP_COPY, jSrcPaths, jDestDir, overwrite, jCallback);
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeMoveFiles(
    JNIEnv *env, jclass clazz, jobjectArray jSrcPaths, jstring jDestDir,
    jboolean overwrite, jobject jCallback)
{
    (void)clazz;
    return run_file_ops_job(env, FM_FILE_OP_MOVE, jSrcPaths, jDestDir, overwrite, jCallback);
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeDeleteFiles(
    JNIEnv *env, jclass clazz, jobjectArray jSrcPaths, jobject jCallback)
{
    (void)clazz;
    return run_file_ops_job(env, FM_FILE_OP_DELETE, jSrcPaths, NULL, JNI_TRUE, jCallback);
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeRename(
    JNIEnv *env, jclass clazz, jstring jOldPath, jstring jNewName)
{
    (void)clazz;
    const char *old_path = (*env)->GetStringUTFChars(env, jOldPath, NULL);
    const char *new_name = (*env)->GetStringUTFChars(env, jNewName, NULL);
    if (!old_path || !new_name) {
        if (old_path) (*env)->ReleaseStringUTFChars(env, jOldPath, old_path);
        if (new_name) (*env)->ReleaseStringUTFChars(env, jNewName, new_name);
        return (*env)->NewStringUTF(env, "Invalid rename arguments");
    }

    char *dir = g_path_get_dirname(old_path);
    char *new_path = g_build_filename(dir, new_name, NULL);
    jstring err = NULL;
    if (rename(old_path, new_path) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "Rename failed: %s", strerror(errno));
        err = (*env)->NewStringUTF(env, buf);
    }
    g_free(dir);
    g_free(new_path);
    (*env)->ReleaseStringUTFChars(env, jOldPath, old_path);
    (*env)->ReleaseStringUTFChars(env, jNewName, new_name);
    return err;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeMkdir(
    JNIEnv *env, jclass clazz, jstring jParentDir, jstring jFolderName)
{
    (void)clazz;
    const char *parent = (*env)->GetStringUTFChars(env, jParentDir, NULL);
    const char *name   = (*env)->GetStringUTFChars(env, jFolderName, NULL);
    char *full = g_build_filename(parent, name, NULL);
    jstring err = NULL;
    if (mkdir(full, 0755) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "Create folder failed: %s", strerror(errno));
        err = (*env)->NewStringUTF(env, buf);
    }
    g_free(full);
    (*env)->ReleaseStringUTFChars(env, jParentDir, parent);
    (*env)->ReleaseStringUTFChars(env, jFolderName, name);
    return err;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeCreateEmptyFile(
    JNIEnv *env, jclass clazz, jstring jParentDir, jstring jFileName)
{
    (void)clazz;
    const char *parent = (*env)->GetStringUTFChars(env, jParentDir, NULL);
    const char *name   = (*env)->GetStringUTFChars(env, jFileName, NULL);
    char *full = g_build_filename(parent, name, NULL);
    jstring err = NULL;
    int fd = open(full, O_WRONLY | O_CREAT | O_EXCL, 0644);
    if (fd < 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "Create file failed: %s", strerror(errno));
        err = (*env)->NewStringUTF(env, buf);
    } else {
        close(fd);
    }
    g_free(full);
    (*env)->ReleaseStringUTFChars(env, jParentDir, parent);
    (*env)->ReleaseStringUTFChars(env, jFileName, name);
    return err;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeCreateSymlink(
    JNIEnv *env, jclass clazz, jstring jTargetPath, jstring jLinkPath)
{
    (void)clazz;
    const char *target = (*env)->GetStringUTFChars(env, jTargetPath, NULL);
    const char *linkp  = (*env)->GetStringUTFChars(env, jLinkPath, NULL);
    jstring err = NULL;
    if (symlink(target, linkp) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "Create symlink failed: %s", strerror(errno));
        err = (*env)->NewStringUTF(env, buf);
    }
    (*env)->ReleaseStringUTFChars(env, jTargetPath, target);
    (*env)->ReleaseStringUTFChars(env, jLinkPath, linkp);
    return err;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeChmod(
    JNIEnv *env, jclass clazz, jstring jPath, jint mode)
{
    (void)clazz;
    const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
    jstring err = NULL;
    if (chmod(path, (mode_t)(mode & 07777)) != 0) {
        char buf[256];
        snprintf(buf, sizeof(buf), "chmod failed: %s", strerror(errno));
        err = (*env)->NewStringUTF(env, buf);
    }
    (*env)->ReleaseStringUTFChars(env, jPath, path);
    return err;
}

/* ============================================================================
 * 6. JNI: XDG Trash / Recycle Bin (Move to Trash, List, Restore, Empty)
 * ============================================================================ */

static gboolean move_file_cross_fs(const char *src_path, const char *dest_path) {
    if (rename(src_path, dest_path) == 0) return TRUE;

    /* Fallback via libfm FmFileOpsJob MOVE into parent dir + rename if needed */
    char *dest_dir = g_path_get_dirname(dest_path);
    char *src_base = g_path_get_basename(src_path);
    char *dest_base = g_path_get_basename(dest_path);

    FmPathList *list = fm_path_list_new();
    FmPath *sp = fm_path_new_for_path(src_path);
    fm_path_list_push_tail(list, sp);
    fm_path_unref(sp);

    FmFileOpsJob *job = fm_file_ops_job_new(FM_FILE_OP_MOVE, list);
    fm_path_list_unref(list);
    FmPath *dp = fm_path_new_for_path(dest_dir);
    fm_file_ops_job_set_dest(job, dp);
    fm_path_unref(dp);

    FileOpsCtx ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.overwrite = TRUE;
    g_signal_connect(job, "ask-rename", G_CALLBACK(on_file_ops_ask_rename), &ctx);
    g_signal_connect(job, "error", G_CALLBACK(on_file_ops_error), &ctx);

    gboolean ok = fm_job_run_sync(FM_JOB(job));
    g_object_unref(job);

    if (ok && strcmp(src_base, dest_base) != 0) {
        char *moved = g_build_filename(dest_dir, src_base, NULL);
        rename(moved, dest_path);
        g_free(moved);
    }
    g_free(dest_dir);
    g_free(src_base);
    g_free(dest_base);
    return ok && !ctx.last_error[0];
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeTrashFiles(
    JNIEnv *env, jclass clazz, jobjectArray jSrcPaths)
{
    (void)clazz;
    jsize count = (*env)->GetArrayLength(env, jSrcPaths);
    if (count <= 0) return (*env)->NewStringUTF(env, "No files selected");

    g_mkdir_with_parents(g_trash_files_dir, 0755);
    g_mkdir_with_parents(g_trash_info_dir, 0755);

    int failed = 0;
    time_t now = time(NULL);
    struct tm tm_now;
    localtime_r(&now, &tm_now);
    char date_str[32];
    strftime(date_str, sizeof(date_str), "%Y-%m-%dT%H:%M:%S", &tm_now);

    for (jsize i = 0; i < count; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, jSrcPaths, i);
        if (!js) continue;
        const char *src = (*env)->GetStringUTFChars(env, js, NULL);
        if (src) {
            char *base = g_path_get_basename(src);
            char *trash_name = g_strdup(base);
            char *dest_file = g_build_filename(g_trash_files_dir, trash_name, NULL);
            int suffix = 1;
            while (g_file_test(dest_file, G_FILE_TEST_EXISTS)) {
                g_free(trash_name);
                g_free(dest_file);
                trash_name = g_strdup_printf("%s.%d", base, suffix++);
                dest_file = g_build_filename(g_trash_files_dir, trash_name, NULL);
            }

            if (move_file_cross_fs(src, dest_file)) {
                char *info_file = g_strdup_printf("%s/%s.trashinfo", g_trash_info_dir, trash_name);
                char *info_content = g_strdup_printf(
                    "[Trash Info]\nPath=%s\nDeletionDate=%s\n", src, date_str);
                g_file_set_contents(info_file, info_content, -1, NULL);
                g_free(info_file);
                g_free(info_content);
            } else {
                failed++;
            }

            g_free(base);
            g_free(trash_name);
            g_free(dest_file);
            (*env)->ReleaseStringUTFChars(env, js, src);
        }
        (*env)->DeleteLocalRef(env, js);
    }

    if (failed > 0) {
        char buf[128];
        snprintf(buf, sizeof(buf), "Failed to trash %d item(s)", failed);
        return (*env)->NewStringUTF(env, buf);
    }
    return NULL;
}

JNIEXPORT jobjectArray JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeListTrash(JNIEnv *env, jclass clazz) {
    (void)clazz;
    GPtrArray *rows = g_ptr_array_new_with_free_func(g_free);
    DIR *d = opendir(g_trash_files_dir);
    if (d) {
        struct dirent *de;
        while ((de = readdir(d)) != NULL) {
            if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
            char *full = g_build_filename(g_trash_files_dir, de->d_name, NULL);
            char *info = g_strdup_printf("%s/%s.trashinfo", g_trash_info_dir, de->d_name);

            char *orig_path = NULL;
            char *del_date = NULL;
            GKeyFile *kf = g_key_file_new();
            if (g_key_file_load_from_file(kf, info, G_KEY_FILE_NONE, NULL)) {
                orig_path = g_key_file_get_string(kf, "Trash Info", "Path", NULL);
                del_date = g_key_file_get_string(kf, "Trash Info", "DeletionDate", NULL);
            }
            g_key_file_free(kf);

            struct stat st;
            gboolean is_dir = FALSE;
            goffset size = 0;
            if (lstat(full, &st) == 0) {
                is_dir = S_ISDIR(st.st_mode);
                size = (goffset)st.st_size;
            }

            /* Format: trashName \t origPath \t delDate \t isDir \t size */
            char *row = g_strdup_printf("%s\t%s\t%s\t%d\t%lld",
                                        de->d_name,
                                        orig_path ? orig_path : "",
                                        del_date ? del_date : "",
                                        is_dir ? 1 : 0,
                                        (long long)size);
            g_ptr_array_add(rows, row);
            g_free(orig_path);
            g_free(del_date);
            g_free(info);
            g_free(full);
        }
        closedir(d);
    }
    jobjectArray out = ptr_array_to_jstring_array(env, rows);
    g_ptr_array_free(rows, TRUE);
    return out;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeRestoreTrash(
    JNIEnv *env, jclass clazz, jobjectArray jTrashNames)
{
    (void)clazz;
    jsize count = (*env)->GetArrayLength(env, jTrashNames);
    int failed = 0;
    for (jsize i = 0; i < count; i++) {
        jstring js = (jstring)(*env)->GetObjectArrayElement(env, jTrashNames, i);
        if (!js) continue;
        const char *tname = (*env)->GetStringUTFChars(env, js, NULL);
        if (tname) {
            char *src_file = g_build_filename(g_trash_files_dir, tname, NULL);
            char *info_file = g_strdup_printf("%s/%s.trashinfo", g_trash_info_dir, tname);
            GKeyFile *kf = g_key_file_new();
            char *orig_path = NULL;
            if (g_key_file_load_from_file(kf, info_file, G_KEY_FILE_NONE, NULL)) {
                orig_path = g_key_file_get_string(kf, "Trash Info", "Path", NULL);
            }
            g_key_file_free(kf);

            if (orig_path && orig_path[0]) {
                char *parent = g_path_get_dirname(orig_path);
                g_mkdir_with_parents(parent, 0755);
                g_free(parent);
                if (move_file_cross_fs(src_file, orig_path)) {
                    unlink(info_file);
                } else {
                    failed++;
                }
            } else {
                failed++;
            }
            g_free(orig_path);
            g_free(info_file);
            g_free(src_file);
            (*env)->ReleaseStringUTFChars(env, js, tname);
        }
        (*env)->DeleteLocalRef(env, js);
    }
    if (failed > 0) {
        char buf[128];
        snprintf(buf, sizeof(buf), "Failed to restore %d item(s)", failed);
        return (*env)->NewStringUTF(env, buf);
    }
    return NULL;
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeEmptyTrash(JNIEnv *env, jclass clazz) {
    (void)clazz;
    FmPathList *del_list = fm_path_list_new();
    DIR *d = opendir(g_trash_files_dir);
    if (d) {
        struct dirent *de;
        while ((de = readdir(d)) != NULL) {
            if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
            char *full = g_build_filename(g_trash_files_dir, de->d_name, NULL);
            FmPath *fp = fm_path_new_for_path(full);
            fm_path_list_push_tail(del_list, fp);
            fm_path_unref(fp);
            g_free(full);
        }
        closedir(d);
    }
    if (!fm_path_list_is_empty(del_list)) {
        FmFileOpsJob *job = fm_file_ops_job_new(FM_FILE_OP_DELETE, del_list);
        fm_job_run_sync(FM_JOB(job));
        g_object_unref(job);
    }
    fm_path_list_unref(del_list);

    /* Remove all .trashinfo files */
    DIR *di = opendir(g_trash_info_dir);
    if (di) {
        struct dirent *de;
        while ((de = readdir(di)) != NULL) {
            if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
            char *full = g_build_filename(g_trash_info_dir, de->d_name, NULL);
            unlink(full);
            g_free(full);
        }
        closedir(di);
    }
    return NULL;
}

/* ============================================================================
 * 7. JNI: Properties & Recursive Search
 * ============================================================================ */

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeGetProperties(
    JNIEnv *env, jclass clazz, jstring jPath)
{
    (void)clazz;
    const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
    if (!path) return (*env)->NewStringUTF(env, "");

    GString *gs = g_string_sized_new(512);
    struct stat lst, st;
    if (lstat(path, &lst) != 0) {
        g_string_printf(gs, "Error: %s", strerror(errno));
    } else {
        gboolean is_link = S_ISLNK(lst.st_mode);
        if (stat(path, &st) != 0) st = lst;
        gboolean is_dir = S_ISDIR(st.st_mode);
        char perm[11];
        format_permissions(lst.st_mode, perm);

        FmMimeType *mt = is_dir ? NULL : fm_mime_type_from_file_name(path);
        const char *mime_type = is_dir ? "inode/directory" :
                                (mt ? fm_mime_type_get_type(mt) : "application/octet-stream");
        const char *mime_desc = mt ? fm_mime_type_get_desc(mt) : (is_dir ? "Directory" : "File");

        char mtime_str[64] = {0};
        struct tm tm_buf;
        localtime_r(&st.st_mtime, &tm_buf);
        strftime(mtime_str, sizeof(mtime_str), "%Y-%m-%d %H:%M:%S", &tm_buf);

        struct passwd *pw = getpwuid(st.st_uid);
        struct group  *gr = getgrgid(st.st_gid);

        g_string_append_printf(gs, "Path: %s\n", path);
        g_string_append_printf(gs, "Type: %s (%s)\n", mime_desc, mime_type);
        g_string_append_printf(gs, "Size: %lld bytes\n", (long long)st.st_size);
        g_string_append_printf(gs, "Permissions: %s (%04o)\n", perm, (unsigned)(lst.st_mode & 07777));
        g_string_append_printf(gs, "Owner: %s (%u) : %s (%u)\n",
                               pw ? pw->pw_name : "?", (unsigned)st.st_uid,
                               gr ? gr->gr_name : "?", (unsigned)st.st_gid);
        g_string_append_printf(gs, "Modified: %s\n", mtime_str);

        if (is_link) {
            char target[512] = {0};
            ssize_t r = readlink(path, target, sizeof(target) - 1);
            if (r > 0) target[r] = '\0';
            g_string_append_printf(gs, "Symlink target: %s\n", target);
        }
        if (is_dir) {
            DIR *d = opendir(path);
            if (d) {
                int items = 0;
                struct dirent *de;
                while ((de = readdir(d)) != NULL) {
                    if (strcmp(de->d_name, ".") != 0 && strcmp(de->d_name, "..") != 0) items++;
                }
                closedir(d);
                g_string_append_printf(gs, "Items: %d\n", items);
            }
        }
        if (mt) fm_mime_type_unref(mt);
    }

    (*env)->ReleaseStringUTFChars(env, jPath, path);
    jstring res = (*env)->NewStringUTF(env, gs->str);
    g_string_free(gs, TRUE);
    return res;
}

static void search_recursive(const char *dir, const char *needle_lower,
                             gboolean show_hidden, int max_results,
                             int depth, GPtrArray *rows)
{
    if (depth > 16 || (int)rows->len >= max_results) return;
    DIR *d = opendir(dir);
    if (!d) return;

    struct dirent *de;
    while ((de = readdir(d)) != NULL && (int)rows->len < max_results) {
        if (strcmp(de->d_name, ".") == 0 || strcmp(de->d_name, "..") == 0) continue;
        gboolean hidden = (de->d_name[0] == '.');
        if (!show_hidden && hidden) continue;

        char *full = g_build_filename(dir, de->d_name, NULL);
        struct stat st;
        if (lstat(full, &st) == 0) {
            gboolean is_symlink = S_ISLNK(st.st_mode);
            gboolean is_dir = S_ISDIR(st.st_mode);
            char *lower = g_utf8_strdown(de->d_name, -1);
            if (lower && strstr(lower, needle_lower) != NULL) {
                char perm[11];
                format_permissions(st.st_mode, perm);
                FmMimeType *mt = is_dir ? NULL : fm_mime_type_from_file_name(de->d_name);
                const char *mime_type = is_dir ? "inode/directory" :
                                        (mt ? fm_mime_type_get_type(mt) : "application/octet-stream");
                const char *mime_desc = mt ? fm_mime_type_get_desc(mt) : "";
                char *row = format_entry_row(
                    de->d_name, full, is_dir, (goffset)st.st_size, (gint64)st.st_mtime,
                    mime_type, mime_desc, hidden, is_symlink, "", perm, (unsigned int)st.st_mode);
                g_ptr_array_add(rows, row);
                if (mt) fm_mime_type_unref(mt);
            }
            g_free(lower);

            if (is_dir && !is_symlink) {
                search_recursive(full, needle_lower, show_hidden, max_results, depth + 1, rows);
            }
        }
        g_free(full);
    }
    closedir(d);
}

JNIEXPORT jobjectArray JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeSearchFiles(
    JNIEnv *env, jclass clazz, jstring jRootDir, jstring jQuery,
    jboolean showHidden, jint maxResults)
{
    (void)clazz;
    const char *root  = (*env)->GetStringUTFChars(env, jRootDir, NULL);
    const char *query = (*env)->GetStringUTFChars(env, jQuery, NULL);
    GPtrArray *rows = g_ptr_array_new_with_free_func(g_free);

    if (root && query && query[0]) {
        char *needle = g_utf8_strdown(query, -1);
        search_recursive(root, needle ? needle : query, showHidden ? TRUE : FALSE,
                         maxResults > 0 ? maxResults : 500, 0, rows);
        g_free(needle);
    }

    if (root)  (*env)->ReleaseStringUTFChars(env, jRootDir, root);
    if (query) (*env)->ReleaseStringUTFChars(env, jQuery, query);

    jobjectArray out = ptr_array_to_jstring_array(env, rows);
    g_ptr_array_free(rows, TRUE);
    return out;
}

/* ============================================================================
 * 8. JNI: Bookmarks (libfm FmBookmarks) & Extended Config (pcmanfm.conf)
 * ============================================================================ */

JNIEXPORT jobjectArray JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeGetBookmarks(JNIEnv *env, jclass clazz) {
    (void)clazz;
    GPtrArray *rows = g_ptr_array_new_with_free_func(g_free);
    if (g_bookmarks) {
        GList *items = fm_bookmarks_get_all(g_bookmarks);
        for (GList *l = items; l; l = l->next) {
            FmBookmarkItem *it = (FmBookmarkItem *)l->data;
            if (!it || !it->path) continue;
            char *p = fm_path_to_str(it->path);
            char *row = g_strdup_printf("%s\t%s", it->name ? it->name : p, p);
            g_ptr_array_add(rows, row);
            g_free(p);
        }
        g_list_free_full(items, (GDestroyNotify)fm_bookmark_item_unref);
    }
    jobjectArray out = ptr_array_to_jstring_array(env, rows);
    g_ptr_array_free(rows, TRUE);
    return out;
}

JNIEXPORT void JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeAddBookmark(
    JNIEnv *env, jclass clazz, jstring jPath, jstring jLabel)
{
    (void)clazz;
    if (!g_bookmarks) return;
    const char *path  = (*env)->GetStringUTFChars(env, jPath, NULL);
    const char *label = (*env)->GetStringUTFChars(env, jLabel, NULL);
    if (path && path[0]) {
        FmPath *fp = fm_path_new_for_path(path);
        fm_bookmarks_append(g_bookmarks, fp, (label && label[0]) ? label : fm_path_get_basename(fp));
        fm_path_unref(fp);
    }
    if (path)  (*env)->ReleaseStringUTFChars(env, jPath, path);
    if (label) (*env)->ReleaseStringUTFChars(env, jLabel, label);
}

JNIEXPORT void JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeRemoveBookmark(
    JNIEnv *env, jclass clazz, jstring jPath)
{
    (void)clazz;
    if (!g_bookmarks) return;
    const char *path = (*env)->GetStringUTFChars(env, jPath, NULL);
    if (path && path[0]) {
        FmPath *target = fm_path_new_for_path(path);
        GList *items = fm_bookmarks_get_all(g_bookmarks);
        for (GList *l = items; l; l = l->next) {
            FmBookmarkItem *it = (FmBookmarkItem *)l->data;
            if (it && it->path && fm_path_equal(it->path, target)) {
                fm_bookmarks_remove(g_bookmarks, it);
                break;
            }
        }
        g_list_free_full(items, (GDestroyNotify)fm_bookmark_item_unref);
        fm_path_unref(target);
    }
    if (path) (*env)->ReleaseStringUTFChars(env, jPath, path);
}

JNIEXPORT void JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeRenameBookmark(
    JNIEnv *env, jclass clazz, jstring jPath, jstring jNewLabel)
{
    (void)clazz;
    if (!g_bookmarks) return;
    const char *path  = (*env)->GetStringUTFChars(env, jPath, NULL);
    const char *label = (*env)->GetStringUTFChars(env, jNewLabel, NULL);
    if (path && path[0] && label && label[0]) {
        FmPath *target = fm_path_new_for_path(path);
        GList *items = fm_bookmarks_get_all(g_bookmarks);
        for (GList *l = items; l; l = l->next) {
            FmBookmarkItem *it = (FmBookmarkItem *)l->data;
            if (it && it->path && fm_path_equal(it->path, target)) {
                fm_bookmarks_rename(g_bookmarks, it, label);
                break;
            }
        }
        g_list_free_full(items, (GDestroyNotify)fm_bookmark_item_unref);
        fm_path_unref(target);
    }
    if (path)  (*env)->ReleaseStringUTFChars(env, jPath, path);
    if (label) (*env)->ReleaseStringUTFChars(env, jNewLabel, label);
}

JNIEXPORT jstring JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeLoadConfig(JNIEnv *env, jclass clazz) {
    (void)clazz;
    GKeyFile *kf = g_key_file_new();
    gboolean show_hidden = FALSE;
    int sort_mode = 0;
    gboolean sort_asc = TRUE;
    gboolean mingle_dirs = FALSE;
    gboolean sort_ignore_case = TRUE;
    int view_mode = 0;
    gboolean dual_pane = FALSE;
    gboolean use_trash = TRUE;
    gboolean confirm_delete = TRUE;
    gboolean show_thumbnails = TRUE;
    int zoom_level = 1;
    char *home_path = NULL;
    char *last_path = NULL;

    if (g_config_path[0] && g_key_file_load_from_file(kf, g_config_path, G_KEY_FILE_NONE, NULL)) {
        if (g_key_file_has_key(kf, "ui", "show_hidden", NULL))
            show_hidden = g_key_file_get_boolean(kf, "ui", "show_hidden", NULL);
        if (g_key_file_has_key(kf, "ui", "sort_by", NULL))
            sort_mode = g_key_file_get_integer(kf, "ui", "sort_by", NULL);
        if (g_key_file_has_key(kf, "ui", "sort_asc", NULL))
            sort_asc = g_key_file_get_boolean(kf, "ui", "sort_asc", NULL);
        if (g_key_file_has_key(kf, "ui", "mingle_dirs", NULL))
            mingle_dirs = g_key_file_get_boolean(kf, "ui", "mingle_dirs", NULL);
        if (g_key_file_has_key(kf, "ui", "sort_ignore_case", NULL))
            sort_ignore_case = g_key_file_get_boolean(kf, "ui", "sort_ignore_case", NULL);
        if (g_key_file_has_key(kf, "ui", "view_mode", NULL))
            view_mode = g_key_file_get_integer(kf, "ui", "view_mode", NULL);
        if (g_key_file_has_key(kf, "ui", "dual_pane", NULL))
            dual_pane = g_key_file_get_boolean(kf, "ui", "dual_pane", NULL);
        if (g_key_file_has_key(kf, "config", "use_trash", NULL))
            use_trash = g_key_file_get_boolean(kf, "config", "use_trash", NULL);
        if (g_key_file_has_key(kf, "config", "confirm_delete", NULL))
            confirm_delete = g_key_file_get_boolean(kf, "config", "confirm_delete", NULL);
        if (g_key_file_has_key(kf, "ui", "show_thumbnails", NULL))
            show_thumbnails = g_key_file_get_boolean(kf, "ui", "show_thumbnails", NULL);
        if (g_key_file_has_key(kf, "ui", "zoom_level", NULL))
            zoom_level = g_key_file_get_integer(kf, "ui", "zoom_level", NULL);
        home_path = g_key_file_get_string(kf, "config", "home_path", NULL);
        last_path = g_key_file_get_string(kf, "ui", "last_path", NULL);
    }
    g_key_file_free(kf);

    char *out = g_strdup_printf("%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%s\t%s",
                                show_hidden ? 1 : 0,
                                sort_mode,
                                sort_asc ? 1 : 0,
                                mingle_dirs ? 1 : 0,
                                sort_ignore_case ? 1 : 0,
                                view_mode,
                                dual_pane ? 1 : 0,
                                use_trash ? 1 : 0,
                                confirm_delete ? 1 : 0,
                                show_thumbnails ? 1 : 0,
                                zoom_level,
                                home_path ? home_path : "",
                                last_path ? last_path : "");
    g_free(home_path);
    g_free(last_path);
    jstring res = (*env)->NewStringUTF(env, out);
    g_free(out);
    return res;
}

JNIEXPORT void JNICALL
Java_org_lxde_pcmanfm_NativeCore_nativeSaveConfig(
    JNIEnv *env, jclass clazz,
    jboolean showHidden, jint sortMode, jboolean sortAsc,
    jboolean mingleDirs, jboolean sortIgnoreCase, jint viewMode,
    jboolean dualPane, jboolean useTrash, jboolean confirmDelete,
    jboolean showThumbnails, jint zoomLevel,
    jstring jHomePath, jstring jLastPath)
{
    (void)clazz;
    if (!g_config_path[0]) return;
    const char *home_path = jHomePath ? (*env)->GetStringUTFChars(env, jHomePath, NULL) : NULL;
    const char *last_path = jLastPath ? (*env)->GetStringUTFChars(env, jLastPath, NULL) : NULL;

    GKeyFile *kf = g_key_file_new();
    g_key_file_load_from_file(kf, g_config_path, G_KEY_FILE_NONE, NULL);
    g_key_file_set_boolean(kf, "ui", "show_hidden", showHidden ? TRUE : FALSE);
    g_key_file_set_integer(kf, "ui", "sort_by", (int)sortMode);
    g_key_file_set_boolean(kf, "ui", "sort_asc", sortAsc ? TRUE : FALSE);
    g_key_file_set_boolean(kf, "ui", "mingle_dirs", mingleDirs ? TRUE : FALSE);
    g_key_file_set_boolean(kf, "ui", "sort_ignore_case", sortIgnoreCase ? TRUE : FALSE);
    g_key_file_set_integer(kf, "ui", "view_mode", (int)viewMode);
    g_key_file_set_boolean(kf, "ui", "dual_pane", dualPane ? TRUE : FALSE);
    g_key_file_set_boolean(kf, "config", "use_trash", useTrash ? TRUE : FALSE);
    g_key_file_set_boolean(kf, "config", "confirm_delete", confirmDelete ? TRUE : FALSE);
    g_key_file_set_boolean(kf, "ui", "show_thumbnails", showThumbnails ? TRUE : FALSE);
    g_key_file_set_integer(kf, "ui", "zoom_level", (int)zoomLevel);
    if (home_path) g_key_file_set_string(kf, "config", "home_path", home_path);
    if (last_path) g_key_file_set_string(kf, "ui", "last_path", last_path);

    gsize len = 0;
    char *data = g_key_file_to_data(kf, &len, NULL);
    if (data) {
        g_file_set_contents(g_config_path, data, (gssize)len, NULL);
        g_free(data);
    }
    g_key_file_free(kf);
    if (fm_config) {
        fm_config->use_trash = useTrash ? TRUE : FALSE;
        fm_config->confirm_del = confirmDelete ? TRUE : FALSE;
        fm_config->show_thumbnail = showThumbnails ? TRUE : FALSE;
        fm_config_save(fm_config, NULL);
    }
    if (home_path) (*env)->ReleaseStringUTFChars(env, jHomePath, home_path);
    if (last_path) (*env)->ReleaseStringUTFChars(env, jLastPath, last_path);
}
