package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Auth behind the ORIGINAL registration screens (no invented screens):
 *  - Phone with reverse Telegram-bot verification is the primary flow
 *    Naruto chose (2026-12-20, replacing WhatsApp for this app): original
 *    phone screen -> app opens the bot with a digits-only code -> user
 *    sends the code and shares their phone number once -> server matches
 *    shared number + code + open session -> original code screen
 *    completes. Bot username is server-configured (app_config); bot token
 *    lives only in Edge Function secrets. See FlashBridge.
 *  - Email + password fallback below is fully wired to Supabase Auth NOW.
 *    Note: mailer_autoconfirm was enabled 2026-12-20 for device testing, so
 *    email signup returns a session immediately. Revisit before public
 *    launch (custom SMTP + confirmation, or phone reverse-WhatsApp).
 */
public final class FlashAuth {
    private final FlashSupabaseClient client;

    public FlashAuth(FlashSupabaseClient client) { this.client = client; }

    public void signUpEmail(String email, String password, String displayName,
                            FlashSupabaseClient.Callback<JSONObject> callback) {
        try {
            JSONObject body = new JSONObject()
                    .put("email", email)
                    .put("password", password)
                    .put("data", new JSONObject().put("display_name", displayName));
            client.request("POST", FlashServerConfig.AUTH_URL + "/signup", body, false,
                    new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            if (json.has("access_token")) {
                                onSession(json, displayName, callback);
                            } else {
                                // Email confirmation pending (autoconfirm off).
                                callback.onSuccess(json);
                            }
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onError(code, msg);
                        }
                    });
        } catch (Exception e) {
            callback.onError(-1, String.valueOf(e.getMessage()));
        }
    }

    public void signInEmail(String email, String password,
                            FlashSupabaseClient.Callback<JSONObject> callback) {
        try {
            JSONObject body = new JSONObject().put("email", email).put("password", password);
            client.request("POST",
                    FlashServerConfig.AUTH_URL + "/token?grant_type=password", body, false,
                    new FlashSupabaseClient.Callback<JSONObject>() {
                        @Override public void onSuccess(JSONObject json) {
                            onSession(json, null, callback);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onError(code, msg);
                        }
                    });
        } catch (Exception e) {
            callback.onError(-1, String.valueOf(e.getMessage()));
        }
    }

    private void onSession(JSONObject json, String displayName,
                           FlashSupabaseClient.Callback<JSONObject> callback) {
        try {
            String uid = json.getJSONObject("user").getString("id");
            client.saveSession(json.getString("access_token"),
                    json.getString("refresh_token"), uid);
            ensureProfile(uid, displayName, callback, json);
        } catch (Exception e) {
            callback.onError(-1, String.valueOf(e.getMessage()));
        }
    }

    /** Create the public.profiles row on first login (RLS: own row only). */
    private void ensureProfile(String uid, String displayName,
                               FlashSupabaseClient.Callback<JSONObject> callback,
                               JSONObject sessionJson) {
        client.select("profiles", "id=eq." + uid + "&select=id,username,display_name",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        if (rows.length() > 0) { callback.onSuccess(sessionJson); return; }
                        try {
                            JSONObject row = new JSONObject()
                                    .put("id", uid)
                                    .put("display_name", displayName == null ? "" : displayName);
                            client.insert("profiles", row,
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r) {
                                            callback.onSuccess(sessionJson);
                                        }
                                        @Override public void onError(int c, String m) {
                                            callback.onError(c, m);
                                        }
                                    });
                        } catch (Exception e) {
                            callback.onError(-1, String.valueOf(e.getMessage()));
                        }
                    }
                    @Override public void onError(int code, String msg) {
                        callback.onError(code, msg);
                    }
                });
    }

    /** Accept a session minted by the phone-login Edge Function. */
    public void acceptSession(JSONObject json,
                              FlashSupabaseClient.Callback<JSONObject> callback) {
        onSession(json, null, callback);
    }

    public void signOut() {
        final String uid = client.getUserId();
        final String access = client.getAccessToken();
        try { FlashPush.unregisterCurrent(); } catch (Exception ignored) {}
        // Explicit logout removes the account from THIS device at
        // once, synchronously and regardless of network: the stored
        // session is cleared before anything else, so no cold-start
        // restore, TL-request restore or profile tab can resurrect
        // it. Only this slot is cleared; other accounts and the
        // server account itself are untouched.
        client.clearSessionIfMatches(uid, access);
        if (uid != null && uid.equals(client.getUserId())) {
            client.clearSession();
        }
        // scope=local: end THIS app's session only. The default global
        // scope revoked every session of the account, including Flash
        // Admin's, so logging out here forced a fresh Admin login too.
        // Revoked with the captured token, after the local clear.
        client.requestWithToken("POST",
                FlashServerConfig.AUTH_URL + "/logout?scope=local",
                new JSONObject(), access);
    }
}
