package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * Real device sessions + new-login alert (original Telegram behaviour).
 *
 * After a fresh sign-in (and throttled on foreground) the app registers
 * this auth session with the server (register_my_session). The server
 * decides whether it is a genuinely new login while another device is
 * active; if so it posts the warning in the official Flash Messenger
 * chat (realtime on the other device) and returns the alert message id
 * so this device can ask push-send to notify the account's OTHER
 * devices. The first device is never signed out by a second login.
 * Settings > Devices (original SessionsActivity) lists these sessions
 * and terminates them through FlashExtra/FlashBusiness.
 *
 * The install id below never leaves the device raw: only its SHA-256
 * hash is sent, so push routing can skip/terminate one install without
 * storing a device identifier.
 */
public final class FlashSessions {
    private FlashSessions() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_sessions", Context.MODE_PRIVATE);
    }

    public static String deviceKeyHash() {
        try {
            SharedPreferences p = prefs();
            String key = p.getString("device_key", null);
            if (key == null || key.isEmpty()) {
                key = UUID.randomUUID().toString();
                p.edit().putString("device_key", key).apply();
            }
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) out.append(String.format("%02x", b));
            return out.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Fresh login: always register (this is what raises the alert). */
    public static void registerAfterLogin() {
        register(true);
    }

    /** Foreground: register at most every 6 hours per account, so the
     *  Devices list last-active stays truthful without spamming RPCs.
     *  A session the owner terminated from another device answers
     *  revoked=true; only then is the local session cleared (the
     *  owner's explicit termination, never an expiry/logout surprise). */
    public static void registerOnForeground() {
        register(false);
    }

    private static void register(boolean force) {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            FlashSupabaseClient client = FlashBridge.client();
            if (!client.isLoggedIn() || client.getUserId() == null) return;
            SharedPreferences p = prefs();
            long now = System.currentTimeMillis();
            final String boundUid = client.getUserId();
            String throttleKey = "last_register_at_" + boundUid;
            if (!force
                    && now - p.getLong(throttleKey, 0) < 6 * 3600_000L) {
                return;
            }
            String version = "";
            try {
                PackageInfo info = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                version = info.versionName == null ? "" : info.versionName;
            } catch (Exception ignored) {}
            JSONObject args = new JSONObject()
                    .put("p_device_key_hash", deviceKeyHash())
                    .put("p_device_model", Build.MODEL)
                    .put("p_manufacturer", Build.MANUFACTURER)
                    .put("p_platform", "Android")
                    .put("p_system_version", Build.VERSION.RELEASE)
                    .put("p_app_name", "Flash X")
                    .put("p_app_version", version)
                    .put("p_package_name", context.getPackageName())
                    .put("p_timezone", TimeZone.getDefault().getID())
                    .put("p_locale", Locale.getDefault().toLanguageTag());
            client.rpc("register_my_session", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) return;
                            p.edit()
                                    .putLong("last_register_at_"
                                                    + client.getUserId(),
                                            System.currentTimeMillis())
                                    .apply();
                            if (row.optBoolean("revoked", false)
                                    && boundUid.equals(client.getUserId())) {
                                // Owner terminated this device from
                                // Settings > Devices on another device.
                                FileLog.d("FlashSessions: session revoked"
                                        + " by owner, clearing local session");
                                client.clearSession();
                                return;
                            }
                            String alertMessageId =
                                    row.optString("alert_message_id", "");
                            if (row.optBoolean("alert", false)
                                    && !alertMessageId.isEmpty()) {
                                FlashPush.requestLoginAlertPush(alertMessageId);
                            }
                        }
                        @Override public void onError(int c, String m) {
                            // Never block login/foreground on this.
                            FileLog.d("FlashSessions register: " + c);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}

