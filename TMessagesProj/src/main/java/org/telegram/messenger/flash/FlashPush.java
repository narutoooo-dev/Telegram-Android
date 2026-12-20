package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

/**
 * FCM token registration to Naruto's own Supabase server (device_tokens,
 * RLS: own rows only). Push SENDING happens server-side later once the
 * Firebase service-account key is entered securely; no sending key is
 * ever embedded in the app or sent in chat.
 */
public final class FlashPush {
    private FlashPush() {}

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_push", Context.MODE_PRIVATE);
    }

    /** Called from GcmPushListenerService.onNewToken (original service). */
    public static void onNewToken(String token) {
        if (token == null || token.isEmpty()) return;
        prefs().edit().putString("fcm_token", token).apply();
        register(token);
    }

    /** Called after login: fetch current token and register it. */
    public static void registerCurrent() {
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (task.isSuccessful() && task.getResult() != null) {
                    onNewToken(task.getResult());
                } else {
                    String saved = prefs().getString("fcm_token", null);
                    if (saved != null) register(saved);
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void register(String token) {
        FlashSupabaseClient client =
                FlashSupabaseClient.get(ApplicationLoader.applicationContext);
        if (!client.isLoggedIn()) return; // registered after login instead
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", client.getUserId())
                    .put("token", token)
                    .put("platform", "android")
                    .put("package_name",
                            ApplicationLoader.applicationContext.getPackageName());
            client.insert("device_tokens", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FileLog.d("FlashPush token registered");
                        }
                        @Override public void onError(int code, String msg) {
                            // Token already known: refresh owner/package.
                            try {
                                JSONObject patch = new JSONObject()
                                        .put("user_id", client.getUserId())
                                        .put("package_name", ApplicationLoader
                                                .applicationContext.getPackageName());
                                client.update("device_tokens",
                                        "token=eq." + token, patch,
                                        new FlashSupabaseClient.Callback<JSONArray>() {
                                            @Override public void onSuccess(JSONArray r) {}
                                            @Override public void onError(int c, String m) {}
                                        });
                            } catch (Exception ignored) {}
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
