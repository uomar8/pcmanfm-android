package org.lxde.pcmanfm;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.util.Date;
import java.util.List;

public final class DiagnosticsHelper {

    public static File getLogDir(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        return ext != null ? ext : ctx.getFilesDir();
    }

    public static File getCrashLog(Context ctx) {
        return new File(getLogDir(ctx), "pcmanfm-crash.log");
    }

    public static boolean hasPendingCrash(Context ctx) {
        File crash = getCrashLog(ctx);
        return crash.exists() && crash.length() > 0;
    }

    public static void clearCrashLog(Context ctx) {
        File crash = getCrashLog(ctx);
        if (crash.exists()) {
            //noinspection ResultOfMethodCallIgnored
            crash.delete();
        }
    }

    public static String buildReport(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== PCManFM Android Diagnostics ===\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs: ");
        for (int i = 0; i < Build.SUPPORTED_ABIS.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(Build.SUPPORTED_ABIS[i]);
        }
        sb.append("\n\n");

        // ApplicationExitInfo history
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 5);
                if (exits != null && !exits.isEmpty()) {
                    sb.append("=== Process Exit History ===\n");
                    for (ApplicationExitInfo info : exits) {
                        sb.append("- ").append(info.getProcessName())
                          .append(" | ").append(new Date(info.getTimestamp()))
                          .append(" | reason=").append(exitReasonName(info.getReason()))
                          .append(" status=").append(info.getStatus());
                        if (info.getDescription() != null && !info.getDescription().isEmpty()) {
                            sb.append(" | ").append(info.getDescription());
                        }
                        sb.append("\n");
                    }
                    sb.append("\n");
                }
            }
        } catch (Throwable t) {
            sb.append("Exit history unavailable: ").append(t.getMessage()).append("\n\n");
        }

        File logDir = getLogDir(ctx);
        appendFile(sb, "pcmanfm-crash.log", new File(logDir, "pcmanfm-crash.log"), 8192);
        appendFile(sb, "pcmanfm-prev.log", new File(logDir, "pcmanfm-prev.log"), 8192);
        appendFile(sb, "pcmanfm-last.log", new File(logDir, "pcmanfm-last.log"), 8192);

        sb.append("=== logcat (last 120 lines) ===\n");
        sb.append(readLogcat(120));
        return sb.toString();
    }

    private static void appendFile(StringBuilder sb, String title, File f, int maxChars) {
        if (!f.exists() || f.length() == 0) return;
        sb.append("=== ").append(title).append(" ===\n");
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            StringBuilder content = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                content.append(line).append("\n");
            }
            if (content.length() > maxChars) {
                sb.append("...[truncated]...\n");
                sb.append(content.substring(content.length() - maxChars));
            } else {
                sb.append(content);
            }
        } catch (Throwable t) {
            sb.append("(read error: ").append(t.getMessage()).append(")\n");
        }
        sb.append("\n");
    }

    private static String readLogcat(int lines) {
        StringBuilder sb = new StringBuilder();
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"logcat", "-d", "-t", String.valueOf(lines), "-v", "time"});
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append("\n");
                }
            }
            p.waitFor();
        } catch (Throwable t) {
            sb.append("(logcat unavailable: ").append(t.getMessage()).append(")\n");
        }
        return sb.toString();
    }

    private static String exitReasonName(int reason) {
        switch (reason) {
            case ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            case ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case ApplicationExitInfo.REASON_ANR: return "ANR";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case ApplicationExitInfo.REASON_USER_STOPPED: return "USER_STOPPED";
            default: return "REASON_" + reason;
        }
    }

    public static void copyToClipboard(Context ctx, String text) {
        ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("PCManFM Diagnostics", text));
            Toast.makeText(ctx, "Diagnostics copied to clipboard", Toast.LENGTH_SHORT).show();
        }
    }

    public static void shareText(Context ctx, String text) {
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_SUBJECT, "PCManFM Android Diagnostics");
        share.putExtra(Intent.EXTRA_TEXT, text);
        ctx.startActivity(Intent.createChooser(share, "Share Diagnostics"));
    }
}
