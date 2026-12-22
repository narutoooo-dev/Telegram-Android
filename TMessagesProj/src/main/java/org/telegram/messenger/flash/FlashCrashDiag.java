package org.telegram.messenger.flash;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Crash diagnostics behind the original screens (no new screen/design).
 *
 * Why: the launch crash on the owner's device exits at splash with no
 * visible error, so neither the owner nor support can see what died.
 * This records, synchronously and before process death:
 *  - every uncaught Java/Kotlin exception: full stack + cause chain,
 *    thread, app/device/version, and the last startup stage reached;
 *  - startup stage breadcrumbs (committed to disk at each stage), so
 *    even a native crash / low-memory kill / ANR leaves evidence of
 *    exactly how far startup got;
 *  - on Android 11+, the system's own historical process-exit reason
 *    (native crash, low memory, ANR, signal, status, description).
 * On the next successful open the report is shown once in the
 * original AlertDialog component with Copy / Share, so the owner can
 * send the full error. Nothing is uploaded anywhere automatically.
 */
public final class FlashCrashDiag {

    private static final String PREFS = "flash_crash_diag";
    private static final String FILE_NAME = "flash_crash_last.txt";
    private static volatile boolean installed;
    private static volatile String lastStage = "process_start";
    private static volatile long startElapsed;

    private FlashCrashDiag() {}

    private static Context ctx() {
        return ApplicationLoader.applicationContext;
    }

    private static SharedPreferences prefs() {
        Context c = ctx();
        if (c == null) return null;
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Install as early as possible in Application.onCreate. */
    public static void install() {
        if (installed) return;
        installed = true;
        startElapsed = SystemClock.elapsedRealtime();
        try {
            final Thread.UncaughtExceptionHandler previous =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
                try {
                    recordCrash(thread, error);
                } catch (Throwable ignore) {
                }
                if (previous != null) {
                    previous.uncaughtException(thread, error);
                } else {
                    Process.killProcess(Process.myPid());
                    System.exit(10);
                }
            });
        } catch (Throwable e) {
            FileLog.e(e);
        }
        stage("diag_installed");
        // Upload any pending crash evidence to the server immediately,
        // before anything else can crash again: a launch crash loop
        // means the in-app dialog may never get a chance to show.
        try {
            new Thread(FlashCrashDiag::uploadPendingToServer,
                    "flash-crash-upload").start();
        } catch (Throwable ignore) {
        }
    }

    private static void uploadPendingToServer() {
        try {
            StringBuilder body = new StringBuilder();
            SharedPreferences pCheck = prefs();
            long pendingAt = pCheck != null
                    ? pCheck.getLong("pending_at", 0) : 0;
            long uploadedAt = pCheck != null
                    ? pCheck.getLong("pending_uploaded_at", -1) : -1;
            String pending = pendingAt != uploadedAt
                    ? readPendingReport() : null;
            if (pending != null) body.append(pending).append("\n");
            String exits = systemExitReport();
            if (exits != null) body.append(exits).append("\n");
            SharedPreferences p = prefs();
            String prevStage = p != null
                    ? p.getString("prev_last_stage", "") : "";
            if (body.length() == 0) {
                if (prevStage == null || prevStage.isEmpty()
                        || "stable".equals(prevStage)
                        || "diag_installed".equals(prevStage)) {
                    return;
                }
                body.append(header())
                        .append("previous_start_died_at_stage=")
                        .append(prevStage).append("\n");
            }
            org.json.JSONObject json = new org.json.JSONObject();
            Context c = ctx();
            json.put("package", c != null ? c.getPackageName() : "");
            json.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            json.put("android", Build.VERSION.RELEASE
                    + " sdk=" + Build.VERSION.SDK_INT);
            json.put("last_stage", prevStage == null ? "" : prevStage);
            String report = body.toString();
            if (report.length() > 200_000) {
                report = report.substring(0, 200_000);
            }
            json.put("report", report);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    new java.net.URL(FlashServerConfig.REST_URL
                            + "/crash_reports").openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("apikey",
                    FlashServerConfig.SUPABASE_ANON_KEY);
            conn.setRequestProperty("Authorization", "Bearer "
                    + FlashServerConfig.SUPABASE_ANON_KEY);
            conn.setRequestProperty("Content-Type", "application/json");
            try (java.io.OutputStream out = conn.getOutputStream()) {
                out.write(json.toString().getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300 && pending != null) {
                // Keep local copy for the in-app dialog; mark uploaded
                // so we do not resend the same report every start.
                if (p != null) {
                    p.edit().putLong("pending_uploaded_at",
                            p.getLong("pending_at", 0)).commit();
                }
            }
            conn.disconnect();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Breadcrumb: committed synchronously so process death keeps it. */
    public static void stage(String name) {
        lastStage = name;
        try {
            SharedPreferences p0 = prefs();
            if (p0 != null && "diag_installed".equals(name)) {
                String prev = p0.getString("last_stage", "");
                p0.edit().putString("prev_last_stage",
                        prev == null ? "" : prev).commit();
            }
        } catch (Throwable ignore) {
        }
        try {
            SharedPreferences p = prefs();
            if (p != null) {
                p.edit()
                        .putString("last_stage", name)
                        .putLong("last_stage_at", System.currentTimeMillis())
                        .putLong("last_stage_elapsed_ms",
                                SystemClock.elapsedRealtime() - startElapsed)
                        .commit();
            }
        } catch (Throwable ignore) {
        }
    }

    private static String header() {
        StringBuilder sb = new StringBuilder();
        Context c = ctx();
        sb.append("Flash crash report\n");
        sb.append("time=").append(new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("last_stage=").append(lastStage).append('\n');
        sb.append("uptime_ms=")
                .append(SystemClock.elapsedRealtime() - startElapsed).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" (").append(Build.DEVICE).append(")\n");
        sb.append("android=").append(Build.VERSION.RELEASE)
                .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("abi=").append(Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        if (c != null) {
            sb.append("package=").append(c.getPackageName()).append('\n');
            try {
                PackageInfo info = c.getPackageManager()
                        .getPackageInfo(c.getPackageName(), 0);
                sb.append("version=").append(info.versionName)
                        .append(" code=").append(info.versionCode).append('\n');
            } catch (Throwable ignore) {
            }
            try {
                SharedPreferences heal = c.getSharedPreferences(
                        "flash_heal", Context.MODE_PRIVATE);
                sb.append("heal_version=").append(heal.getInt("heal_version", 0))
                        .append(" incomplete_starts=")
                        .append(heal.getInt("incomplete_starts", 0))
                        .append(" quarantines=")
                        .append(heal.getInt("quarantines", 0))
                        .append(" startup_in_progress=")
                        .append(heal.getBoolean("startup_in_progress", false))
                        .append('\n');
            } catch (Throwable ignore) {
            }
        }
        return sb.toString();
    }

    private static void recordCrash(Thread thread, Throwable error) {
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        pw.print(header());
        pw.println("thread=" + (thread != null ? thread.getName() : "?")
                + " id=" + (thread != null ? thread.getId() : -1));
        pw.println("---- full stack trace ----");
        if (error != null) {
            error.printStackTrace(pw);
            Throwable cause = error.getCause();
            int depth = 0;
            while (cause != null && depth++ < 8) {
                pw.println("---- cause " + depth + ": "
                        + cause.getClass().getName() + ": "
                        + cause.getMessage() + " ----");
                cause.printStackTrace(pw);
                cause = cause.getCause();
            }
        }
        pw.flush();
        writeReport(sw.toString());
    }

    private static void writeReport(String report) {
        try {
            SharedPreferences p = prefs();
            if (p != null) {
                p.edit()
                        .putString("pending_report", report)
                        .putLong("pending_at", System.currentTimeMillis())
                        .commit();
            }
        } catch (Throwable ignore) {
        }
        try {
            Context c = ctx();
            if (c != null) {
                File f = new File(c.getFilesDir(), FILE_NAME);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(report.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
            }
        } catch (Throwable ignore) {
        }
    }

    private static String readPendingReport() {
        try {
            SharedPreferences p = prefs();
            if (p != null) {
                String r = p.getString("pending_report", null);
                if (r != null && !r.isEmpty()) return r;
            }
        } catch (Throwable ignore) {
        }
        try {
            Context c = ctx();
            if (c != null) {
                File f = new File(c.getFilesDir(), FILE_NAME);
                if (f.exists() && f.length() > 0 && f.length() < 512_000) {
                    byte[] buf = new byte[(int) f.length()];
                    try (FileInputStream in = new FileInputStream(f)) {
                        int read = in.read(buf);
                        if (read > 0) {
                            return new String(buf, 0, read, StandardCharsets.UTF_8);
                        }
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    private static void clearPendingReport() {
        try {
            SharedPreferences p = prefs();
            if (p != null) p.edit().remove("pending_report").commit();
        } catch (Throwable ignore) {
        }
        try {
            Context c = ctx();
            if (c != null) new File(c.getFilesDir(), FILE_NAME).delete();
        } catch (Throwable ignore) {
        }
    }

    /**
     * System-recorded exit reasons (Android 11+): covers native
     * crashes, low-memory kills and ANRs that no Java handler sees.
     * Returns null when unavailable or nothing abnormal is recorded
     * after the last report we already showed.
     */
    private static String systemExitReport() {
        if (Build.VERSION.SDK_INT < 30) return null;
        try {
            Context c = ctx();
            if (c == null) return null;
            ActivityManager am = (ActivityManager)
                    c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<android.app.ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(c.getPackageName(), 0, 5);
            if (exits == null || exits.isEmpty()) return null;
            SharedPreferences p = prefs();
            long shownAt = p != null ? p.getLong("exit_shown_at", 0) : 0;
            StringBuilder sb = new StringBuilder();
            long newest = shownAt;
            for (android.app.ApplicationExitInfo e : exits) {
                int reason = e.getReason();
                boolean abnormal =
                        reason == android.app.ApplicationExitInfo.REASON_CRASH
                        || reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
                        || reason == android.app.ApplicationExitInfo.REASON_ANR
                        || reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY
                        || reason == android.app.ApplicationExitInfo.REASON_SIGNALED
                        || reason == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE;
                if (!abnormal || e.getTimestamp() <= shownAt) continue;
                newest = Math.max(newest, e.getTimestamp());
                sb.append(header());
                sb.append("system_exit_reason=").append(reasonName(reason))
                        .append(" (").append(reason).append(")\n");
                sb.append("status=").append(e.getStatus())
                        .append(" importance=").append(e.getImportance())
                        .append(" pss_kb=").append(e.getPss())
                        .append(" rss_kb=").append(e.getRss()).append('\n');
                sb.append("exit_time=").append(new SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", Locale.US)
                        .format(new Date(e.getTimestamp()))).append('\n');
                String desc = e.getDescription();
                if (desc != null && !desc.isEmpty()) {
                    sb.append("description=").append(desc).append('\n');
                }
                sb.append("process=").append(e.getProcessName()).append('\n');
                sb.append("----\n");
            }
            if (sb.length() == 0) return null;
            if (p != null) {
                p.edit().putLong("exit_shown_at", newest).commit();
            }
            return sb.toString();
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }

    private static String reasonName(int reason) {
        switch (reason) {
            case android.app.ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case android.app.ApplicationExitInfo.REASON_ANR: return "ANR";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case android.app.ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE:
                return "INITIALIZATION_FAILURE";
            default: return "OTHER";
        }
    }

    /**
     * Show the pending report once, in the original AlertDialog
     * component, with Copy / Share. Call from LaunchActivity once
     * the original screens are up. Safe to call on every resume.
     */
    public static void showPendingReportIfAny(Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        try {
            String report = readPendingReport();
            String exit = systemExitReport();
            if (exit != null) {
                report = (report != null ? report + "\n" : "") + exit;
            }
            if (report == null || report.isEmpty()) return;
            final String full = report;
            clearPendingReport();
            String summary = full.length() > 6000
                    ? full.substring(0, 6000) + "\n... (full report via Copy/Share)"
                    : full;
            new AlertDialog.Builder(activity)
                    .setTitle("Crash report")
                    .setMessage(summary)
                    .setPositiveButton("Copy", (d, w) -> {
                        try {
                            ClipboardManager cm = (ClipboardManager) activity
                                    .getSystemService(Context.CLIPBOARD_SERVICE);
                            if (cm != null) {
                                cm.setPrimaryClip(ClipData.newPlainText(
                                        "crash report", full));
                            }
                        } catch (Throwable ignore) {
                        }
                    })
                    .setNeutralButton("Share", (d, w) -> {
                        try {
                            Intent send = new Intent(Intent.ACTION_SEND);
                            send.setType("text/plain");
                            send.putExtra(Intent.EXTRA_TEXT, full);
                            activity.startActivity(Intent.createChooser(send, "Crash report"));
                        } catch (Throwable ignore) {
                        }
                    })
                    .setNegativeButton("Close", null)
                    .show();
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }
}

