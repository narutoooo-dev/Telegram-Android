package org.telegram.messenger.flash;

import android.app.Activity;
import android.app.ActivityManager;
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
import org.telegram.messenger.NativeLoader;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Crash diagnostics behind the original screens (no new screen/design).
 *
 * Visibility contract (2026-12-22 repair): a crash must never be
 * invisible just because it happened before the dialog could show.
 *  - install() runs in attachBaseContext, the earliest app code, in
 *    EVERY process (main and the isolated :widgets engine processes),
 *    before heal/native/post-init/main-fragment.
 *  - Uncaught Java exceptions: full stack + cause chain, thread,
 *    process, last stage, appended (never overwritten) to a pending
 *    report file with fsync + a committed prefs copy.
 *  - Native SIGSEGV / ANR / signalled exits have no Java handler, so
 *    the main process harvests ApplicationExitInfo for ALL processes
 *    (main + w<id> widget instances) at install, including
 *    getTraceInputStream() (the tombstone / ANR trace: the actual
 *    native stack), and persists it BEFORE any watermark moves.
 *  - The isolated widget process has no files/network/prefs, so it
 *    cannot persist or upload itself; WidgetRemoteEngine reports its
 *    binder death to recordProcessExit() in the main process, which
 *    persists + uploads the widget exit (with trace) immediately.
 *  - Upload starts at install, before crash-prone init, and a report
 *    is marked uploaded only on a 2xx; failures retry next launch.
 *  - On next launch the pending report gates startup: Application
 *    defers heal/native and LaunchActivity shows the full error in
 *    the original Telegram AlertDialog (Copy/Share/Close) before
 *    post-init or the main fragment, proceeding only after dismiss.
 *    The report is cleared only on dismiss, never before showing.
 */
public final class FlashCrashDiag {

    private static final String PREFS = "flash_crash_diag";
    private static final String FILE_NAME = "flash_crash_last.txt";
    private static final int MAX_TRACE_BYTES = 256_000;
    private static final int MAX_PENDING_CHARS = 400_000;
    private static final int MAX_EXIT_RECORDS = 32;
    private static final Object LOCK = new Object();
    private static volatile boolean installed;
    private static volatile boolean dialogShowing;
    private static volatile String lastStage = "process_start";
    private static volatile long startElapsed;
    private static volatile Context appContext;
    private static final java.util.concurrent.atomic.AtomicBoolean
            UPLOADING = new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile boolean uploadAgain;
    private static volatile String processName = "";

    private FlashCrashDiag() {}

    private static Context ctx() {
        Context c = appContext;
        if (c != null) return c;
        return ApplicationLoader.applicationContext;
    }

    private static SharedPreferences prefs() {
        Context c = ctx();
        if (c == null || isIsolatedWidgetProcess()) return null;
        try {
            return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignore) {
            return null;
        }
    }

    public static String processName() {
        if (!processName.isEmpty()) return processName;
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                String name = android.app.Application.getProcessName();
                if (name != null) processName = name;
            }
        } catch (Throwable ignore) {
        }
        return processName;
    }

    /** Isolated :widgets engine process: no files, network or prefs. */
    public static boolean isIsolatedWidgetProcess() {
        try {
            if (Build.VERSION.SDK_INT >= 29 && Process.isIsolated()) {
                return true;
            }
        } catch (Throwable ignore) {
        }
        String name = processName();
        return name.endsWith(":widgets") || name.contains(":widgets:");
    }

    public static boolean isMainProcess() {
        Context c = ctx();
        String name = processName();
        return c == null || name.isEmpty()
                || name.equals(c.getPackageName());
    }

    private static String processKey() {
        String name = processName();
        Context c = ctx();
        if (c != null && name.startsWith(c.getPackageName())) {
            name = name.substring(c.getPackageName().length());
        }
        if (name.isEmpty()) name = "main";
        return name.replaceAll("[^A-Za-z0-9_]", "_");
    }

    /** Earliest entry: ApplicationLoader.attachBaseContext. */
    public static void install(Context base) {
        if (base != null && appContext == null) {
            try {
                appContext = base.getApplicationContext();
            } catch (Throwable ignore) {
                appContext = base;
            }
        }
        install();
    }

    public static void install() {
        if (installed) return;
        installed = true;
        startElapsed = SystemClock.elapsedRealtime();
        processName();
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
        if (isIsolatedWidgetProcess()) {
            // Handler only: this process cannot persist/upload/show.
            // Main harvests its exit (with tombstone) via
            // recordProcessExit() + collectSystemExits().
            lastStage = "diag_installed_widget";
            return;
        }
        stage("diag_installed");
        // Harvest previous exits (main native + widget) synchronously,
        // before heal/native/post-init, so the startup gate and the
        // upload both see the full report even if this start then
        // crashes again at the same place.
        try {
            collectSystemExits();
        } catch (Throwable e) {
            FileLog.e(e);
        }
        uploadPendingAsync();
    }

    /**
     * True when an unshown report must gate this launch: heal/native
     * (Application) and post-init/main-fragment (LaunchActivity) wait
     * until the owner dismisses the original AlertDialog.
     */
    public static boolean gatePending() {
        return isMainProcess() && hasPendingReport();
    }

    public static boolean hasPendingReport() {
        String report = readPendingReport();
        return report != null && !report.isEmpty();
    }

    public static void uploadPendingAsync() {
        if (isIsolatedWidgetProcess()) return;
        if (!UPLOADING.compareAndSet(false, true)) {
            // One uploader at a time; it re-reads pending_seq after
            // each POST, so a report appended meanwhile still goes.
            uploadAgain = true;
            return;
        }
        try {
            new Thread(() -> {
                try {
                    do {
                        uploadAgain = false;
                        uploadPendingToServer();
                    } while (uploadAgain);
                } finally {
                    UPLOADING.set(false);
                }
            }, "flash-crash-upload").start();
        } catch (Throwable ignore) {
            UPLOADING.set(false);
        }
    }

    private static void uploadPendingToServer() {
        try {
            String pending;
            long seq;
            synchronized (LOCK) {
                SharedPreferences p = prefs();
                if (p == null) return;
                seq = p.getLong("pending_seq", 0);
                if (seq == 0 || seq == p.getLong("uploaded_seq", -1)) {
                    return;
                }
                pending = readPendingReport();
            }
            if (pending == null || pending.isEmpty()) return;
            org.json.JSONObject json = new org.json.JSONObject();
            Context c = ctx();
            json.put("package", c != null ? c.getPackageName() : "");
            json.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            json.put("android", Build.VERSION.RELEASE
                    + " sdk=" + Build.VERSION.SDK_INT);
            SharedPreferences p = prefs();
            String prevStage = p != null
                    ? p.getString("prev_last_stage_main", "") : "";
            json.put("last_stage", prevStage == null ? "" : prevStage);
            String report = pending.length() > 200_000
                    ? pending.substring(0, 200_000) : pending;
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
            conn.disconnect();
            if (code >= 200 && code < 300) {
                // Mark uploaded only on success; keep the local copy
                // until the dialog is dismissed. A failed/killed
                // upload retries on the next launch.
                synchronized (LOCK) {
                    SharedPreferences p2 = prefs();
                    if (p2 != null) {
                        p2.edit().putLong("uploaded_seq", seq).commit();
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Breadcrumb: committed synchronously so process death keeps it. */
    public static void stage(String name) {
        lastStage = name;
        if (isIsolatedWidgetProcess()) return;
        String key = processKey();
        try {
            SharedPreferences p = prefs();
            if (p == null) return;
            SharedPreferences.Editor edit = p.edit();
            if ("diag_installed".equals(name)) {
                String prev = p.getString("last_stage_" + key, "");
                edit.putString("prev_last_stage_" + key,
                        prev == null ? "" : prev);
                // Legacy keys read by older builds / upload payload.
                edit.putString("prev_last_stage",
                        prev == null ? "" : prev);
            }
            edit.putString("last_stage_" + key, name)
                    .putString("last_stage", name)
                    .putLong("last_stage_at_" + key,
                            System.currentTimeMillis())
                    .putLong("last_stage_elapsed_ms_" + key,
                            SystemClock.elapsedRealtime() - startElapsed)
                    .commit();
        } catch (Throwable ignore) {
        }
    }

    private static String header() {
        StringBuilder sb = new StringBuilder();
        Context c = ctx();
        sb.append("Flash crash report\n");
        sb.append("time=").append(new SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("process=").append(processName())
                .append(" pid=").append(Process.myPid())
                .append(" uid=").append(Process.myUid())
                .append(" isolated=").append(isIsolatedWidgetProcess())
                .append('\n');
        sb.append("last_stage=").append(lastStage).append('\n');
        try {
            SharedPreferences sp = prefs();
            long stageAt = sp != null ? sp.getLong(
                    "last_stage_at_" + processKey(), 0) : 0;
            if (stageAt > 0) {
                sb.append("last_stage_age_ms=")
                        .append(System.currentTimeMillis() - stageAt)
                        .append('\n');
            }
        } catch (Throwable ignore) {
        }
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
        pw.println("kind=uncaught_exception");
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
        // Isolated widget process cannot persist: logcat is its only
        // in-process trace; main harvests the exit trace as well.
        try { android.util.Log.e("FlashCrashDiag", sw.toString()); } catch (Throwable ignore) {}
        appendReport(sw.toString());
    }

    /**
     * Append to the pending report (never overwrite an unshown one):
     * file first with fsync, then the committed prefs copy.
     */
    private static boolean appendReport(String report) {
        if (report == null || report.isEmpty()
                || isIsolatedWidgetProcess()) {
            return false;
        }
        synchronized (LOCK) {
            boolean fileOk = false;
            try {
                Context c = ctx();
                if (c != null) {
                    File f = new File(c.getFilesDir(), FILE_NAME);
                    try (FileOutputStream out =
                                 new FileOutputStream(f, true)) {
                        out.write(report.getBytes(StandardCharsets.UTF_8));
                        out.write('\n');
                        out.flush();
                        out.getFD().sync();
                    }
                    fileOk = true;
                }
            } catch (Throwable ignore) {
            }
            try {
                SharedPreferences p = prefs();
                if (p != null) {
                    String old = p.getString("pending_report", "");
                    String merged = (old == null || old.isEmpty())
                            ? report : old + "\n" + report;
                    if (merged.length() > MAX_PENDING_CHARS) {
                        merged = merged.substring(
                                merged.length() - MAX_PENDING_CHARS);
                    }
                    p.edit()
                            .putString("pending_report", merged)
                            .putLong("pending_at",
                                    System.currentTimeMillis())
                            .putLong("pending_seq",
                                    p.getLong("pending_seq", 0) + 1)
                            .commit();
                    return true;
                }
            } catch (Throwable ignore) {
            }
            return fileOk;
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
            if (c != null && !isIsolatedWidgetProcess()) {
                File f = new File(c.getFilesDir(), FILE_NAME);
                if (f.exists() && f.length() > 0 && f.length() < 512_000) {
                    byte[] buf = new byte[(int) f.length()];
                    try (FileInputStream in = new FileInputStream(f)) {
                        int read = 0;
                        while (read < buf.length) {
                            int n = in.read(buf, read, buf.length - read);
                            if (n <= 0) break;
                            read += n;
                        }
                        if (read > 0) {
                            return new String(buf, 0, read,
                                    StandardCharsets.UTF_8);
                        }
                    }
                }
            }
        } catch (Throwable ignore) {
        }
        return null;
    }

    /** Clear only the report that was actually dismissed. */
    private static void acknowledge(long shownSeq) {
        synchronized (LOCK) {
            try {
                SharedPreferences p = prefs();
                if (p != null
                        && p.getLong("pending_seq", 0) == shownSeq) {
                    p.edit().remove("pending_report").commit();
                    Context c = ctx();
                    if (c != null) {
                        new File(c.getFilesDir(), FILE_NAME).delete();
                    }
                }
            } catch (Throwable ignore) {
            }
        }
    }

    private static boolean isAbnormalExit(int reason) {
        if (Build.VERSION.SDK_INT < 30) return false;
        return reason == android.app.ApplicationExitInfo.REASON_CRASH
                || reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
                || reason == android.app.ApplicationExitInfo.REASON_ANR
                || reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY
                || reason == android.app.ApplicationExitInfo.REASON_SIGNALED
                || reason == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE;
    }

    /** Tombstone (native) / stack (Java) / ANR trace, bounded. */
    private static String readExitTrace(
            android.app.ApplicationExitInfo exit) {
        if (Build.VERSION.SDK_INT < 30) return null;
        try (InputStream in = exit.getTraceInputStream()) {
            if (in == null) return null;
            byte[] buf = new byte[MAX_TRACE_BYTES];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n <= 0) break;
                read += n;
            }
            if (read == 0) return null;
            return new String(buf, 0, read, StandardCharsets.UTF_8);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static String formatExit(
            android.app.ApplicationExitInfo e, String label) {
        StringBuilder sb = new StringBuilder();
        sb.append(header());
        sb.append("kind=system_exit");
        if (label != null && !label.isEmpty()) {
            sb.append(" label=").append(label);
        }
        sb.append('\n');
        sb.append("system_exit_reason=").append(reasonName(e.getReason()))
                .append(" (").append(e.getReason()).append(")\n");
        sb.append("exit_process=").append(e.getProcessName())
                .append(" exit_pid=").append(e.getPid()).append('\n');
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
        SharedPreferences p = prefs();
        if (p != null) {
            sb.append("prev_last_stage_main=")
                    .append(p.getString("prev_last_stage_main", ""))
                    .append('\n');
        }
        String trace = readExitTrace(e);
        if (trace != null && !trace.isEmpty()) {
            sb.append("---- exit trace (tombstone/stack) ----\n");
            sb.append(trace);
            if (!trace.endsWith("\n")) sb.append('\n');
        } else {
            sb.append("exit_trace=unavailable\n");
        }
        sb.append("----\n");
        return sb.toString();
    }

    /**
     * Persist one exit if not recorded before. Dedupe keys and the
     * watermark move only AFTER the report is on disk, so a crash
     * during collect/upload/show can never consume the evidence
     * (the old exit_shown_at bug hid native/widget exits entirely).
     */
    private static boolean persistExit(
            android.app.ApplicationExitInfo e, String label) {
        String key = e.getPid() + "@" + e.getTimestamp();
        synchronized (LOCK) {
            SharedPreferences p = prefs();
            if (p == null) return false;
            Set<String> seen = new HashSet<>(
                    p.getStringSet("exit_keys", new HashSet<>()));
            if (seen.contains(key)) return false;
            if (!appendReport(formatExit(e, label))) return false;
            seen.add(key);
            while (seen.size() > 64) {
                seen.remove(seen.iterator().next());
            }
            p.edit()
                    .putStringSet("exit_keys", seen)
                    .putLong("exit_persisted_at",
                            Math.max(p.getLong("exit_persisted_at", 0),
                                    e.getTimestamp()))
                    .commit();
            return true;
        }
    }

    /**
     * Harvest abnormal exits of every process (main native SIGSEGV,
     * isolated widget w<id> instances, ANR) at install. The old
     * limit of 5 let widget churn push the main crash out.
     */
    public static int collectSystemExits() {
        if (Build.VERSION.SDK_INT < 30 || isIsolatedWidgetProcess()) {
            return 0;
        }
        try {
            Context c = ctx();
            if (c == null) return 0;
            ActivityManager am = (ActivityManager)
                    c.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 0;
            List<android.app.ApplicationExitInfo> exits =
                    am.getHistoricalProcessExitReasons(
                            c.getPackageName(), 0, MAX_EXIT_RECORDS);
            if (exits == null || exits.isEmpty()) return 0;
            int added = 0;
            // Oldest first so the dialog reads in crash order.
            for (int i = exits.size() - 1; i >= 0; i--) {
                android.app.ApplicationExitInfo e = exits.get(i);
                if (!isAbnormalExit(e.getReason())) continue;
                if (e.getPid() == Process.myPid()) continue;
                if (isSystemChurn(e)) continue;
                if (persistExit(e, null)) added++;
            }
            return added;
        } catch (Throwable e) {
            FileLog.e(e);
            return 0;
        }
    }

    /**
     * System eviction of a background process, not a crash: a
     * non-main process ended by LOW_MEMORY or SIGKILL (SIGNALED,
     * status 9). Isolated widget spares are killed this way
     * routinely while idle. The main process is never churn, and
     * CRASH/CRASH_NATIVE/ANR/INITIALIZATION_FAILURE never are.
     */
    private static boolean isSystemChurn(
            android.app.ApplicationExitInfo e) {
        if (Build.VERSION.SDK_INT < 30) return false;
        // LOW_MEMORY and SIGKILL are the system reclaiming a
        // process, main process included (device report
        // 2026-12-24: LOW_MEMORY, prev stage stable, shown as a
        // crash dialog). That is normal Android behaviour on
        // low-RAM devices, not a user crash: log only, never a
        // dialog/upload. CRASH / CRASH_NATIVE / ANR /
        // INITIALIZATION_FAILURE are never churn and still show.
        int reason = e.getReason();
        return reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY
                || (reason == android.app.ApplicationExitInfo.REASON_SIGNALED
                        && e.getStatus() == 9);
    }

    /**
     * Main-process record of an isolated widget process death
     * (WidgetRemoteEngine binder death, label "widget w<id>").
     * Returns true when the system's exit record was found (caller
     * need not retry); false when it is not visible yet.
     */
    public static boolean recordProcessExit(Context context, int pid,
            String label, int sessions, String why) {
        if (context != null && appContext == null) {
            appContext = context.getApplicationContext();
        }
        if (isIsolatedWidgetProcess()) return true;
        if (pid <= 0 && sessions <= 0) {
            // A spare that never served a session (its pid is only
            // learned from its first engine call): the system
            // killing an idle isolated spare is normal churn with
            // no user impact. Log only; handled, so no retry and
            // no crash dialog/upload for it.
            try {
                FileLog.d("FlashCrashDiag: idle widget spare death"
                        + " ignored label=" + label + " why=" + why);
            } catch (Throwable ignore) {
            }
            return true;
        }
        boolean found = false;
        boolean added = false;
        if (Build.VERSION.SDK_INT >= 30 && pid > 0) {
            try {
                Context c = ctx();
                ActivityManager am = c != null ? (ActivityManager)
                        c.getSystemService(Context.ACTIVITY_SERVICE) : null;
                if (am != null) {
                    List<android.app.ApplicationExitInfo> exits =
                            am.getHistoricalProcessExitReasons(
                                    c.getPackageName(), pid, 3);
                    if (exits != null && !exits.isEmpty()) {
                        found = true;
                        android.app.ApplicationExitInfo e = exits.get(0);
                        if (isAbnormalExit(e.getReason())
                                && !(sessions <= 0 && isSystemChurn(e))) {
                            added = persistExit(e, label
                                    + " sessions=" + sessions
                                    + " why=" + why);
                        }
                        // A normal/system exit (evicted, idle-unbound,
                        // timeout kill, idle spare under memory
                        // pressure) is not a crash: record nothing.
                    }
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
        if (!found && why != null && why.contains("died")) {
            if (sessions <= 0 && pid > 0 && !probeSeen(pid)) {
                // Idle spare, exit record not visible yet: let the
                // caller's retry look once more before deciding.
                // If it is still invisible then, it was churn.
                return false;
            }
            if (sessions <= 0) {
                try {
                    FileLog.d("FlashCrashDiag: idle widget death"
                            + " without exit record ignored label="
                            + label + " pid=" + pid);
                } catch (Throwable ignore) {
                }
                return true;
            }
            // Sessions were live and no system record (yet /
            // pre-Android-11): persist + upload + show what is
            // known instead of losing a real death. Deduped so
            // the caller's retry cannot append it twice; a later
            // collect may add the fuller trace version.
            if (!stubSeen(label, pid, sessions, why)) {
                added = appendReport(header()
                        + "kind=process_death_no_exit_record label=" + label
                        + " pid=" + pid + " sessions=" + sessions
                        + " why=" + why + "\n"
                        + "exit_trace=unavailable\n----\n");
            }
            found = true;
        }
        if (added) uploadPendingAsync();
        return found;
    }

    /** True if this pid was already probed for an exit record. */
    private static boolean probeSeen(int pid) {
        synchronized (LOCK) {
            SharedPreferences p = prefs();
            if (p == null) return true;
            String key = "exit_probe_" + pid;
            long at = p.getLong(key, 0);
            long now = System.currentTimeMillis();
            p.edit().putLong(key, now).commit();
            return at > 0 && now - at < 10 * 60_000L;
        }
    }

    /** True if the same no-record stub was appended recently. */
    private static boolean stubSeen(String label, int pid,
            int sessions, String why) {
        synchronized (LOCK) {
            SharedPreferences p = prefs();
            if (p == null) return true;
            String key = "exit_stub_" + label + "_" + pid + "_"
                    + sessions + "_" + why;
            long at = p.getLong(key, 0);
            long now = System.currentTimeMillis();
            p.edit().putLong(key, now).commit();
            return at > 0 && now - at < 10 * 60_000L;
        }
    }

    private static String reasonName(int reason) {
        if (Build.VERSION.SDK_INT < 30) return "OTHER";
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

    public static boolean showPendingReportIfAny(Activity activity) {
        return showPendingReportIfAny(activity, null);
    }

    /**
     * Show the full pending report in the ORIGINAL Telegram
     * AlertDialog with Copy / Share / Close. onDismissed runs once,
     * after acknowledgement, so gated startup proceeds only then.
     * Returns false when there is nothing to show (caller proceeds).
     */
    public static boolean showPendingReportIfAny(
            Activity activity, Runnable onDismissed) {
        if (activity == null || activity.isFinishing()
                || dialogShowing) {
            return false;
        }
        final String full;
        final long seq;
        synchronized (LOCK) {
            full = readPendingReport();
            SharedPreferences p = prefs();
            seq = p != null ? p.getLong("pending_seq", 0) : 0;
        }
        if (full == null || full.isEmpty()) return false;
        // Loop-breaker: never gate twice on the same report seq.
        // If a previous gate launch died before dismiss, the
        // report is already persisted/uploaded; acknowledge and
        // proceed instead of crash-looping on the dialog.
        synchronized (LOCK) {
            SharedPreferences p = prefs();
            if (p != null && seq != 0) {
                if (p.getLong("gate_shown_seq", 0) == seq) {
                    acknowledge(seq);
                    return false;
                }
                p.edit().putLong("gate_shown_seq", seq).commit();
            }
        }
        uploadPendingAsync();
        String summary = full.length() > 30_000
                ? full.substring(0, 30_000)
                        + "\n... (full report via Copy/Share)"
                : full;
        final boolean[] done = {false};
        Runnable finish = () -> {
            if (done[0]) return;
            done[0] = true;
            dialogShowing = false;
            acknowledge(seq);
            if (onDismissed != null) {
                try {
                    onDismissed.run();
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        };
        // If native symbols are not verified, the Telegram
        // AlertDialog itself triggers Theme/UserConfig native
        // calls and poisons those classes for the process
        // (23:08 crash). Use the platform dialog directly then.
        if (NativeLoader.isVerified()) try {
            dialogShowing = true;
            org.telegram.ui.ActionBar.AlertDialog dialog =
                    new org.telegram.ui.ActionBar.AlertDialog.Builder(activity)
                            .setTitle("Crash report")
                            .setMessage(summary)
                            .setPositiveButton("Copy", (d, w) -> copy(activity, full))
                            .setNeutralButton("Share", (d, w) -> share(activity, full))
                            .setNegativeButton("Close", null)
                            .setOnDismissListener(d -> finish.run())
                            .create();
            dialog.setCanceledOnTouchOutside(false);
            dialog.show();
            return true;
        } catch (Throwable e) {
            // Original component must not become the invisible crash:
            // fall back to the platform dialog with the same text.
            FileLog.e(e);
            dialogShowing = false;
        }
        try {
            dialogShowing = true;
            android.app.AlertDialog dialog =
                    new android.app.AlertDialog.Builder(activity)
                            .setTitle("Crash report")
                            .setMessage(summary)
                            .setPositiveButton("Copy",
                                    (d, w) -> copy(activity, full))
                            .setNeutralButton("Share",
                                    (d, w) -> share(activity, full))
                            .setNegativeButton("Close", null)
                            .setOnDismissListener(d -> finish.run())
                            .create();
            dialog.setCanceledOnTouchOutside(false);
            dialog.show();
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            dialogShowing = false;
            return false;
        }
    }

    private static void copy(Activity activity, String full) {
        try {
            ClipboardManager cm = (ClipboardManager) activity
                    .getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        "crash report", full));
            }
        } catch (Throwable ignore) {
        }
    }

    private static void share(Activity activity, String full) {
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, full);
            activity.startActivity(
                    Intent.createChooser(send, "Crash report"));
        } catch (Throwable ignore) {
        }
    }
}



