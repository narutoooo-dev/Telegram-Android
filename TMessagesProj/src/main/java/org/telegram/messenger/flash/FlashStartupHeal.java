package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;

/**
 * Versioned cold-start self-heal (v3) + crash-loop breaker.
 *
 * Why the previous heals did not cure Naruto's device (2026-12-22
 * verdict: still crashes on exit/reopen, only uninstall recovers):
 * they were one-shot, keyed to specific known poison (labels/seq/
 * receipts, one top-message row, theme accents, UserConfig blob).
 * The installed copy can carry ANY rebuildable-cache row written by
 * an older build -- a dialog/message/user/chat/story/news TL blob
 * with a null field the original screens dereference while rendering
 * the CACHED chat list, i.e. before the server resync can replace
 * it. One such row crashes every cold start deterministically, and
 * no flag-keyed heal ever runs again once its flag committed.
 *
 * This breaker is evidence-based instead of guess-based:
 *  - beginColdStart() commits "startup_in_progress" in its OWN tiny
 *    prefs file (never flash_id_map: that file grew to tens of
 *    thousands of id mappings and merely parsing it blocks first
 *    access) before any subsystem that reads cached state.
 *  - markStable() clears it once the original chat list has been
 *    on screen for a few seconds (LaunchActivity).
 *  - If a cold start finds the flag still set, the previous start
 *    died before reaching a stable chat list (crash, ANR kill, or
 *    force-stop inside the first seconds). One such death can be
 *    the user swiping Recents immediately, so nothing is touched.
 *  - Two CONSECUTIVE incomplete starts = a loop no user gesture
 *    explains: quarantine ONLY rebuildable cache (dialogs/messages/
 *    stories/news/hints/filters cache via
 *    MessagesStorage.flashQuarantineRebuildableCache, posted on the
 *    storage queue BEFORE the cached-dialogs read, so the poisoned
 *    rows are gone before first render) and let the server rebuild
 *    it through the normal startupSync. Session, account, users,
 *    chats, contacts, drafts, unsent/scheduled messages and every
 *    setting are preserved; nothing here logs out or wipes data.
 *  - After a quarantine the counter resets, so a healthy install
 *    never re-clears; if it still dies twice more, it quarantines
 *    again (the poison was re-downloaded/re-written), which is the
 *    correct narrow response each time, never an uninstall.
 *
 * All state is committed synchronously: apply() would lose the
 * marker in exactly the process death this exists to detect.
 */
public final class FlashStartupHeal {

    /** Bump when the quarantine scope changes; recorded for support. */
    static final int HEAL_VERSION = 5;
    private static final int LOOP_THRESHOLD = 2;

    private static volatile boolean begun;
    private static volatile boolean quarantinePosted;
    private static volatile long startElapsed;
    private static volatile boolean stableReached;

    private FlashStartupHeal() {}

    private static SharedPreferences prefs() {
        Context ctx = ApplicationLoader.applicationContext;
        if (ctx == null) return null;
        return ctx.getSharedPreferences("flash_heal", Context.MODE_PRIVATE);
    }

    private static int intPref(SharedPreferences p, String key, int fallback) {
        try { return p.getInt(key, fallback); }
        catch (Exception e) { return fallback; }
    }

    private static boolean boolPref(SharedPreferences p, String key) {
        try { return p.getBoolean(key, false); }
        catch (Exception e) { return false; }
    }

    /**
     * Call as early as possible in Application.onCreate, before
     * postInitApplication reads any cached account state. Returns
     * true when a crash loop was detected and a cache quarantine
     * was posted (caller must still open normally; the server
     * resync rebuilds the list behind the original screens).
     */
    public static boolean beginColdStart() {
        if (begun) return quarantinePosted;
        begun = true;
        startElapsed = android.os.SystemClock.elapsedRealtime();
        stableReached = false;
        try {
            // Admin is a separate app sharing this Application class
            // but never reaches LaunchActivity.markStable(); its
            // starts must not count as incomplete main-app starts.
            Context ctx0 = ApplicationLoader.applicationContext;
            if (ctx0 != null && ctx0.getPackageName() != null
                    && ctx0.getPackageName().endsWith(".admin")) {
                return false;
            }
            // Only a main-process start can reach the chat list and
            // markStable(). Background/widget/push starts of other
            // processes must not set or consume loop evidence:
            // counting them quarantined a healthy dialogs cache
            // and left the list on Saved Messages + skeleton.
            if (!FlashCrashDiag.isMainProcess()) {
                return false;
            }
            SharedPreferences p = prefs();
            if (p == null) return false;
            purgeCorruptAudioCacheOnce(p);
            boolean previousDied = boolPref(p, "startup_in_progress");
            int incomplete = previousDied
                    ? intPref(p, "incomplete_starts", 0) + 1 : 0;
            boolean loop = incomplete >= LOOP_THRESHOLD;
            SharedPreferences.Editor editor = p.edit()
                    .putInt("heal_version", HEAL_VERSION)
                    .putBoolean("startup_in_progress", true)
                    // NOT reset here on a loop: the counter is the
                    // evidence that a quarantine is owed. It is
                    // cleared only from the quarantine's onDone,
                    // after the deletes actually ran -- resetting
                    // up front silently dropped the quarantine if
                    // posting it threw or the database was not open.
                    .putInt("incomplete_starts", incomplete)
                    .putLong("last_start_at", System.currentTimeMillis());
            if (loop) {
                editor.putInt("quarantines",
                        intPref(p, "quarantines", 0) + 1);
            }
            editor.commit();
            if (loop) {
                FileLog.e("FlashStartupHeal: " + incomplete
                        + " consecutive incomplete cold starts; "
                        + "quarantining rebuildable cache only "
                        + "(session/account/chats/settings preserved)");
                quarantinePosted = true;
                // Posted on the storage queue now, ahead of the
                // cached-dialogs read DialogsActivity issues later
                // in this same start, so first render never sees
                // the poisoned rows. Server rebuilds via the
                // normal startupSync dialogs resync.
                try {
                    // Escalation: a loop AFTER a previous quarantine
                    // means the poison lives in preserved identity
                    // cache (users/chats/photos) -- drop that too;
                    // session/settings/contacts/drafts untouched.
                    boolean escalate = intPref(p, "quarantines", 0) >= 2;
                    MessagesStorage.getInstance(UserConfig.clampAccount(
                            FlashBridge.currentAccount()))
                            .flashQuarantineRebuildableCache(() -> {
                                // Runs on the storage queue after the
                                // deletes, in queue order behind
                                // openDatabase and ahead of the
                                // cached-dialogs read posted later in
                                // this start. Only now is the loop
                                // evidence cleared; if this never
                                // runs, the next cold start retries.
                                try {
                                    SharedPreferences hp = prefs();
                                    if (hp != null) {
                                        hp.edit()
                                                .putInt("incomplete_starts", 0)
                                                .putLong("quarantine_done_at",
                                                        System.currentTimeMillis())
                                                .commit();
                                    }
                                } catch (Throwable e) {
                                    FileLog.e(e);
                                }
                            }, escalate);
                } catch (Throwable e) {
                    if (e instanceof VirtualMachineError) {
                        throw (VirtualMachineError) e;
                    }
                    FileLog.e(e);
                }
            }
            return quarantinePosted;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            // The breaker itself must never become the crash.
            FileLog.e(e);
            return false;
        }
    }

    /**
     * The original chat list reached the screen and stayed there:
     * this start was healthy, reset the loop evidence. Idempotent;
     * safe to call on every resume.
     */
    /**
     * Normal backgrounding (Home/Recents/force-stop path): the
     * process may be killed by MIUI while backgrounded, and that
     * must NEVER count as an incomplete/crashed start. A real
     * crash never reaches onPause, so clearing here keeps the
     * loop evidence honest. (v4: v3 counted quick normal exits
     * before the 3 s stable marker as deaths and quarantined
     * healthy cache, resetting avatars to initials.)
     */
    /**
     * One-time purge of audio cache written by the range bug
     * (2026-12-25): chunks sliced from byte 0 near EOF and premium
     * parallel halves joined unsliced left songs on disk with
     * random segments, and FileLoader trusted the finished file
     * forever. Only rebuildable cache goes: audio finals plus the
     * .temp/.pt partial-download state in the cache dir. Session,
     * chats, settings and downloaded documents of other types are
     * untouched; songs re-download cleanly on next play.
     */
    private static void purgeCorruptAudioCacheOnce(
            SharedPreferences p) {
        if (boolPref(p, "audio_range_cache_purged_v1")) return;
        Thread thread = new Thread(() -> {
            try {
                java.io.File cache = null;
                java.io.File audio = null;
                for (int i = 0; i < 50; i++) {
                    cache = org.telegram.messenger.FileLoader
                            .checkDirectory(org.telegram.messenger
                                    .FileLoader.MEDIA_DIR_CACHE);
                    audio = org.telegram.messenger.FileLoader
                            .checkDirectory(org.telegram.messenger
                                    .FileLoader.MEDIA_DIR_AUDIO);
                    if (cache != null) break;
                    Thread.sleep(200);
                }
                if (cache == null) return;
                String[] audioExt = {".mp3", ".m4a", ".aac", ".flac",
                        ".wav", ".ogg", ".opus"};
                java.io.File[] dirs = {cache, audio};
                for (java.io.File dir : dirs) {
                    if (dir == null || !dir.isDirectory()) continue;
                    java.io.File[] files = dir.listFiles();
                    if (files == null) continue;
                    for (java.io.File f : files) {
                        if (!f.isFile()) continue;
                        String name = f.getName().toLowerCase();
                        boolean drop = name.endsWith(".temp")
                                || name.endsWith("_64.pt")
                                || name.endsWith("_64.preload");
                        if (!drop) {
                            for (String ext : audioExt) {
                                if (name.endsWith(ext)) {
                                    drop = true;
                                    break;
                                }
                            }
                        }
                        if (drop) {
                            try { f.delete(); }
                            catch (Throwable ignored) {}
                        }
                    }
                }
                SharedPreferences hp = prefs();
                if (hp != null) {
                    hp.edit().putBoolean(
                            "audio_range_cache_purged_v1", true)
                            .commit();
                }
            } catch (Throwable e) {
                if (e instanceof VirtualMachineError) {
                    throw (VirtualMachineError) e;
                }
                FileLog.e(e);
            }
        }, "flash-audio-cache-heal");
        thread.setDaemon(true);
        thread.start();
    }

    public static void markBackgrounded() {
        // v5: a pause inside the first seconds (finish/redirect/
        // crash-after-pause, splash still up) must NOT erase loop
        // evidence; only a start that actually reached the screens
        // or lived a while counts as a normal exit.
        if (stableReached
                || android.os.SystemClock.elapsedRealtime() - startElapsed > 8_000) {
            markStable();
        }
    }

    public static void markStable() {
        stableReached = true;
        try {
            SharedPreferences p = prefs();
            if (p == null) return;
            if (!boolPref(p, "startup_in_progress")
                    && intPref(p, "incomplete_starts", 0) == 0) {
                return;
            }
            p.edit()
                    .putBoolean("startup_in_progress", false)
                    .putInt("incomplete_starts", 0)
                    .commit();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            FileLog.e(e);
        }
    }
}

