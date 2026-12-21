package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.telegram.messenger.FileLog;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal Supabase REST/Auth client on HttpURLConnection + org.json only,
 * so it compiles inside the original Telegram codebase with NO new Gradle
 * dependency. All calls are async on a small pool; callbacks run on the
 * pool thread — post to the UI thread in the calling screen code
 * (AndroidUtilities.runOnUIThread in the original app).
 *
 * Session (access/refresh token, user id) persists in SharedPreferences.
 * RLS on the server is the security boundary; this client only carries the
 * user's own JWT.
 */
public final class FlashSupabaseClient {
    public interface Callback<T> {
        void onSuccess(T result);
        void onError(int httpCode, String message);
    }

    // A throwing callback must never kill a pool thread (Android kills the
    // whole process on an uncaught thread exception) and must never be
    // re-reported as a network error (double callback into original code).
    // It also must not vanish: log it and surface the original error
    // bulletin (retry stays in the original screen, session untouched).
    // VirtualMachineError is rethrown: continuing after OOM is unsafe.
    private static <T> void safeSuccess(Callback<T> cb, T result) {
        if (cb == null) return;
        try { cb.onSuccess(result); } catch (VirtualMachineError e) { throw e; }
        catch (Throwable e) {
            FileLog.e("FlashSupabaseClient success callback");
            FileLog.e(e);
            FlashGuard.ui("supabase-callback", () ->
                    org.telegram.ui.Components.BulletinFactory.showError("FLASH_ERROR"));
        }
    }

    private static void safeError(Callback<?> cb, int code, String msg) {
        if (cb == null) return;
        try { cb.onError(code, msg); } catch (VirtualMachineError e) { throw e; }
        catch (Throwable e) {
            FileLog.e("FlashSupabaseClient error callback http=" + code);
            FileLog.e(e);
        }
    }

    private static FlashSupabaseClient instance;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final SharedPreferences prefs;
    private String accessToken;
    private String refreshToken;
    private String userId;

    private FlashSupabaseClient(Context context) {
        prefs = context.getSharedPreferences("flash_server_session", Context.MODE_PRIVATE);
        accessToken = prefs.getString("access_token", null);
        refreshToken = prefs.getString("refresh_token", null);
        userId = prefs.getString("user_id", null);
    }

    public static synchronized FlashSupabaseClient get(Context context) {
        if (instance == null) instance = new FlashSupabaseClient(context.getApplicationContext());
        return instance;
    }

    public boolean isLoggedIn() { return accessToken != null && userId != null; }
    public String getUserId() { return userId; }
    public String getAccessToken() { return accessToken; }

    void saveSession(String access, String refresh, String uid) {
        accessToken = access; refreshToken = refresh; userId = uid;
        prefs.edit().putString("access_token", access)
                .putString("refresh_token", refresh)
                .putString("user_id", uid).apply();
    }

    public void clearSession() {
        accessToken = refreshToken = userId = null;
        prefs.edit().clear().apply();
    }

    /** Generic JSON request. path is absolute URL. body may be null. */
    public void request(String method, String url, JSONObject body, boolean auth,
                        Callback<JSONObject> callback) {
        pool.execute(() -> {
            try {
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth);
                FlashConnection.onHttpReached();
                safeSuccess(callback, text == null || text.isEmpty()
                        ? new JSONObject() : new JSONObject(text));
            } catch (HttpError e) {
                reportHttp(e.code);
                if (e.code == 401 && auth && refreshToken != null && refreshOnce()) {
                    request(method, url, body, auth, callback); // retry once
                } else {
                    safeError(callback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure();
                safeError(callback, -1, String.valueOf(e.getMessage()));
            }
        });
    }

    // Any HTTP status means our server was reached (header: Connected);
    // gateway statuses mean it effectively was not.
    private static void reportHttp(int code) {
        if (code == 502 || code == 503 || code == 504) {
            FlashConnection.onTransportFailure();
        } else {
            FlashConnection.onHttpReached();
        }
    }

    /** Same as request() but the response is a JSON array (PostgREST lists). */
    public void requestArray(String method, String url, JSONObject body,
                             Callback<JSONArray> callback) {
        requestArray(method, url, body, true, callback);
    }

    public void requestArray(String method, String url, JSONObject body, boolean auth,
                             Callback<JSONArray> callback) {
        pool.execute(() -> {
            try {
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth);
                FlashConnection.onHttpReached();
                if (text == null || text.isEmpty()) {
                    safeSuccess(callback, new JSONArray());
                } else {
                    String t = text.trim();
                    // PostgREST: table/RPC-table = array, composite RPC = object,
                    // scalar RPC (uuid/void) = JSON string/number. Wrap non-arrays.
                    safeSuccess(callback, t.startsWith("[") ? new JSONArray(t)
                            : new JSONArray().put(t.startsWith("{") ? new JSONObject(t) : t));
                }
            } catch (HttpError e) {
                reportHttp(e.code);
                if (auth && e.code == 401 && refreshToken != null && refreshOnce()) {
                    requestArray(method, url, body, true, callback);
                } else {
                    safeError(callback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure();
                safeError(callback, -1, String.valueOf(e.getMessage()));
            }
        });
    }

    static final class HttpError extends Exception {
        final int code;
        HttpError(int code, String message) { super(message); this.code = code; }
    }

    /** Blocking raw request; call only off the UI thread. Returns body text. */
    String rawRequest(String method, String url, byte[] body, String contentType,
                      boolean auth) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setRequestProperty("apikey", FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
        conn.setRequestProperty("Authorization", "Bearer "
                + (auth && accessToken != null ? accessToken
                   : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("Prefer", "return=representation");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
        }
        if (code < 200 || code >= 300) throw new HttpError(code, sb.toString());
        return sb.toString();
    }

    private synchronized boolean refreshOnce() {
        try {
            JSONObject body = new JSONObject().put("refresh_token", refreshToken);
            String text = rawRequest("POST",
                    FlashServerConfig.AUTH_URL + "/token?grant_type=refresh_token",
                    body.toString().getBytes(StandardCharsets.UTF_8),
                    "application/json", false);
            JSONObject json = new JSONObject(text);
            saveSession(json.getString("access_token"), json.getString("refresh_token"),
                    json.getJSONObject("user").getString("id"));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // Sensitive profiles columns (phone_hash, recovery_email) are revoked
    // from anon/authenticated in migration v21. Any profiles query that
    // would expand to "*" (select or return=representation) must name the
    // safe columns explicitly or Postgres denies the whole request.
    static final String PROFILE_SAFE_SELECT =
            "id,username,display_name,first_name,last_name,bio,avatar_url,"
            + "is_verified,is_official,is_premium,premium_until,role,is_banned,"
            + "created_at,updated_at,last_seen_at,is_scam,is_fake,birthday,"
            + "color_index,profile_color_index,emoji_status_document_id,"
            + "background_emoji_id,profile_background_emoji_id,"
            + "personal_channel_id,business,collectible_style,"
            + "emoji_status_until";

    private static String safeProfilesQuery(String table, String query) {
        if (!"profiles".equals(table)) return query;
        String q = query == null ? "" : query;
        if (q.contains("select=*")) {
            q = q.replace("select=*", "select=" + PROFILE_SAFE_SELECT);
        } else if (!q.contains("select=")) {
            q = q + (q.isEmpty() ? "" : "&") + "select=" + PROFILE_SAFE_SELECT;
        }
        return q;
    }

    /** PostgREST table query helper: GET /rest/v1/<table>?<query> */
    public void select(String table, String query, Callback<JSONArray> callback) {
        requestArray("GET", FlashServerConfig.REST_URL + "/" + table + "?"
                + safeProfilesQuery(table, query), null, callback);
    }

    /** PostgREST insert; returns inserted rows. */
    public void insert(String table, JSONObject row, Callback<JSONArray> callback) {
        String suffix = "profiles".equals(table)
                ? "?select=" + PROFILE_SAFE_SELECT : "";
        requestArray("POST", FlashServerConfig.REST_URL + "/" + table + suffix, row, callback);
    }

    /** PostgREST update; returns updated rows. */
    public void update(String table, String query, JSONObject row, Callback<JSONArray> callback) {
        requestArray("PATCH", FlashServerConfig.REST_URL + "/" + table + "?"
                + safeProfilesQuery(table, query), row, callback);
    }

    /** PostgREST delete; RLS decides what may actually be removed. */
    public void delete(String table, String query, Callback<JSONArray> callback) {
        requestArray("DELETE", FlashServerConfig.REST_URL + "/" + table + "?" + query, null, callback);
    }

    /** Blocking binary request for Storage upload/download. Range may be null. */
    byte[] rawBytes(String method, String url, byte[] body, String contentType,
                    boolean auth, String range) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(120000);
        conn.setRequestProperty("apikey", FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
        conn.setRequestProperty("Authorization", "Bearer "
                + (auth && accessToken != null ? accessToken
                   : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        if (range != null) conn.setRequestProperty("Range", range);
        if (body != null) {
            conn.setDoOutput(true);
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("x-upsert", "true");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[32768];
            int read;
            while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
        }
        if (code < 200 || code >= 300) {
            throw new HttpError(code, new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
        return out.toByteArray();
    }

    /** PostgREST upsert insert (Prefer merge-duplicates). */
    public void upsert(String table, String onConflict, JSONObject row,
                       Callback<JSONArray> callback) {
        pool.execute(() -> {
            try {
                String url = FlashServerConfig.REST_URL + "/" + table
                        + (onConflict == null ? "" : "?on_conflict=" + onConflict);
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("apikey", FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
                conn.setRequestProperty("Authorization", "Bearer "
                        + (accessToken != null ? accessToken
                           : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Prefer",
                        "resolution=merge-duplicates,return=representation");
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(row.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300
                        ? conn.getInputStream() : conn.getErrorStream();
                StringBuilder sb = new StringBuilder();
                if (in != null) {
                    try (BufferedReader r = new BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                    }
                }
                if (code < 200 || code >= 300) throw new HttpError(code, sb.toString());
                FlashConnection.onHttpReached();
                String text = sb.toString().trim();
                safeSuccess(callback, text.startsWith("[") ? new JSONArray(text)
                        : new JSONArray().put(text.isEmpty() ? new JSONObject()
                                : new JSONObject(text)));
            } catch (HttpError e) {
                reportHttp(e.code);
                safeError(callback, e.code, e.getMessage());
            } catch (Exception e) {
                FlashConnection.onTransportFailure();
                safeError(callback, -1, String.valueOf(e.getMessage()));
            }
        });
    }

    /** PostgREST RPC: POST /rest/v1/rpc/<fn> */
    public void rpc(String fn, JSONObject args, Callback<JSONArray> callback) {
        requestArray("POST", FlashServerConfig.REST_URL + "/rpc/" + fn, args, callback);
    }

    /**
     * RPC with the publishable (anon) key only, never a saved session token.
     * Login-start RPCs must use this: a stale/revoked access token left in
     * prefs from a previous sign-in makes PostgREST reject the request with
     * 401 before the function runs, so no verification session is created
     * and the original phone screen silently goes nowhere (2026-12-20).
     */
    public void rpcAnon(String fn, JSONObject args, Callback<JSONArray> callback) {
        requestArray("POST", FlashServerConfig.REST_URL + "/rpc/" + fn, args, false, callback);
    }
}


