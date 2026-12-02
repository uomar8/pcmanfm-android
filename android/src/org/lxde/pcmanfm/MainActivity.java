package org.lxde.pcmanfm;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Stack;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int COLOR_BG          = Color.parseColor("#12151A");
    private static final int COLOR_SURFACE     = Color.parseColor("#1C2128");
    private static final int COLOR_SURFACE_ALT = Color.parseColor("#242B35");
    private static final int COLOR_ACCENT      = Color.parseColor("#4DA3FF");
    private static final int COLOR_DIR         = Color.parseColor("#F5C26B");
    private static final int COLOR_TEXT        = Color.parseColor("#ECEFF4");
    private static final int COLOR_SUBTEXT     = Color.parseColor("#9AA4B2");
    private static final int COLOR_DANGER      = Color.parseColor("#F26D6D");
    private static final int COLOR_SELECTED    = Color.parseColor("#253952");

    private static final class TabState {
        String currentPath;
        final Stack<String> backStack = new Stack<>();
        boolean isSearchMode = false;
        String searchQuery = "";

        TabState(String path) {
            this.currentPath = path;
        }

        String title() {
            if (isSearchMode) return "Search: " + searchQuery;
            if ("/".equals(currentPath)) return "/";
            if ("/storage/emulated/0".equals(currentPath)) return "Internal";
            File f = new File(currentPath);
            String n = f.getName();
            return n.isEmpty() ? currentPath : n;
        }
    }

    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat mDateFmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);

    private final List<TabState> mTabs = new ArrayList<>();
    private int mActiveTab = 0;

    private final List<NativeCore.FileEntry> mEntries = new ArrayList<>();
    private final Set<String> mSelectedPaths = new HashSet<>();
    private boolean mSelectionMode = false;

    private final List<String> mClipboardPaths = new ArrayList<>();
    private boolean mClipboardCut = false;

    private boolean mShowHidden = false;
    private int mSortMode = 0; // 0=Name, 1=Size, 2=Date, 3=Type
    private boolean mSortAsc = true;
    private String mEngineVersion = "PCManFM";

    // Views
    private LinearLayout mRoot;
    private LinearLayout mTabStrip;
    private LinearLayout mBreadcrumbBar;
    private LinearLayout mPermissionBanner;
    private LinearLayout mClipboardBanner;
    private TextView mClipboardText;
    private LinearLayout mSelectionBar;
    private TextView mSelectionCount;
    private TextView mStatusBar;
    private ListView mListView;
    private FileAdapter mAdapter;
    private boolean mPromptedAllFiles = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Initialize native libfm core
        NativeCore.ensureLoaded();
        File extDir = getExternalFilesDir(null);
        mEngineVersion = NativeCore.nativeInit(
                getFilesDir().getAbsolutePath(),
                getCacheDir().getAbsolutePath(),
                extDir != null ? extDir.getAbsolutePath() : getFilesDir().getAbsolutePath()
        );

        NativeCore.AppConfig cfg = NativeCore.loadConfig();
        mShowHidden = cfg.showHidden;
        mSortMode = cfg.sortMode;
        mSortAsc = cfg.sortAsc;

        String startPath = Environment.getExternalStorageDirectory().getAbsolutePath();
        if (cfg.lastPath != null && !cfg.lastPath.isEmpty() && new File(cfg.lastPath).isDirectory()) {
            startPath = cfg.lastPath;
        }
        mTabs.add(new TabState(startPath));

        buildUi();
        setContentView(mRoot);

        updatePermissionBanner();
        if (!Environment.isExternalStorageManager() && !mPromptedAllFiles) {
            mPromptedAllFiles = true;
            showAllFilesPrompt();
        }
        refreshTabUi();
        loadCurrentDir();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePermissionBanner();
        loadCurrentDir();
    }

    @Override
    protected void onPause() {
        super.onPause();
        persistConfig();
    }

    @Override
    protected void onDestroy() {
        persistConfig();
        mExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (mSelectionMode) {
            exitSelectionMode();
            return;
        }
        TabState tab = currentTab();
        if (tab.isSearchMode) {
            tab.isSearchMode = false;
            tab.searchQuery = "";
            refreshTabUi();
            loadCurrentDir();
            return;
        }
        if (!tab.backStack.isEmpty()) {
            tab.currentPath = tab.backStack.pop();
            refreshTabUi();
            loadCurrentDir();
            return;
        }
        File parent = new File(tab.currentPath).getParentFile();
        if (parent != null && !parent.getAbsolutePath().equals(tab.currentPath)) {
            tab.currentPath = parent.getAbsolutePath();
            refreshTabUi();
            loadCurrentDir();
            return;
        }
        super.onBackPressed();
    }

    private TabState currentTab() {
        if (mActiveTab < 0 || mActiveTab >= mTabs.size()) mActiveTab = 0;
        return mTabs.get(mActiveTab);
    }

    private void persistConfig() {
        try {
            NativeCore.nativeSaveConfig(mShowHidden, mSortMode, mSortAsc, currentTab().currentPath);
        } catch (Throwable ignored) {}
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable pillBg(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private TextView makeToolbarBtn(String label, int bgColor, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(12f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(7), dp(10), dp(7));
        tv.setBackground(pillBg(bgColor, 6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), 0, dp(3), 0);
        tv.setLayoutParams(lp);
        tv.setOnClickListener(listener);
        return tv;
    }

    private void buildUi() {
        mRoot = new LinearLayout(this);
        mRoot.setOrientation(LinearLayout.VERTICAL);
        mRoot.setBackgroundColor(COLOR_BG);
        mRoot.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets sys = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(sys.left, sys.top, sys.right, sys.bottom);
            return insets;
        });

        // 1. Top Toolbar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(COLOR_SURFACE);
        topBar.setPadding(dp(8), dp(8), dp(8), dp(8));

        topBar.addView(makeToolbarBtn("☰", COLOR_SURFACE_ALT, v -> showPlacesDialog()));

        TextView appTitle = new TextView(this);
        appTitle.setText("PCManFM");
        appTitle.setTextColor(COLOR_TEXT);
        appTitle.setTextSize(16f);
        appTitle.setTypeface(Typeface.DEFAULT_BOLD);
        appTitle.setPadding(dp(6), 0, dp(6), 0);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        topBar.addView(appTitle, titleLp);

        topBar.addView(makeToolbarBtn("🔍", COLOR_SURFACE_ALT, v -> showSearchDialog()));
        topBar.addView(makeToolbarBtn("↕", COLOR_SURFACE_ALT, v -> showSortDialog()));
        topBar.addView(makeToolbarBtn("+", COLOR_SURFACE_ALT, v -> showCreateDialog()));
        topBar.addView(makeToolbarBtn("FILES", Color.parseColor("#2B4C7E"), v -> openAllFilesSettings()));
        topBar.addView(makeToolbarBtn("LOG", COLOR_SURFACE_ALT, v -> showDiagnosticsDialog()));

        mRoot.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 2. Multi-Tab Bar
        HorizontalScrollView tabScroll = new HorizontalScrollView(this);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(Color.parseColor("#171B22"));
        mTabStrip = new LinearLayout(this);
        mTabStrip.setOrientation(LinearLayout.HORIZONTAL);
        mTabStrip.setGravity(Gravity.CENTER_VERTICAL);
        mTabStrip.setPadding(dp(6), dp(4), dp(6), dp(4));
        tabScroll.addView(mTabStrip);
        mRoot.addView(tabScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 3. Breadcrumb + Editable Path Bar
        LinearLayout pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        pathRow.setBackgroundColor(COLOR_SURFACE);
        pathRow.setPadding(dp(6), dp(4), dp(6), dp(4));

        HorizontalScrollView crumbScroll = new HorizontalScrollView(this);
        crumbScroll.setHorizontalScrollBarEnabled(false);
        mBreadcrumbBar = new LinearLayout(this);
        mBreadcrumbBar.setOrientation(LinearLayout.HORIZONTAL);
        mBreadcrumbBar.setGravity(Gravity.CENTER_VERTICAL);
        crumbScroll.addView(mBreadcrumbBar);
        pathRow.addView(crumbScroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        pathRow.addView(makeToolbarBtn("✎", COLOR_SURFACE_ALT, v -> showPathInputDialog()));
        mRoot.addView(pathRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 4. All Files Access Permission Banner
        mPermissionBanner = new LinearLayout(this);
        mPermissionBanner.setOrientation(LinearLayout.HORIZONTAL);
        mPermissionBanner.setGravity(Gravity.CENTER_VERTICAL);
        mPermissionBanner.setBackgroundColor(Color.parseColor("#4A2B18"));
        mPermissionBanner.setPadding(dp(12), dp(8), dp(12), dp(8));

        TextView permMsg = new TextView(this);
        permMsg.setText("Grant All Files Access to browse shared storage");
        permMsg.setTextColor(Color.parseColor("#FFD7A8"));
        permMsg.setTextSize(12f);
        mPermissionBanner.addView(permMsg, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mPermissionBanner.addView(makeToolbarBtn("Grant", Color.parseColor("#B85D19"), v -> openAllFilesSettings()));
        mRoot.addView(mPermissionBanner);

        // 5. Clipboard Banner (Copy / Cut -> Paste Here)
        mClipboardBanner = new LinearLayout(this);
        mClipboardBanner.setOrientation(LinearLayout.HORIZONTAL);
        mClipboardBanner.setGravity(Gravity.CENTER_VERTICAL);
        mClipboardBanner.setBackgroundColor(Color.parseColor("#1D3557"));
        mClipboardBanner.setPadding(dp(12), dp(8), dp(12), dp(8));
        mClipboardBanner.setVisibility(View.GONE);

        mClipboardText = new TextView(this);
        mClipboardText.setTextColor(COLOR_TEXT);
        mClipboardText.setTextSize(12f);
        mClipboardBanner.addView(mClipboardText, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mClipboardBanner.addView(makeToolbarBtn("Paste Here", Color.parseColor("#2E7D32"), v -> performPaste()));
        mClipboardBanner.addView(makeToolbarBtn("Cancel", COLOR_SURFACE_ALT, v -> clearClipboard()));
        mRoot.addView(mClipboardBanner);

        // 6. File ListView
        mListView = new ListView(this);
        mListView.setDivider(new android.graphics.drawable.ColorDrawable(Color.parseColor("#222831")));
        mListView.setDividerHeight(1);
        mListView.setFastScrollEnabled(true);
        mAdapter = new FileAdapter();
        mListView.setAdapter(mAdapter);

        mListView.setOnItemClickListener((parent, view, position, id) -> {
            NativeCore.FileEntry entry = mEntries.get(position);
            if (mSelectionMode) {
                toggleSelection(entry.path);
            } else if (entry.isDir) {
                navigateTo(entry.path, true);
            } else {
                openFile(entry);
            }
        });

        mListView.setOnItemLongClickListener((parent, view, position, id) -> {
            NativeCore.FileEntry entry = mEntries.get(position);
            if (!mSelectionMode) {
                mSelectionMode = true;
                mSelectedPaths.clear();
            }
            toggleSelection(entry.path);
            return true;
        });

        mRoot.addView(mListView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 7. Multi-Select Action Bar
        mSelectionBar = new LinearLayout(this);
        mSelectionBar.setOrientation(LinearLayout.VERTICAL);
        mSelectionBar.setBackgroundColor(COLOR_SURFACE);
        mSelectionBar.setPadding(dp(8), dp(6), dp(8), dp(6));
        mSelectionBar.setVisibility(View.GONE);

        LinearLayout selTop = new LinearLayout(this);
        selTop.setOrientation(LinearLayout.HORIZONTAL);
        selTop.setGravity(Gravity.CENTER_VERTICAL);
        mSelectionCount = new TextView(this);
        mSelectionCount.setTextColor(COLOR_ACCENT);
        mSelectionCount.setTextSize(13f);
        mSelectionCount.setTypeface(Typeface.DEFAULT_BOLD);
        selTop.addView(mSelectionCount, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        selTop.addView(makeToolbarBtn("All", COLOR_SURFACE_ALT, v -> selectAll()));
        selTop.addView(makeToolbarBtn("Done", COLOR_SURFACE_ALT, v -> exitSelectionMode()));
        mSelectionBar.addView(selTop);

        HorizontalScrollView selScroll = new HorizontalScrollView(this);
        selScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout selBtns = new LinearLayout(this);
        selBtns.setOrientation(LinearLayout.HORIZONTAL);
        selBtns.setPadding(0, dp(6), 0, 0);
        selBtns.addView(makeToolbarBtn("Copy", COLOR_SURFACE_ALT, v -> stageClipboard(false)));
        selBtns.addView(makeToolbarBtn("Cut", COLOR_SURFACE_ALT, v -> stageClipboard(true)));
        selBtns.addView(makeToolbarBtn("Delete", Color.parseColor("#7A2323"), v -> confirmDeleteSelected()));
        selBtns.addView(makeToolbarBtn("Rename", COLOR_SURFACE_ALT, v -> renameSelected()));
        selBtns.addView(makeToolbarBtn("Share", COLOR_SURFACE_ALT, v -> shareSelected()));
        selBtns.addView(makeToolbarBtn("Info", COLOR_SURFACE_ALT, v -> showPropertiesSelected()));
        selScroll.addView(selBtns);
        mSelectionBar.addView(selScroll);
        mRoot.addView(mSelectionBar);

        // 8. Status Bar
        mStatusBar = new TextView(this);
        mStatusBar.setBackgroundColor(Color.parseColor("#0D1014"));
        mStatusBar.setTextColor(COLOR_SUBTEXT);
        mStatusBar.setTextSize(11f);
        mStatusBar.setPadding(dp(10), dp(4), dp(10), dp(4));
        mStatusBar.setText(mEngineVersion);
        mRoot.addView(mStatusBar);
    }

    private void updatePermissionBanner() {
        boolean granted = Environment.isExternalStorageManager();
        mPermissionBanner.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void showAllFilesPrompt() {
        new AlertDialog.Builder(this)
                .setTitle("All Files Access")
                .setMessage("PCManFM needs All Files Access to browse Internal Storage, Downloads, SD cards, and USB OTG drives.")
                .setPositiveButton("Grant Access", (d, w) -> openAllFilesSettings())
                .setNegativeButton("Later", null)
                .show();
    }

    private void openAllFilesSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
            startActivity(intent);
        }
    }

    private void navigateTo(String path, boolean pushBack) {
        if (path == null || path.isEmpty()) return;
        TabState tab = currentTab();
        if (pushBack && !path.equals(tab.currentPath)) {
            tab.backStack.push(tab.currentPath);
        }
        tab.currentPath = path;
        tab.isSearchMode = false;
        tab.searchQuery = "";
        exitSelectionMode();
        persistConfig();
        refreshTabUi();
        loadCurrentDir();
    }

    private void refreshTabUi() {
        // Tabs
        mTabStrip.removeAllViews();
        for (int i = 0; i < mTabs.size(); i++) {
            final int idx = i;
            TabState t = mTabs.get(i);
            boolean active = (i == mActiveTab);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setBackground(pillBg(active ? Color.parseColor("#2B4C7E") : COLOR_SURFACE_ALT, 6));
            chip.setPadding(dp(10), dp(5), dp(6), dp(5));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(3), 0, dp(3), 0);
            chip.setLayoutParams(lp);

            TextView label = new TextView(this);
            label.setText(t.title());
            label.setTextColor(active ? Color.WHITE : COLOR_SUBTEXT);
            label.setTextSize(12f);
            label.setMaxLines(1);
            label.setOnClickListener(v -> {
                mActiveTab = idx;
                exitSelectionMode();
                refreshTabUi();
                loadCurrentDir();
            });
            chip.addView(label);

            if (mTabs.size() > 1) {
                TextView close = new TextView(this);
                close.setText(" ×");
                close.setTextColor(COLOR_SUBTEXT);
                close.setTextSize(13f);
                close.setPadding(dp(4), 0, dp(2), 0);
                close.setOnClickListener(v -> {
                    mTabs.remove(idx);
                    if (mActiveTab >= mTabs.size()) mActiveTab = mTabs.size() - 1;
                    refreshTabUi();
                    loadCurrentDir();
                });
                chip.addView(close);
            }
            mTabStrip.addView(chip);
        }

        // "+" New Tab button
        mTabStrip.addView(makeToolbarBtn("+ Tab", COLOR_SURFACE, v -> {
            mTabs.add(new TabState(currentTab().currentPath));
            mActiveTab = mTabs.size() - 1;
            refreshTabUi();
            loadCurrentDir();
        }));

        // Breadcrumbs
        mBreadcrumbBar.removeAllViews();
        String path = currentTab().currentPath;
        addCrumb("/", "/");
        if (!"/".equals(path)) {
            String[] parts = path.split("/");
            StringBuilder accum = new StringBuilder();
            for (String part : parts) {
                if (part.isEmpty()) continue;
                accum.append("/").append(part);
                addCrumb(" › " + part, accum.toString());
            }
        }
    }

    private void addCrumb(String label, final String targetPath) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(13f);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        tv.setOnClickListener(v -> navigateTo(targetPath, true));
        mBreadcrumbBar.addView(tv);
    }

    private void loadCurrentDir() {
        final TabState tab = currentTab();
        final String path = tab.currentPath;
        final boolean showHidden = mShowHidden;
        mStatusBar.setText("Loading " + path + " ...");

        mExecutor.execute(() -> {
            String[] rows = tab.isSearchMode
                    ? NativeCore.nativeSearchFiles(path, tab.searchQuery, showHidden, 500)
                    : NativeCore.nativeListDir(path, showHidden);
            List<NativeCore.FileEntry> parsed = NativeCore.parseEntries(rows);
            sortEntries(parsed);
            mMain.post(() -> {
                mEntries.clear();
                mEntries.addAll(parsed);
                mAdapter.notifyDataSetChanged();
                int dirs = 0, files = 0;
                for (NativeCore.FileEntry e : parsed) {
                    if (e.isDir) dirs++; else files++;
                }
                String prefix = tab.isSearchMode ? ("Search \"" + tab.searchQuery + "\": ") : "";
                mStatusBar.setText(prefix + dirs + " folders, " + files + " files  •  " + mEngineVersion);
            });
        });
    }

    private void sortEntries(List<NativeCore.FileEntry> list) {
        Collections.sort(list, (a, b) -> {
            if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
            int cmp;
            switch (mSortMode) {
                case 1: cmp = Long.compare(a.size, b.size); break;
                case 2: cmp = Long.compare(a.mtime, b.mtime); break;
                case 3: cmp = a.mimeType.compareToIgnoreCase(b.mimeType); break;
                default: cmp = a.name.compareToIgnoreCase(b.name); break;
            }
            if (cmp == 0) cmp = a.name.compareToIgnoreCase(b.name);
            return mSortAsc ? cmp : -cmp;
        });
    }

    // =========================================================================
    // Selection & File Operations
    // =========================================================================

    private void toggleSelection(String path) {
        if (mSelectedPaths.contains(path)) {
            mSelectedPaths.remove(path);
        } else {
            mSelectedPaths.add(path);
        }
        if (mSelectedPaths.isEmpty()) {
            exitSelectionMode();
        } else {
            mSelectionBar.setVisibility(View.VISIBLE);
            mSelectionCount.setText(mSelectedPaths.size() + " selected");
            mAdapter.notifyDataSetChanged();
        }
    }

    private void selectAll() {
        mSelectedPaths.clear();
        for (NativeCore.FileEntry e : mEntries) {
            mSelectedPaths.add(e.path);
        }
        mSelectionCount.setText(mSelectedPaths.size() + " selected");
        mAdapter.notifyDataSetChanged();
    }

    private void exitSelectionMode() {
        mSelectionMode = false;
        mSelectedPaths.clear();
        mSelectionBar.setVisibility(View.GONE);
        if (mAdapter != null) mAdapter.notifyDataSetChanged();
    }

    private void stageClipboard(boolean cut) {
        if (mSelectedPaths.isEmpty()) return;
        mClipboardPaths.clear();
        mClipboardPaths.addAll(mSelectedPaths);
        mClipboardCut = cut;
        mClipboardText.setText((cut ? "Cut " : "Copied ") + mClipboardPaths.size() + " item(s)");
        mClipboardBanner.setVisibility(View.VISIBLE);
        exitSelectionMode();
    }

    private void clearClipboard() {
        mClipboardPaths.clear();
        mClipboardBanner.setVisibility(View.GONE);
    }

    private void performPaste() {
        if (mClipboardPaths.isEmpty()) return;
        final String[] srcs = mClipboardPaths.toArray(new String[0]);
        final String dest = currentTab().currentPath;
        final boolean isCut = mClipboardCut;

        runOpWithProgress(isCut ? "Moving files..." : "Copying files...", cb ->
                isCut ? NativeCore.nativeMoveFiles(srcs, dest, false, cb)
                      : NativeCore.nativeCopyFiles(srcs, dest, false, cb),
                () -> {
                    if (isCut) clearClipboard();
                    loadCurrentDir();
                });
    }

    private void confirmDeleteSelected() {
        if (mSelectedPaths.isEmpty()) return;
        final String[] srcs = mSelectedPaths.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("Delete " + srcs.length + " item(s)?")
                .setMessage("This permanently removes the selected files/folders.")
                .setPositiveButton("Delete", (d, w) -> {
                    exitSelectionMode();
                    runOpWithProgress("Deleting...", cb -> NativeCore.nativeDeleteFiles(srcs, cb), this::loadCurrentDir);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private interface NativeOp {
        String run(NativeCore.ProgressCallback cb);
    }

    private void runOpWithProgress(String title, NativeOp op, Runnable onDone) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(16), dp(20), dp(16));

        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        pb.setMax(100);
        box.addView(pb);

        TextView detail = new TextView(this);
        detail.setText("Starting...");
        detail.setPadding(0, dp(8), 0, 0);
        box.addView(detail);

        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setCancelable(false)
                .create();
        dlg.show();

        mExecutor.execute(() -> {
            String err = op.run((percent, curFile) -> mMain.post(() -> {
                pb.setProgress(Math.max(0, Math.min(100, percent)));
                if (curFile != null && !curFile.isEmpty()) {
                    detail.setText(percent + "% — " + curFile);
                } else {
                    detail.setText(percent + "%");
                }
            }));
            mMain.post(() -> {
                dlg.dismiss();
                if (err != null && !err.isEmpty()) {
                    Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Done", Toast.LENGTH_SHORT).show();
                }
                if (onDone != null) onDone.run();
            });
        });
    }

    private void renameSelected() {
        if (mSelectedPaths.size() != 1) {
            Toast.makeText(this, "Select a single item to rename", Toast.LENGTH_SHORT).show();
            return;
        }
        final String path = mSelectedPaths.iterator().next();
        final String currentName = new File(path).getName();
        EditText et = new EditText(this);
        et.setText(currentName);
        et.selectAll();
        new AlertDialog.Builder(this)
                .setTitle("Rename")
                .setView(et)
                .setPositiveButton("Rename", (d, w) -> {
                    String newName = et.getText().toString().trim();
                    if (newName.isEmpty()) return;
                    String err = NativeCore.nativeRename(path, newName);
                    if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                    exitSelectionMode();
                    loadCurrentDir();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void shareSelected() {
        if (mSelectedPaths.isEmpty()) return;
        ArrayList<Uri> uris = new ArrayList<>();
        for (String p : mSelectedPaths) {
            File f = new File(p);
            if (f.isFile()) uris.add(FileOpenProvider.uriForFile(f));
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "Select at least one file to share", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent;
        if (uris.size() == 1) {
            intent = new Intent(Intent.ACTION_SEND);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
            intent.setType("*/*");
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share via"));
    }

    private void showPropertiesSelected() {
        if (mSelectedPaths.isEmpty()) return;
        String path = mSelectedPaths.iterator().next();
        String props = NativeCore.nativeGetProperties(path);
        new AlertDialog.Builder(this)
                .setTitle(new File(path).getName())
                .setMessage(props)
                .setPositiveButton("OK", null)
                .show();
    }

    private void openFile(NativeCore.FileEntry entry) {
        File f = new File(entry.path);
        Uri uri = FileOpenProvider.uriForFile(f);
        String mime = (entry.mimeType != null && !entry.mimeType.isEmpty() && !entry.mimeType.equals("application/octet-stream"))
                ? entry.mimeType : "*/*";
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mime);
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(view, "Open " + entry.name));
        } catch (Throwable t) {
            String props = NativeCore.nativeGetProperties(entry.path);
            new AlertDialog.Builder(this)
                    .setTitle(entry.name)
                    .setMessage(props)
                    .setPositiveButton("OK", null)
                    .show();
        }
    }

    // =========================================================================
    // Dialogs: Places/Bookmarks, Search, Sort, Create, Path Input, Diagnostics
    // =========================================================================

    private void showPlacesDialog() {
        final List<String> labels = new ArrayList<>();
        final List<String> paths = new ArrayList<>();

        String extRoot = Environment.getExternalStorageDirectory().getAbsolutePath();
        labels.add("📱 Internal Storage");
        paths.add(extRoot);

        File dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (dl != null) { labels.add("⬇ Downloads"); paths.add(dl.getAbsolutePath()); }

        File docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS);
        if (docs != null) { labels.add("📄 Documents"); paths.add(docs.getAbsolutePath()); }

        File dcim = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM);
        if (dcim != null) { labels.add("🖼 DCIM"); paths.add(dcim.getAbsolutePath()); }

        // Detect external SD / USB OTG volumes via StorageManager
        try {
            StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
            if (sm != null) {
                for (StorageVolume vol : sm.getStorageVolumes()) {
                    if (!vol.isPrimary()) {
                        File dir = vol.getDirectory();
                        if (dir != null && dir.exists()) {
                            labels.add("💾 " + vol.getDescription(this));
                            paths.add(dir.getAbsolutePath());
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        labels.add("📦 App Storage");
        paths.add(getFilesDir().getAbsolutePath());
        labels.add("🗂 Root (/)");
        paths.add("/");

        // libfm user bookmarks
        List<NativeCore.BookmarkItem> bms = NativeCore.getBookmarks();
        for (NativeCore.BookmarkItem bm : bms) {
            labels.add("★ " + bm.label);
            paths.add(bm.path);
        }

        final int addBmIdx = labels.size();
        labels.add("➕ Bookmark current folder");
        paths.add("");

        new AlertDialog.Builder(this)
                .setTitle("Places & Bookmarks")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    if (which == addBmIdx) {
                        String cur = currentTab().currentPath;
                        String name = new File(cur).getName();
                        if (name.isEmpty()) name = cur;
                        NativeCore.nativeAddBookmark(cur, name);
                        Toast.makeText(this, "Bookmarked " + name, Toast.LENGTH_SHORT).show();
                    } else {
                        navigateTo(paths.get(which), true);
                    }
                })
                .show();
    }

    private void showSearchDialog() {
        EditText et = new EditText(this);
        et.setHint("Filename contains...");
        et.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Search in " + currentTab().title())
                .setView(et)
                .setPositiveButton("Search", (d, w) -> {
                    String q = et.getText().toString().trim();
                    if (q.isEmpty()) return;
                    TabState tab = currentTab();
                    tab.isSearchMode = true;
                    tab.searchQuery = q;
                    refreshTabUi();
                    loadCurrentDir();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showSortDialog() {
        String[] options = {
                "Sort by Name" + (mSortMode == 0 ? (mSortAsc ? " ▲" : " ▼") : ""),
                "Sort by Size" + (mSortMode == 1 ? (mSortAsc ? " ▲" : " ▼") : ""),
                "Sort by Date" + (mSortMode == 2 ? (mSortAsc ? " ▲" : " ▼") : ""),
                "Sort by Type" + (mSortMode == 3 ? (mSortAsc ? " ▲" : " ▼") : ""),
                (mShowHidden ? "✓ " : "   ") + "Show Hidden Files"
        };
        new AlertDialog.Builder(this)
                .setTitle("View & Sort")
                .setItems(options, (d, which) -> {
                    if (which == 4) {
                        mShowHidden = !mShowHidden;
                    } else {
                        if (mSortMode == which) {
                            mSortAsc = !mSortAsc;
                        } else {
                            mSortMode = which;
                            mSortAsc = true;
                        }
                    }
                    persistConfig();
                    loadCurrentDir();
                })
                .show();
    }

    private void showCreateDialog() {
        String[] opts = {"New Folder", "New Empty File"};
        new AlertDialog.Builder(this)
                .setTitle("Create in " + currentTab().title())
                .setItems(opts, (d, which) -> {
                    EditText et = new EditText(this);
                    et.setHint(which == 0 ? "Folder name" : "File name");
                    et.setSingleLine(true);
                    new AlertDialog.Builder(this)
                            .setTitle(opts[which])
                            .setView(et)
                            .setPositiveButton("Create", (d2, w2) -> {
                                String name = et.getText().toString().trim();
                                if (name.isEmpty()) return;
                                String err = (which == 0)
                                        ? NativeCore.nativeMkdir(currentTab().currentPath, name)
                                        : NativeCore.nativeCreateEmptyFile(currentTab().currentPath, name);
                                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
                                loadCurrentDir();
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                })
                .show();
    }

    private void showPathInputDialog() {
        EditText et = new EditText(this);
        et.setText(currentTab().currentPath);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        et.selectAll();
        new AlertDialog.Builder(this)
                .setTitle("Go to Path")
                .setView(et)
                .setPositiveButton("Go", (d, w) -> {
                    String p = et.getText().toString().trim();
                    if (!p.isEmpty()) navigateTo(p, true);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void showDiagnosticsDialog() {
        final String report = DiagnosticsHelper.buildReport(this);
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(report);
        tv.setTextSize(10.5f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setPadding(dp(14), dp(10), dp(14), dp(10));
        sv.addView(tv);

        new AlertDialog.Builder(this)
                .setTitle("PCManFM Diagnostics")
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> DiagnosticsHelper.copyToClipboard(this, report))
                .setNeutralButton("Share", (d, w) -> DiagnosticsHelper.shareText(this, report))
                .setNegativeButton("Close", null)
                .show();
    }

    // =========================================================================
    // File List Adapter
    // =========================================================================

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    private static String badgeFor(NativeCore.FileEntry e) {
        if (e.isDir) return "DIR";
        String m = e.mimeType != null ? e.mimeType : "";
        String n = e.name.toLowerCase(Locale.US);
        if (m.startsWith("image/")) return "IMG";
        if (m.startsWith("video/")) return "VID";
        if (m.startsWith("audio/")) return "AUD";
        if (n.endsWith(".apk")) return "APK";
        if (n.endsWith(".zip") || n.endsWith(".tar") || n.endsWith(".gz") || n.endsWith(".7z")) return "ZIP";
        if (n.endsWith(".pdf")) return "PDF";
        if (m.startsWith("text/") || n.endsWith(".txt") || n.endsWith(".md") || n.endsWith(".json") || n.endsWith(".conf")) return "TXT";
        return "FILE";
    }

    private final class FileAdapter extends BaseAdapter {
        @Override public int getCount() { return mEntries.size(); }
        @Override public Object getItem(int pos) { return mEntries.get(pos); }
        @Override public long getItemId(int pos) { return pos; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row;
            TextView badge, nameTv, metaTv;
            CheckBox cb;

            if (convertView == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(10), dp(10), dp(10));

                cb = new CheckBox(MainActivity.this);
                cb.setFocusable(false);
                cb.setClickable(false);
                row.addView(cb);

                badge = new TextView(MainActivity.this);
                badge.setTextSize(10f);
                badge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                badge.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(dp(42), dp(32));
                bLp.setMargins(dp(4), 0, dp(10), 0);
                badge.setLayoutParams(bLp);
                row.addView(badge);

                LinearLayout textCol = new LinearLayout(MainActivity.this);
                textCol.setOrientation(LinearLayout.VERTICAL);

                nameTv = new TextView(MainActivity.this);
                nameTv.setTextSize(14.5f);
                nameTv.setMaxLines(1);
                nameTv.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                textCol.addView(nameTv);

                metaTv = new TextView(MainActivity.this);
                metaTv.setTextSize(11f);
                metaTv.setTextColor(COLOR_SUBTEXT);
                metaTv.setMaxLines(1);
                textCol.addView(metaTv);

                row.addView(textCol, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                row.setTag(new Object[]{cb, badge, nameTv, metaTv});
            } else {
                row = (LinearLayout) convertView;
                Object[] h = (Object[]) row.getTag();
                cb = (CheckBox) h[0];
                badge = (TextView) h[1];
                nameTv = (TextView) h[2];
                metaTv = (TextView) h[3];
            }

            NativeCore.FileEntry e = mEntries.get(position);
            boolean selected = mSelectedPaths.contains(e.path);

            row.setBackgroundColor(selected ? COLOR_SELECTED : COLOR_BG);
            cb.setVisibility(mSelectionMode ? View.VISIBLE : View.GONE);
            cb.setChecked(selected);

            String b = badgeFor(e);
            badge.setText(b);
            badge.setTextColor(e.isDir ? COLOR_BG : COLOR_TEXT);
            badge.setBackground(pillBg(e.isDir ? COLOR_DIR : COLOR_SURFACE_ALT, 6));

            nameTv.setText(e.isSymlink ? (e.name + " → " + e.linkTarget) : e.name);
            nameTv.setTextColor(e.isHidden ? COLOR_SUBTEXT : COLOR_TEXT);
            nameTv.setTypeface(e.isDir ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);

            String dateStr = e.mtime > 0 ? mDateFmt.format(new Date(e.mtime * 1000L)) : "";
            String sizeStr = e.isDir ? "Folder" : humanSize(e.size);
            metaTv.setText(sizeStr + "  •  " + dateStr + "  •  " + e.permissions);

            return row;
        }
    }
}
