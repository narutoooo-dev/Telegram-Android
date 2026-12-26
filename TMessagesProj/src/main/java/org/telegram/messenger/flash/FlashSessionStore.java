package org.telegram.messenger.flash;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.LinkedHashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encrypted, durable storage for the Supabase session (access token,
 * refresh token, user id) shared by the main app and Flash Admin.
 *
 * Why this exists (2026-12-21, "Admin asks me to log in every time"):
 *  - Tokens used to sit in plaintext SharedPreferences written with
 *    apply(). Supabase ROTATES the refresh token on every refresh and
 *    revokes the previous one, so an apply() that had not reached disk
 *    before process death left a dead refresh token behind: the next
 *    open failed the refresh and the app wiped the session and demanded
 *    a fresh phone+bot login. Every write here is a synchronous
 *    commit() of the whole session at once, so a rotated pair is on
 *    disk before it is ever used.
 *  - Values are AES-256-GCM encrypted with a non-exportable Android
 *    Keystore key (no new Gradle dependency; minSdk 23 has everything
 *    needed). The key never leaves the device and the ciphertext in
 *    the prefs file is useless if copied elsewhere, which also means
 *    an app update keeps the session (same package, same keystore)
 *    while a copied prefs file does not restore it on another device.
 *  - Legacy plaintext values from older builds are read once and
 *    migrated to ciphertext on the next save, so updating the app
 *    does not log anyone out.
 *
 * A decrypt failure returns null WITHOUT deleting the stored value:
 * only an explicit logout, a server-side revocation/force-logout/ban,
 * or a confirmed permission removal may end a session, never a local
 * read hiccup.
 */
public final class FlashSessionStore {
    private static final String PREFIX = "enc1:";
    private final SharedPreferences prefs;
    private final String alias;
    private final Context appContext;
    private final String prefsName;

    public FlashSessionStore(Context context, String prefsName) {
        appContext = context.getApplicationContext();
        this.prefsName = prefsName;
        prefs = appContext
                .getSharedPreferences(prefsName, Context.MODE_PRIVATE);
        alias = "flash_session_" + prefsName;
    }

    // ---- Cross-process session lock (2026-12-24 stable-session) ----
    // SharedPreferences MODE_PRIVATE caches per process and its
    // synchronized methods only lock inside one process, so the main,
    // widget/push background processes (and Admin/Beta variants that
    // share a store name) could rotate the refresh token concurrently:
    // one process presents the token, the server rotates/revokes it,
    // the other process then presents the superseded token and the
    // session looks dead. Refresh + save now run under an OS file
    // lock, and the stored pair is re-read from disk inside the lock
    // (getFresh) so a rotation by another process is adopted instead
    // of fought. The lock is reentrant per thread because saveSession
    // runs inside refreshOnce.
    // Per-store (per-account) JVM lock: the old single global lock was
    // held across the refresh NETWORK call, so account A's slow
    // refresh blocked account B's refresh/save for its whole round
    // trip. Same store still single-flights rotation exactly as
    // before (plus the OS file lock below for other processes).
    private static final java.util.concurrent.ConcurrentHashMap<String,
            java.util.concurrent.locks.ReentrantLock> JVM_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final ThreadLocal<java.util.HashMap<String, Integer>>
            LOCK_DEPTH = new ThreadLocal<>();

    private java.util.concurrent.locks.ReentrantLock jvmLock() {
        return JVM_LOCKS.computeIfAbsent(prefsName,
                k -> new java.util.concurrent.locks.ReentrantLock());
    }

    private int lockDepth() {
        java.util.HashMap<String, Integer> depths = LOCK_DEPTH.get();
        Integer depth = depths == null ? null : depths.get(prefsName);
        return depth == null ? 0 : depth;
    }

    private void setLockDepth(int depth) {
        java.util.HashMap<String, Integer> depths = LOCK_DEPTH.get();
        if (depths == null) {
            depths = new java.util.HashMap<>();
            LOCK_DEPTH.set(depths);
        }
        if (depth <= 0) depths.remove(prefsName);
        else depths.put(prefsName, depth);
        if (depths.isEmpty()) LOCK_DEPTH.remove();
    }
    // Per-store (per-account) lock file: a shared static file meant
    // account B's refresh locked account A's file and vice versa.
    private java.io.RandomAccessFile lockFile;
    private java.nio.channels.FileLock fileLock;

    private boolean processLockHeld;
    private boolean sameJvmOverlap;

    /**
     * Returns true when rotation may safely present the refresh
     * token: OS file lock held, or same-JVM overlap (per-store JVM
     * lock already serialises this process). False means another
     * process held the lock for the whole wait: presenting a
     * possibly-superseded token then could kill the session family,
     * so refresh must adopt/retry instead.
     */
    public boolean acquireProcessLock() {
        int depth = lockDepth();
        if (depth > 0) {
            setLockDepth(depth + 1);
            return processLockHeld;
        }
        jvmLock().lock();
        processLockHeld = true;
        sameJvmOverlap = false;
        try {
            java.io.File dir = appContext.getFilesDir();
            if (dir != null) {
                if (lockFile == null) {
                    lockFile = new java.io.RandomAccessFile(
                            new java.io.File(dir,
                                    "flash_session_" + prefsName + ".lock"),
                            "rw");
                }
                long deadline = System.currentTimeMillis() + 10_000;
                while (fileLock == null && processLockHeld
                        && System.currentTimeMillis() < deadline) {
                    try {
                        fileLock = lockFile.getChannel().tryLock();
                    } catch (java.nio.channels.OverlappingFileLockException e) {
                        // Same JVM, another store instance: the
                        // per-store JVM lock above is the guard.
                        sameJvmOverlap = true;
                        fileLock = null;
                        break;
                    } catch (Throwable ignored) {
                        processLockHeld = false;
                        break;
                    }
                    if (fileLock == null) {
                        try { Thread.sleep(50); }
                        catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                jvmLock().unlock();
                throw (VirtualMachineError) e;
            }
            // Lock unavailable: JVM lock + server reuse window still
            // protect the session; never block login/refresh on it.
        }
        if (fileLock == null && !sameJvmOverlap
                && appContext.getFilesDir() != null) {
            // Another process held it for the full wait (or the lock
            // file failed): caller must not present the token.
            processLockHeld = false;
        }
        setLockDepth(1);
        return processLockHeld;
    }

    public void releaseProcessLock() {
        int depth = lockDepth();
        if (depth > 1) {
            setLockDepth(depth - 1);
            return;
        }
        setLockDepth(0);
        processLockHeld = false;
        sameJvmOverlap = false;
        try {
            if (fileLock != null) {
                try { fileLock.release(); } catch (Throwable ignored) {}
                fileLock = null;
            }
        } finally {
            if (jvmLock().isHeldByCurrentThread()) jvmLock().unlock();
        }
    }

    /**
     * Read a value straight from the prefs file on disk, bypassing
     * this process's SharedPreferences cache. Another process may
     * have rotated and committed a newer session pair; the cached
     * copy here would still hold the superseded refresh token.
     * Falls back to the normal cached get() on any failure.
     */
    public synchronized String getFresh(String key) {
        try {
            java.io.File file = new java.io.File(
                    new java.io.File(appContext.getFilesDir().getParentFile(),
                            "shared_prefs"),
                    prefsName + ".xml");
            if (!file.exists()) return get(key);
            java.io.ByteArrayOutputStream buf =
                    new java.io.ByteArrayOutputStream();
            try (java.io.FileInputStream in =
                         new java.io.FileInputStream(file)) {
                byte[] chunk = new byte[4096];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            }
            String xml = new String(buf.toByteArray(),
                    StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "<string name=\"" + java.util.regex.Pattern.quote(key)
                            + "\">([\\s\\S]*?)</string>").matcher(xml);
            if (!m.find()) return null;
            String raw = m.group(1)
                    .replace("&lt;", "<").replace("&gt;", ">")
                    .replace("&quot;", "\"").replace("&apos;", "'")
                    .replace("&amp;", "&");
            return decrypt(raw);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return get(key);
        }
    }

    private String decrypt(String raw) {
        if (raw == null) return null;
        if (!raw.startsWith(PREFIX)) return raw; // legacy plaintext
        try {
            String[] parts = raw.substring(PREFIX.length()).split(":", 2);
            if (parts.length != 2) return null;
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] cipherText = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(),
                    new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(cipherText), StandardCharsets.UTF_8);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return null;
        }
    }

    /** Decrypted value, legacy plaintext value, or null. Never deletes. */
    public synchronized String get(String key) {
        String raw;
        try {
            raw = prefs.getString(key, null);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Type drift across builds (ClassCastException) must read
            // as "unavailable", never crash cold start in a loop.
            // The stored value is left untouched.
            return null;
        }
        // Decrypt/keystore failure returns null WITHOUT deleting the
        // stored value: caller treats it as unavailable, never as a
        // logout.
        return decrypt(raw);
    }

    /**
     * Encrypt and synchronously commit the whole session map at once.
     * Null values remove their key. Returns false only if encryption or
     * the commit itself failed; callers must then keep using the
     * in-memory session and retry the save on the next refresh instead
     * of treating it as a logout.
     */
    public synchronized boolean putAll(Map<String, String> values) {
        try {
            SharedPreferences.Editor editor = prefs.edit();
            for (Map.Entry<String, String> e : values.entrySet()) {
                if (e.getValue() == null) {
                    editor.remove(e.getKey());
                } else {
                    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                    cipher.init(Cipher.ENCRYPT_MODE, key());
                    String stored = PREFIX
                            + Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP)
                            + ":"
                            + Base64.encodeToString(cipher.doFinal(
                                    e.getValue().getBytes(StandardCharsets.UTF_8)),
                                    Base64.NO_WRAP);
                    editor.putString(e.getKey(), stored);
                }
            }
            return editor.commit();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return false;
        }
    }

    public boolean put(String key, String value) {
        Map<String, String> one = new LinkedHashMap<>();
        one.put(key, value);
        return putAll(one);
    }

    /** True if any named key is present at all, even if its value
     *  currently fails to decrypt (keystore hiccup). Routing uses this
     *  to tell "session stored but unreadable right now" apart from
     *  "genuinely logged out" -- the former must never read as a
     *  logout/Welcome while the account blob still exists. */
    public synchronized boolean hasRaw(String... keys) {
        try {
            for (String k : keys) if (prefs.contains(k)) return true;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
        }
        return false;
    }

    /** True if any named key still holds legacy plaintext (migration due). */
    public synchronized boolean hasLegacyPlaintext(String... keys) {
        try {
            for (String k : keys) {
                String raw = prefs.getString(k, null);
                if (raw != null && !raw.startsWith(PREFIX)) return true;
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
        }
        return false;
    }

    /** Remove exactly the named keys, synchronously. */
    public synchronized void clear(String... keys) {
        SharedPreferences.Editor editor = prefs.edit();
        for (String k : keys) editor.remove(k);
        editor.commit();
    }

    private SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(alias)) {
            return ((KeyStore.SecretKeyEntry) store.getEntry(alias, null))
                    .getSecretKey();
        }
        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    /**
     * Seconds until the JWT access token expires (negative if already
     * expired), or Long.MAX_VALUE if it cannot be parsed. The payload
     * is only read, never trusted: the server still verifies the
     * signature on every request. Used to refresh proactively so an
     * expired access token is never even sent after a reopen.
     */
    /** JWT "sub" claim (user id), read-only; server verifies signature.
     *  Lets a partial session read (user_id undecryptable, tokens fine)
     *  recover its identity instead of stranding a live session at login. */
    private static byte[] jwtPayload(String jwt) {
        if (jwt == null) return null;
        String[] parts = jwt.split("\\.");
        if (parts.length < 2) return null;
        // JWT segments are unpadded base64url; Android's decoder
        // needs the padding restored or it throws for payload
        // lengths that are not a multiple of 4, which used to make
        // identity recovery fail and expiry read as "fresh forever".
        String segment = parts[1];
        int pad = (4 - segment.length() % 4) % 4;
        StringBuilder padded = new StringBuilder(segment);
        for (int i = 0; i < pad; i++) padded.append('=');
        return Base64.decode(padded.toString(),
                Base64.URL_SAFE | Base64.NO_WRAP);
    }

    public static String jwtSubject(String jwt) {
        try {
            byte[] payload = jwtPayload(jwt);
            if (payload == null) return null;
            String sub = new org.json.JSONObject(
                    new String(payload, StandardCharsets.UTF_8)).optString("sub", null);
            return sub == null || sub.isEmpty() || "null".equals(sub) ? null : sub;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return null;
        }
    }

    public static long jwtSecondsLeft(String jwt) {
        // Unparseable/absent access token reads as EXPIRED (0), never
        // "fresh forever": the old Long.MAX_VALUE made
        // ensureFreshSession skip the proactive refresh for the whole
        // process, so an expired session was never renewed silently
        // and sends/dialogs failed until a manual re-login
        // (2026-12-24). Refreshing is always safe; the server still
        // verifies every token it is presented.
        try {
            byte[] payload = jwtPayload(jwt);
            if (payload == null) return 0;
            long exp = new org.json.JSONObject(
                    new String(payload, StandardCharsets.UTF_8)).optLong("exp", 0);
            if (exp <= 0) return 0;
            return exp - System.currentTimeMillis() / 1000L;
        } catch (Exception e) {
            return 0;
        }
    }
}




