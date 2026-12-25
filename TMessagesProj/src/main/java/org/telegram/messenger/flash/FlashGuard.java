package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;

/**
 * Local exception boundary for Flash (own-server) code paths only.
 *
 * Why: an uncaught exception on ANY thread (UI, pool, Handler) kills the
 * whole Android process, so one bad chat/settings/story/QR/theme response
 * exited the entire app and looked like a logout/crash loop. This guard
 * contains a failure to the one operation that failed:
 *  - the failure is always logged with its location (never silent),
 *  - the caller surfaces the ORIGINAL error UI (TL_error into the original
 *    screen, which keeps its own retry), or the original error bulletin,
 *  - the saved session is never touched here, so the user stays signed in.
 *
 * This is deliberately NOT a global uncaught-exception handler and NOT a
 * catch-all around original Telegram UI code: bugs in original screens
 * still crash visibly in logs/QA instead of being masked, and
 * VirtualMachineError (OOM etc.) is rethrown because continuing after it
 * is unsafe. Fix root causes; this only stops one local failure from
 * taking the whole app (and the session) down with it.
 */
final class FlashGuard {

    private FlashGuard() {}

    /** Run r; on failure log + run onError (original error/retry surface). */
    static void run(String where, Runnable r, Runnable onError) {
        try {
            r.run();
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            FileLog.e("FlashGuard " + where);
            FileLog.e(e);
            if (onError != null) {
                try {
                    onError.run();
                } catch (VirtualMachineError vm) {
                    throw vm;
                } catch (Throwable t) {
                    FileLog.e("FlashGuard " + where + " onError");
                    FileLog.e(t);
                }
            }
        }
    }

    /** Post to the UI thread guarded; failure is logged only. A
     *  background UI update that throws must not turn a successful /
     *  background sync into the generic "An error occurred." banner
     *  (2026-12-21 channel open); the original screen keeps its state
     *  and the next sync re-renders. */
    static void ui(String where, Runnable r) {
        final int account = FlashBridge.currentAccount();
        AndroidUtilities.runOnUIThread(() -> FlashSupabaseClient
                .withAccount(account, () -> run(where, r, null)));
    }

    /** Delayed retry (login polling etc.) guarded the same way. */
    static void delayed(String where, long delayMs, Runnable r) {
        // Capture the account: a delayed login poll / dialogs retry
        // for account A must not run as account B after a switch.
        final int account = FlashBridge.currentAccount();
        new android.os.Handler(android.os.Looper.getMainLooper())
                .postDelayed(() -> FlashSupabaseClient.withAccount(
                        account, () -> run(where, r, null)), delayMs);
    }

    // ---- null-safety helpers for server JSON (shape drift must degrade
    // to an empty/friendly result, never an NPE that exits the app) ----

    static String str(JSONObject o, String key) {
        if (o == null || key == null) return "";
        String v = o.optString(key, "");
        return v == null || "null".equals(v) ? "" : v;
    }

    static JSONObject first(JSONArray rows) {
        if (rows == null || rows.length() == 0) return null;
        return rows.optJSONObject(0);
    }

    static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}

