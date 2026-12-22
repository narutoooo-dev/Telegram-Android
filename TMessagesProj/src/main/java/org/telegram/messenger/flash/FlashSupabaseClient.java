package org.telegram.messenger.flash;

import android.content.Context;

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
 * Session (access/refresh token, user id) persists encrypted in the
 * Android Keystore via FlashSessionStore, committed synchronously so a
 * rotated refresh token survives process death. The access token is
 * short-lived by design; the refresh token restores the session
 * automatically after reopen/restart/update, and only an explicit
 * logout or a server-side revocation/force-logout/ban ends it — a
 * network failure never does. RLS on the server is the security
 * boundary; this client only carries the user's own JWT.
 */
public final class FlashSupabaseClient {
    public interface Callback<T> {
        void onSuccess(T result);
        void onError(int httpCode, String message);
    }

    // A throwing callback must never kill a pool thread (Android kills the
    // whole process on an uncaught thread exception) and must never be
    // re-reported as a network error (double callback into original code).
    // It also must not vanish: log it. It must NOT banner either: the
    // server call succeeded, and a mapping/callback throw during
    // background sync (channel-open views/full/reactions/dialogs)
    // rendered the generic "An error occurred." pill over visible
    // messages (2026-12-21). Same rule as FlashBridge.ok().
    // VirtualMachineError is rethrown: continuing after OOM is unsafe.
    private <T> void safeSuccess(Callback<T> cb, T result) {
        if (cb == null) return;
        try {
            callbackPool.execute(() -> {
                try { cb.onSuccess(result); }
                catch (VirtualMachineError e) { throw e; }
                catch (Throwable e) {
                    FileLog.e("FlashSupabaseClient success callback");
                    FileLog.e(e);
                }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private void safeError(Callback<?> cb, int code, String msg) {
        if (cb == null) return;
        try {
            callbackPool.execute(() -> {
                try { cb.onError(code, msg); }
                catch (VirtualMachineError e) { throw e; }
                catch (Throwable e) {
                    FileLog.e("FlashSupabaseClient error callback http=" + code);
                    FileLog.e(e);
                }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    /**
     * org.json optString() turns a JSON null into the literal text "null"
     * (JSONObject.NULL.toString()), which then rendered as a real label /
     * name / username chip in original screens (member tag "null",
     * 2026-12-21). Strip null-valued keys recursively at the parse
     * boundary so every optString/optJSONObject falls back correctly.
     * isNull(key) still returns true for a missing key, so existing
     * isNull checks keep their meaning.
     */
    static JSONObject stripNulls(JSONObject json) {
        if (json == null) return null;
        java.util.Iterator<String> keys = json.keys();
        java.util.ArrayList<String> remove = new java.util.ArrayList<>();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = json.opt(key);
            if (value == null || value == JSONObject.NULL) {
                remove.add(key);
            } else if (value instanceof JSONObject) {
                stripNulls((JSONObject) value);
            } else if (value instanceof JSONArray) {
                stripNulls((JSONArray) value);
            }
        }
        for (String key : remove) json.remove(key);
        return json;
    }

    static JSONArray stripNulls(JSONArray array) {
        if (array == null) return null;
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (value instanceof JSONObject) stripNulls((JSONObject) value);
            else if (value instanceof JSONArray) stripNulls((JSONArray) value);
        }
        return array;
    }

    private static FlashSupabaseClient instance;
    // 12 network threads: startup + screen-open waves (dialogs,
    // profile, stories, gifts, presence, emoji) fire in parallel;
    // fewer threads serialised them behind each other (and behind
    // any slow request) on every reopen/screen entry, which read
    // as "internet off" while the server answered in ~1-50 ms.
    private final ExecutorService pool = Executors.newFixedThreadPool(12);
    // Callbacks (JSON->TL mapping, DB merges) used to run ON the
    // network pool, so heavy mapping starved new requests of
    // threads. They now run on their own pool; callbacks were
    // already concurrent/unordered on the shared pool, so no
    // ordering contract changes.
    private final ExecutorService callbackPool =
            Executors.newFixedThreadPool(8);
    // In-flight identical GETs (same URL+auth) coalesce: several
    // original surfaces ask for the same rows at once on screen
    // entry; one round trip now answers all of them.
    private final java.util.concurrent.ConcurrentHashMap<String,
            java.util.List<Callback<JSONArray>>> inFlightGets =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final FlashSessionStore store;
    private volatile String accessToken;
    private volatile String refreshToken;
    private volatile String userId;

    private FlashSupabaseClient(Context context) {
        store = new FlashSessionStore(context, "flash_server_session");
        accessToken = store.get("access_token");
        refreshToken = store.get("refresh_token");
        userId = store.get("user_id");
        if (userId == null && accessToken != null) {
            // Partial read (one value undecryptable): recover identity
            // from the access token instead of demanding a fresh login
            // while a valid refresh token sits in the store.
            userId = FlashSessionStore.jwtSubject(accessToken);
        }
        // Migrate legacy plaintext values to Keystore ciphertext (and
        // keep the session across the update that introduced this).
        // Only when the WHOLE session read back: saveSession writes
        // nulls as removals, so migrating a partial read (one value
        // undecryptable/type-drifted) would delete the surviving
        // user_id/refresh token and strand a live session at login.
        if (accessToken != null && refreshToken != null && userId != null
                && store.hasLegacyPlaintext("access_token", "refresh_token", "user_id")) {
            saveSession(accessToken, refreshToken, userId);
        }
    }

    public static synchronized FlashSupabaseClient get(Context context) {
        if (instance == null) {
            Context ctx = context != null ? context
                    : org.telegram.messenger.ApplicationLoader.applicationContext;
            if (ctx == null) {
                throw new IllegalStateException("no application context yet");
            }
            instance = new FlashSupabaseClient(ctx.getApplicationContext());
        }
        return instance;
    }

    /** A valid refresh token alone is a live session: the access token
     *  is re-minted automatically, expiry never means "log in again". */
    public boolean isLoggedIn() {
        return (accessToken != null || refreshToken != null) && userId != null;
    }
    public String getUserId() { return userId; }
    public String getAccessToken() { return accessToken; }

    void saveSession(String access, String refresh, String uid) {
        accessToken = access; refreshToken = refresh; userId = uid;
        java.util.Map<String, String> session = new java.util.LinkedHashMap<>();
        session.put("access_token", access);
        session.put("refresh_token", refresh);
        session.put("user_id", uid);
        // Synchronous commit: rotation revokes the old refresh token
        // server-side, so the new pair must be on disk before use.
        store.putAll(session);
    }

    public void clearSession() {
        accessToken = refreshToken = userId = null;
        store.clear("access_token", "refresh_token", "user_id");
    }

    /**
     * Proactively refresh when the access token is expired or about to
     * expire (reopen/restart/update, realtime reconnect). No-op when
     * fresh or logged out; a transient failure keeps the session and
     * the next 401 retries the refresh once.
     */
    public void ensureFreshSession() {
        if (refreshToken == null) return;
        if (accessToken != null
                && FlashSessionStore.jwtSecondsLeft(accessToken) > 60) return;
        final String stale = accessToken;
        try {
            pool.execute(() -> refreshOnce(stale));
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Pool unavailable: session kept, next 401 retries refresh.
        }
    }

    /** Generic JSON request. path is absolute URL. body may be null. */
    public void request(String method, String url, JSONObject body, boolean auth,
                        Callback<JSONObject> callback) {
        request(method, url, body, auth, callback, false);
    }

    private void request(String method, String url, JSONObject body, boolean auth,
                         Callback<JSONObject> callback, boolean retried) {
        pool.execute(() -> {
            String sentToken = accessToken;
            try {
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth);
                FlashConnection.onHttpReached();
                safeSuccess(callback, text == null || text.isEmpty()
                        ? new JSONObject() : stripNulls(new JSONObject(text)));
            } catch (HttpError e) {
                reportHttp(e.code);
                // Expired access token: refresh (rotating) and retry the
                // SAME request exactly once. Never loop, never log out.
                if (e.code == 401 && auth && !retried
                        && refreshToken != null && refreshOnce(sentToken)) {
                    request(method, url, body, auth, callback, true);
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
        requestArray(method, url, body, auth, callback, false);
    }

    private void requestArray(String method, String url, JSONObject body, boolean auth,
                              Callback<JSONArray> callback, boolean retried) {
        // Coalesce identical in-flight GETs (select() only; RPCs are
        // POST and never deduped). Waiters get the same parsed rows;
        // callers treat select results as read-only.
        final String dedupKey = "GET".equals(method) && body == null
                && callback != null && !retried
                ? url + "|" + auth + "|" + accessToken : null;
        if (dedupKey != null) {
            synchronized (inFlightGets) {
                java.util.List<Callback<JSONArray>> waiters =
                        inFlightGets.get(dedupKey);
                if (waiters != null) {
                    waiters.add(callback);
                    return;
                }
                java.util.List<Callback<JSONArray>> first =
                        new java.util.ArrayList<>();
                first.add(callback);
                inFlightGets.put(dedupKey, first);
            }
            final Callback<JSONArray> original = callback;
            callback = new Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    for (Callback<JSONArray> waiter
                            : drainDedup(dedupKey, original)) {
                        // Deep copy per waiter: some callers mutate
                        // row JSON (media kind heals etc.).
                        JSONArray copy = rows;
                        try {
                            copy = new JSONArray(rows.toString());
                        } catch (Exception ignored) {}
                        safeSuccess(waiter, copy);
                    }
                }
                @Override public void onError(int code, String msg) {
                    for (Callback<JSONArray> waiter
                            : drainDedup(dedupKey, original)) {
                        safeError(waiter, code, msg);
                    }
                }
            };
        }
        final Callback<JSONArray> effectiveCallback = callback;
        pool.execute(() -> {
            String sentToken = accessToken;
            try {
                String text = rawRequest(method, url,
                        body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                        "application/json", auth);
                FlashConnection.onHttpReached();
                if (text == null || text.isEmpty()) {
                    safeSuccess(effectiveCallback, new JSONArray());
                } else {
                    String t = text.trim();
                    // PostgREST: table/RPC-table = array, composite RPC = object,
                    // scalar RPC (uuid/void) = JSON string/number. Wrap non-arrays.
                    safeSuccess(effectiveCallback, stripNulls(t.startsWith("[") ? new JSONArray(t)
                            : new JSONArray().put(t.startsWith("{") ? new JSONObject(t) : t)));
                }
            } catch (HttpError e) {
                reportHttp(e.code);
                if (auth && e.code == 401 && !retried
                        && refreshToken != null && refreshOnce(sentToken)) {
                    requestArray(method, url, body, true, effectiveCallback, true);
                } else {
                    safeError(effectiveCallback, e.code, e.getMessage());
                }
            } catch (Exception e) {
                FlashConnection.onTransportFailure();
                safeError(effectiveCallback, -1, String.valueOf(e.getMessage()));
            }
        });
    }

    private java.util.List<Callback<JSONArray>> drainDedup(
            String key, Callback<JSONArray> fallback) {
        java.util.List<Callback<JSONArray>> waiters;
        synchronized (inFlightGets) {
            waiters = inFlightGets.remove(key);
        }
        if (waiters == null || waiters.isEmpty()) {
            waiters = new java.util.ArrayList<>();
            waiters.add(fallback);
        }
        return waiters;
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
        // Fail fast enough that a dead route surfaces as Connecting
        // and retries, instead of a 15 s + 30 s silent stall per
        // request on mobile data. Keep-alive reuses the TLS session
        // across the parallel startup requests.
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(15000);
        conn.setRequestProperty("Connection", "keep-alive");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        // External media (searched GIFs) must not receive our Supabase
        // headers: only our own storage/API hosts get them.
        if (auth || url.startsWith(FlashServerConfig.STORAGE_URL)
                || url.startsWith(FlashServerConfig.SUPABASE_URL)) {
            conn.setRequestProperty("apikey",
                    FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
            conn.setRequestProperty("Authorization", "Bearer "
                    + (auth && accessToken != null ? accessToken
                       : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        }
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("Prefer", "return=representation");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        if (in != null && "gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new java.util.zip.GZIPInputStream(in);
        }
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

    /**
     * Single-flight refresh-token rotation. Concurrent 401s queue here;
     * the first rotates and commits the new pair, the rest see the
     * access token already changed and reuse it instead of presenting
     * the same refresh token twice (reuse can revoke the whole session
     * family server-side). Returns true when a fresh access token is
     * ready. A definitive server rejection (revoked / force-logged-out
     * / banned) clears the session — that, explicit logout, and
     * permission removal are the only ways a session ends. A network
     * or 5xx failure keeps the session untouched for the next attempt.
     */
    private synchronized boolean refreshOnce(String staleAccessToken) {
        if (refreshToken == null) return false;
        if (staleAccessToken != null && !staleAccessToken.equals(accessToken)
                && accessToken != null
                && FlashSessionStore.jwtSecondsLeft(accessToken) > 0) {
            return true; // another thread already refreshed
        }
        final String usedRefreshToken = refreshToken;
        try {
            JSONObject body = new JSONObject().put("refresh_token", usedRefreshToken);
            String text = rawRequest("POST",
                    FlashServerConfig.AUTH_URL + "/token?grant_type=refresh_token",
                    body.toString().getBytes(StandardCharsets.UTF_8),
                    "application/json", false);
            JSONObject json = new JSONObject(text);
            if (!usedRefreshToken.equals(refreshToken)) {
                // A logout or a fresh login replaced the session while
                // this refresh was in flight: never resurrect/overwrite it.
                return refreshToken != null;
            }
            saveSession(json.getString("access_token"), json.getString("refresh_token"),
                    json.getJSONObject("user").getString("id"));
            return true;
        } catch (HttpError e) {
            String msg = e.getMessage() == null ? "" : e.getMessage();
            // Only a definitive grant rejection ends the session. A bare
            // 400 (proxy/shape/rate-limit) or a rejection of a token that
            // a newer login already replaced must not wipe a live session.
            boolean rejected = msg.contains("invalid_grant")
                    || msg.contains("refresh_token_not_found")
                    || msg.contains("refresh_token_already_used")
                    || (e.code == 403 && msg.contains("banned"));
            if (rejected && usedRefreshToken.equals(refreshToken)) clearSession();
            return false;
        } catch (Exception e) {
            return false; // transient: session preserved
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

    /** Blocking binary request for Storage upload/download. Range may be
     *  null. An expired access token refreshes and retries exactly once,
     *  same as the JSON paths (this path used to fail uploads/downloads
     *  outright after the access token expired). */
    byte[] rawBytes(String method, String url, byte[] body, String contentType,
                    boolean auth, String range) throws Exception {
        String sentToken = accessToken;
        try {
            return rawBytesOnce(method, url, body, contentType, auth, range);
        } catch (HttpError e) {
            if (auth && e.code == 401 && refreshToken != null
                    && refreshOnce(sentToken)) {
                return rawBytesOnce(method, url, body, contentType, auth, range);
            }
            throw e;
        }
    }

    private byte[] rawBytesOnce(String method, String url, byte[] body,
                                String contentType, boolean auth, String range)
            throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(120000);
        conn.setRequestProperty("Connection", "keep-alive");
        if (auth || url.startsWith(FlashServerConfig.STORAGE_URL)
                || url.startsWith(FlashServerConfig.SUPABASE_URL)) {
            conn.setRequestProperty("apikey",
                    FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
            conn.setRequestProperty("Authorization", "Bearer "
                    + (auth && accessToken != null ? accessToken
                       : FlashServerConfig.SUPABASE_PUBLISHABLE_KEY));
        }
        if (range != null) conn.setRequestProperty("Range", range);
        if (body != null) {
            conn.setDoOutput(true);
            if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
            conn.setRequestProperty("x-upsert", "true");
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        if (in != null && "gzip".equalsIgnoreCase(conn.getContentEncoding())) {
            in = new java.util.zip.GZIPInputStream(in);
        }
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
        upsert(table, onConflict, row, callback, false);
    }

    private void upsert(String table, String onConflict, JSONObject row,
                        Callback<JSONArray> callback, boolean retried) {
        pool.execute(() -> {
            String sentToken = accessToken;
            try {
                String url = FlashServerConfig.REST_URL + "/" + table
                        + (onConflict == null ? "" : "?on_conflict=" + onConflict);
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("Connection", "keep-alive");
                conn.setRequestProperty("Accept-Encoding", "gzip");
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
                if (in != null && "gzip".equalsIgnoreCase(
                        conn.getContentEncoding())) {
                    in = new java.util.zip.GZIPInputStream(in);
                }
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
                safeSuccess(callback, stripNulls(text.startsWith("[") ? new JSONArray(text)
                        : new JSONArray().put(text.isEmpty() ? new JSONObject()
                                : new JSONObject(text))));
            } catch (HttpError e) {
                reportHttp(e.code);
                if (e.code == 401 && !retried && refreshToken != null
                        && refreshOnce(sentToken)) {
                    upsert(table, onConflict, row, callback, true);
                } else {
                    safeError(callback, e.code, e.getMessage());
                }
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







