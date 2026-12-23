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

    public FlashSessionStore(Context context, String prefsName) {
        prefs = context.getApplicationContext()
                .getSharedPreferences(prefsName, Context.MODE_PRIVATE);
        alias = "flash_session_" + prefsName;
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
            // Decrypt/keystore failure: value kept, session not wiped;
            // caller treats it as unavailable, never as a logout.
            return null;
        }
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
    public static String jwtSubject(String jwt) {
        if (jwt == null) return null;
        try {
            String[] parts = jwt.split("\\.");
            if (parts.length < 2) return null;
            byte[] payload = Base64.decode(parts[1],
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            String sub = new org.json.JSONObject(
                    new String(payload, StandardCharsets.UTF_8)).optString("sub", null);
            return sub == null || sub.isEmpty() || "null".equals(sub) ? null : sub;
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            return null;
        }
    }

    public static long jwtSecondsLeft(String jwt) {
        if (jwt == null) return Long.MAX_VALUE;
        try {
            String[] parts = jwt.split("\\.");
            if (parts.length < 2) return Long.MAX_VALUE;
            byte[] payload = Base64.decode(parts[1],
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            long exp = new org.json.JSONObject(
                    new String(payload, StandardCharsets.UTF_8)).optLong("exp", 0);
            if (exp <= 0) return Long.MAX_VALUE;
            return exp - System.currentTimeMillis() / 1000L;
        } catch (Exception e) {
            return Long.MAX_VALUE;
        }
    }
}


