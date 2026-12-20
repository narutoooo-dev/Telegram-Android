package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Auth behind the ORIGINAL registration screens (no invented screens):
 *  - Phone + password with reverse-WhatsApp verification is the primary
 *    flow Naruto chose; it activates when WHATSAPP_VERIFY_NUMBER + the
 *    Meta Cloud API webhook are configured server-side. The client shows
 *    the original code-entry screen, the user sends the shown code FROM
 *    their WhatsApp TO our number, the server webhook marks the
 *    phone_verification_sessions row verified (hashes only), then the
 *    client exchanges the verified session + password for a Supabase JWT
 *    via the server function (to be deployed as an Edge Function; the
 *    schema side is already live in v2).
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
        client.select("profiles", "id=eq." + uid + "&select=*",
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

    public void signOut() {
        client.request("POST", FlashServerConfig.AUTH_URL + "/logout", new JSONObject(), true,
                new FlashSupabaseClient.Callback<JSONObject>() {
                    @Override public void onSuccess(JSONObject r) { client.clearSession(); }
                    @Override public void onError(int c, String m) { client.clearSession(); }
                });
    }
}
