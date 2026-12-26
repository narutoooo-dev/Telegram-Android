package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SecretChatHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Secret Chats on Naruto's own server (v56), original screens only.
 *
 * The original client does everything cryptographic on-device:
 * SecretChatHelper runs the Diffie-Hellman exchange, MTProto 2.0
 * AES-IGE encryption, key rotation, TTL/self-destruct, screenshot
 * alerts, read/delete/flush service actions and seq-hole resend.
 * This class is only the transport the original MTProto server used
 * to provide: DH config, invite/accept/discard relay, ciphertext
 * message/file relay, typing/read events, and ordered sync.
 *
 * Server (Supabase Telegram only) stores g_a/g_b public values, the
 * key fingerprint and opaque ciphertext; auth_key and plaintext
 * never leave the device, so a secret chat stays bound to the
 * device that created/accepted it (enc_chats in the local DB).
 * Another signed-in device sees the chat row but has no key and
 * deliberately gets no dialog and no messages.
 *
 * Before this, every secret-chat TL request fell through
 * FlashBridge.handle to silent FLASH_UNSUPPORTED: "New Secret Chat"
 * did nothing at all.
 */
public final class FlashSecret {
    private FlashSecret() {}

    // Standard MTProto 2048-bit safe prime (core.telegram.org
    // mtproto/security_guidelines), g = 3 (p mod 3 == 2). Verified:
    // p and (p-1)/2 prime, 256 bytes. The client re-validates with
    // Utilities.isGoodPrime before every exchange.
    private static final String DH_PRIME_HEX =
            "C71CAEB9C6B1C9048E6C522F70F13F73980D40238E3E21C14934D037563D930F"
            + "48198A0AA7C14058229493D22530F4DBFA336F6E0AC925139543AED44CCE7C37"
            + "20FD51F69458705AC68CD4FE6B6B13ABDC9746512969328454F18FAF8C595F64"
            + "2477FE96BB2A941D5BCD1D4AC8CC49880708FA9B378E3C4F3A9060BEE67CF9A4"
            + "A4A695811051907E162753B56B0F6B410DBA74D8A84B2A14B3144E0EF1284754"
            + "FD17ED950D5965B4B9DD46582DB1178D169C6BC465B0D6FF9CA3928FEF5B9AE4"
            + "E418FC15E83EBEA0F87FA9FF5EED70050DED2849F47BF959D956850CE929851F"
            + "0D8115F635B105EE2E4E15D04B2454BF6F4FADF034B10403119CD8E3B92FCC5B";
    private static final int DH_G = 3;
    private static final int DH_VERSION = 1;

    private static final ExecutorService SYNC_POOL =
            Executors.newSingleThreadExecutor();
    private static final boolean[] syncInFlight = new boolean[4];
    private static final boolean[] syncPending = new boolean[4];
    private static final long[] lastSyncAt = new long[4];
    // Per account slot: concurrent syncs for two accounts must not
    // clear each other's qts dedup or read markers.
    private static final String[] syncUid = new String[4];
    @SuppressWarnings("unchecked")
    private static final Set<Long>[] pushedQts = new Set[]{
            ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet(),
            ConcurrentHashMap.newKeySet(), ConcurrentHashMap.newKeySet()};
    @SuppressWarnings("unchecked")
    private static final Map<String, TLRPC.TL_user>[] peerUserCache =
            new Map[]{new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>()};
    @SuppressWarnings("unchecked")
    private static final Map<Integer, Integer>[] readPushedMax =
            new Map[]{new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>()};

    // ---------- TL request handling ----------

    public static boolean handle(TLObject object, RequestDelegate cb) {
        try {
            if (object instanceof TLRPC.TL_messages_getDhConfig) {
                dhConfig(cb);
            } else if (object instanceof TLRPC.TL_messages_requestEncryption) {
                requestEncryption(
                        (TLRPC.TL_messages_requestEncryption) object, cb);
            } else if (object instanceof TLRPC.TL_messages_acceptEncryption) {
                acceptEncryption(
                        (TLRPC.TL_messages_acceptEncryption) object, cb);
            } else if (object instanceof TLRPC.TL_messages_discardEncryption) {
                discardEncryption(
                        (TLRPC.TL_messages_discardEncryption) object, cb);
            } else if (object instanceof TLRPC.TL_messages_sendEncrypted) {
                TLRPC.TL_messages_sendEncrypted req =
                        (TLRPC.TL_messages_sendEncrypted) object;
                sendEncrypted(req.peer, req.random_id, "message",
                        req.data, req.silent, null, cb);
            } else if (object
                    instanceof TLRPC.TL_messages_sendEncryptedService) {
                TLRPC.TL_messages_sendEncryptedService req =
                        (TLRPC.TL_messages_sendEncryptedService) object;
                sendEncrypted(req.peer, req.random_id, "service",
                        req.data, false, null, cb);
            } else if (object instanceof TLRPC.TL_messages_sendEncryptedFile) {
                sendEncryptedFile(
                        (TLRPC.TL_messages_sendEncryptedFile) object, cb);
            } else if (object instanceof TLRPC.TL_messages_setEncryptedTyping) {
                TLRPC.TL_messages_setEncryptedTyping req =
                        (TLRPC.TL_messages_setEncryptedTyping) object;
                if (req.typing && req.peer != null) {
                    rpc("flash_secret_typing", args(
                            "p_chat", req.peer.chat_id,
                            "p_access_hash", req.peer.access_hash), null);
                }
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else if (object
                    instanceof TLRPC.TL_messages_readEncryptedHistory) {
                TLRPC.TL_messages_readEncryptedHistory req =
                        (TLRPC.TL_messages_readEncryptedHistory) object;
                if (req.peer != null) {
                    rpc("flash_secret_read", args(
                            "p_chat", req.peer.chat_id,
                            "p_access_hash", req.peer.access_hash,
                            "p_max_date", req.max_date), null);
                }
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else if (object instanceof TLRPC.TL_messages_receivedQueue) {
                // Original qts acknowledgement; our cursor is local
                // and sync is idempotent, so nothing to confirm.
                FlashBridge.ok(cb, new org.telegram.tgnet.Vector<>(TLRPC.User::TLdeserialize));
            } else if (object
                    instanceof TLRPC.TL_messages_reportEncryptedSpam) {
                TLRPC.TL_messages_reportEncryptedSpam req =
                        (TLRPC.TL_messages_reportEncryptedSpam) object;
                if (req.peer != null) {
                    rpc("flash_secret_report_spam", args(
                            "p_chat", req.peer.chat_id,
                            "p_access_hash", req.peer.access_hash), null);
                }
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            } else {
                return false;
            }
            return true;
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable e) {
            // One bad secret request fails only itself with the
            // original error surface; never the process/session.
            FileLog.e("FlashSecret handle "
                    + object.getClass().getSimpleName());
            FileLog.e(e);
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return true;
        }
    }

    private static void dhConfig(RequestDelegate cb) {
        TLRPC.TL_messages_dhConfig res = new TLRPC.TL_messages_dhConfig();
        res.g = DH_G;
        res.p = hexDecode(DH_PRIME_HEX);
        res.version = DH_VERSION;
        res.random = new byte[256];
        new SecureRandom().nextBytes(res.random);
        FlashBridge.ok(cb, res);
    }

    private static void requestEncryption(
            TLRPC.TL_messages_requestEncryption req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        String peerUuid = req.user_id == null ? null
                : FlashBridge.uuidForLong(req.user_id.user_id);
        if (me == null) {
            FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED");
            return;
        }
        if (peerUuid == null || peerUuid.equals(me) || req.g_a == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        rpc("flash_secret_request", args(
                "p_participant", peerUuid,
                "p_random_id", req.random_id,
                "p_g_a", hexEncode(req.g_a)), new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                TLRPC.EncryptedChat chat = chatFromRow(row, me);
                if (chat == null) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                    return;
                }
                FlashBridge.ok(cb, chat);
                FlashPush.requestSecretPush(chat.id);
                syncSoon(true);
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.err(cb, errorCode(msg), errorText(msg));
            }
        });
    }

    private static void acceptEncryption(
            TLRPC.TL_messages_acceptEncryption req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null || req.peer == null || req.g_b == null) {
            FlashBridge.err(cb, 400, "ENCRYPTION_ID_INVALID");
            return;
        }
        rpc("flash_secret_accept", args(
                "p_chat", req.peer.chat_id,
                "p_access_hash", req.peer.access_hash,
                "p_g_b", hexEncode(req.g_b),
                "p_key_fingerprint", req.key_fingerprint),
                new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                TLRPC.EncryptedChat chat = chatFromRow(row, me);
                if (chat == null) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                    return;
                }
                FlashBridge.ok(cb, chat);
                syncSoon(true);
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.err(cb, errorCode(msg), errorText(msg));
            }
        });
    }

    private static void discardEncryption(
            TLRPC.TL_messages_discardEncryption req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        // Remember a local delete so sync never resurrects a dialog
        // this device deleted (peer-side discard keeps the dialog,
        // original behavior).
        FlashBridge.queueIdWrite("secret_deleted_" + req.chat_id, "1");
        rpc("flash_secret_discard", args(
                "p_chat", req.chat_id,
                "p_delete_history", req.delete_history),
                new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                if (row != null && me != null) {
                    pushChatUpdate(row, me, null);
                }
            }
            @Override public void onError(int code, String msg) {
                // Local delete already happened in the original UI;
                // a failed server discard is retried by the pending
                // task the original helper created. Answer ok so the
                // dialog does not bounce back.
                FileLog.e("FlashSecret discard failed " + code + " " + msg);
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            }
        });
    }

    private static void sendEncryptedFile(
            TLRPC.TL_messages_sendEncryptedFile req, RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null || req.peer == null) {
            FlashBridge.err(cb, 400, "ENCRYPTION_ID_INVALID");
            return;
        }
        if (req.file == null
                || req.file instanceof TLRPC.TL_inputEncryptedFileEmpty) {
            sendEncrypted(req.peer, req.random_id, "message", req.data,
                    req.silent, null, cb);
            return;
        }
        if (req.file instanceof TLRPC.TL_inputEncryptedFile) {
            // Resend of an already-uploaded encrypted file.
            TLRPC.TL_inputEncryptedFile existing =
                    (TLRPC.TL_inputEncryptedFile) req.file;
            JSONObject file = new JSONObject();
            try {
                file.put("client_file_id", existing.id)
                    .put("storage_path", "")
                    .put("existing_id", existing.id)
                    .put("existing_access_hash", existing.access_hash);
            } catch (Exception ignored) {}
            sendEncrypted(req.peer, req.random_id, "message", req.data,
                    req.silent, file, cb);
            return;
        }
        final long clientFileId;
        final int keyFingerprint;
        final String md5;
        if (req.file instanceof TLRPC.TL_inputEncryptedFileUploaded) {
            TLRPC.TL_inputEncryptedFileUploaded up =
                    (TLRPC.TL_inputEncryptedFileUploaded) req.file;
            clientFileId = up.id;
            keyFingerprint = up.key_fingerprint;
            md5 = up.md5_checksum;
        } else if (req.file
                instanceof TLRPC.TL_inputEncryptedFileBigUploaded) {
            TLRPC.TL_inputEncryptedFileBigUploaded up =
                    (TLRPC.TL_inputEncryptedFileBigUploaded) req.file;
            clientFileId = up.id;
            keyFingerprint = up.key_fingerprint;
            md5 = null;
        } else {
            FlashBridge.err(cb, 400, "FILE_REFERENCE_EXPIRED");
            return;
        }
        // Parts are the original client's already-encrypted bytes
        // (random file key/iv live inside the E2E message).
        TLRPC.InputFile probe = new TLRPC.TL_inputFile();
        probe.id = clientFileId;
        byte[] bytes = FlashFiles.assemble(probe);
        if (bytes == null || bytes.length == 0) {
            FlashBridge.err(cb, 400, "FILE_PART_0_MISSING");
            return;
        }
        String path = me + "/secret/" + UUID.randomUUID() + ".bin";
        FlashFiles.upload("secret-media", path, bytes,
                "application/octet-stream", () -> {
            FlashFiles.forget(probe);
            JSONObject file = new JSONObject();
            try {
                file.put("client_file_id", clientFileId)
                    .put("storage_path", path)
                    .put("size_bytes", bytes.length)
                    .put("key_fingerprint", keyFingerprint);
                if (md5 != null) file.put("md5_checksum", md5);
            } catch (Exception ignored) {}
            sendEncrypted(req.peer, req.random_id, "message", req.data,
                    req.silent, file, cb);
        }, () -> FlashBridge.err(cb, 500, "FLASH_ERROR"));
    }

    private static void sendEncrypted(TLRPC.TL_inputEncryptedChat peer,
            long randomId, String kind, NativeByteBuffer data,
            boolean silent, JSONObject file, RequestDelegate cb) {
        if (peer == null || data == null) {
            FlashBridge.err(cb, 400, "ENCRYPTION_ID_INVALID");
            return;
        }
        byte[] bytes;
        try {
            bytes = new byte[data.limit()];
            java.nio.ByteBuffer duplicate = data.buffer.duplicate();
            duplicate.position(0);
            duplicate.limit(data.limit());
            duplicate.get(bytes);
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.err(cb, 500, "FLASH_ERROR");
            return;
        }
        JSONObject args = args(
                "p_chat", peer.chat_id,
                "p_access_hash", peer.access_hash,
                "p_random_id", randomId,
                "p_kind", kind,
                "p_data", hexEncode(bytes),
                "p_silent", silent);
        try {
            args.put("p_file", file == null ? JSONObject.NULL : file);
        } catch (Exception ignored) {}
        rpc("flash_secret_send", args, new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                int date = row == null ? 0
                        : (int) row.optLong("date", 0);
                if (date <= 0) {
                    date = (int) (System.currentTimeMillis() / 1000);
                }
                JSONObject fileRow = row == null ? null
                        : row.optJSONObject("file");
                if (fileRow != null) {
                    TLRPC.TL_messages_sentEncryptedFile res =
                            new TLRPC.TL_messages_sentEncryptedFile();
                    res.date = date;
                    res.file = encryptedFile(fileRow);
                    FlashBridge.ok(cb, res);
                } else {
                    TLRPC.TL_messages_sentEncryptedMessage res =
                            new TLRPC.TL_messages_sentEncryptedMessage();
                    res.date = date;
                    FlashBridge.ok(cb, res);
                }
                if ("message".equals(kind) && !silent) {
                    FlashPush.requestSecretPush(peer.chat_id);
                }
            }
            @Override public void onError(int code, String msg) {
                FlashBridge.err(cb, errorCode(msg), errorText(msg));
            }
        });
    }

    private static TLRPC.TL_encryptedFile encryptedFile(JSONObject row) {
        TLRPC.TL_encryptedFile file = new TLRPC.TL_encryptedFile();
        file.id = row.optLong("id", 0);
        file.access_hash = row.optLong("access_hash", 0);
        file.size = row.optLong("size_bytes", 0);
        file.dc_id = 1;
        file.key_fingerprint = row.optInt("key_fingerprint", 0);
        return file;
    }

    /** Download path resolution for TL_inputEncryptedFileLocation. */
    public interface FilePathCallback {
        void onPath(String path);
    }

    public static void resolveFilePath(long fileId, long accessHash,
                                       FilePathCallback callback) {
        rpc("flash_secret_file_path", args(
                "p_file_id", fileId,
                "p_access_hash", accessHash), new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                String path = row == null ? null
                        : FlashBridge.cleanText(
                                row.optString("storage_path", null));
                callback.onPath(path);
            }
            @Override public void onError(int code, String msg) {
                callback.onPath(null);
            }
        });
    }

    public interface DocumentPathCallback {
        void onPath(String bucket, String path);
    }

    /** Secret-chat stickers arrive as external documents (id only,
     *  empty file_reference); resolve the catalog object server-side. */
    public static void resolveDocumentPath(long documentId,
                                           DocumentPathCallback callback) {
        rpc("flash_secret_document_path", args(
                "p_document_id", documentId), new RpcCallback() {
            @Override public void onOk(JSONObject row) {
                callback.onPath(
                        row == null ? null : row.optString("bucket", null),
                        row == null ? null : row.optString("path", null));
            }
            @Override public void onError(int code, String msg) {
                callback.onPath(null, null);
            }
        });
    }

    // ---------- sync / realtime ----------

    public static void start() {
        syncSoon(true);
    }

    public static void onRealtime(String table, String event,
                                  JSONObject record) {
        try {
            if ("secret_events".equals(table)
                    && "INSERT".equals(event) && record != null) {
                String actor = FlashBridge.cleanText(
                        record.optString("actor_id", null));
                String me = FlashBridge.client().getUserId();
                if (actor != null && !actor.equals(me)) {
                    int chatId = (int) record.optLong("chat_id", 0);
                    if ("typing".equals(record.optString("kind"))) {
                        pushTyping(chatId);
                        return;
                    }
                    if ("read".equals(record.optString("kind"))) {
                        pushRead(chatId,
                                record.optInt("max_date", 0));
                        return;
                    }
                }
                return;
            }
            // Chats/messages: ordered sync is the delivery path, so
            // realtime can never deliver out of qts order or before
            // the chat state that makes it decryptable.
            syncSoon(true);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    public static void syncSoon(boolean force) {
        try {
            String me = FlashBridge.client().getUserId();
            if (me == null) return;
            long now = System.currentTimeMillis();
            final int account = FlashBridge.currentAccount();
            if (!force && now - lastSyncAt[account] < 5_000) return;
            synchronized (FlashSecret.class) {
                if (syncInFlight[account]) {
                    syncPending[account] = true;
                    return;
                }
                syncInFlight[account] = true;
            }
            lastSyncAt[account] = now;
            SYNC_POOL.execute(() -> FlashSupabaseClient.withAccount(
                    account, () -> sync(me)));
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private static long cursor(String me) {
        try {
            String value = FlashBridge.idMapString("secret_qts_" + me);
            return value == null ? 0 : Long.parseLong(value);
        } catch (Exception e) {
            return 0;
        }
    }

    private static void saveCursor(String me, long qts) {
        FlashBridge.queueIdWrite("secret_qts_" + me,
                String.valueOf(qts));
    }

    private static void sync(String me) {
        boolean again = false;
        try {
            if (!me.equals(syncUid[FlashBridge.currentAccount()])) {
                // Account switch: per-account cursor, no cross-talk.
                syncUid[FlashBridge.currentAccount()] = me;
                pushedQts[FlashBridge.currentAccount()].clear();
                readPushedMax[FlashBridge.currentAccount()].clear();
            }
            FlashBridge.client().ensureFreshSession();
            long after = cursor(me);
            JSONObject args = args("p_after_qts", after, "p_limit", 100);
            JSONArray rows = rpcBlocking("flash_secret_sync", args);
            JSONObject payload = rows != null && rows.length() > 0
                    ? rows.optJSONObject(0) : null;
            if (payload == null) return;
            JSONArray chats = payload.optJSONArray("chats");
            JSONArray messages = payload.optJSONArray("messages");
            Map<String, TLRPC.TL_user> users = prefetchPeers(chats, me);
            if (chats != null) {
                for (int i = 0; i < chats.length(); i++) {
                    JSONObject row = chats.optJSONObject(i);
                    if (row != null) processChatRow(row, me, users);
                }
            }
            long newCursor = after;
            boolean deferred = false;
            if (messages != null) {
                ArrayList<TL_update.TL_updateNewEncryptedMessage> batch =
                        new ArrayList<>();
                for (int i = 0; i < messages.length(); i++) {
                    JSONObject row = messages.optJSONObject(i);
                    if (row == null) continue;
                    long qts = row.optLong("qts", 0);
                    int chatId = (int) row.optLong("chat_id", 0);
                    if (qts <= 0 || chatId <= 0) continue;
                    if (qts <= after || pushedQts[FlashBridge.currentAccount()].contains(qts)) {
                        newCursor = Math.max(newCursor, qts);
                        continue;
                    }
                    TLRPC.EncryptedChat local = localChat(chatId);
                    if (local instanceof TLRPC.TL_encryptedChatRequested) {
                        // Accept still in flight: decrypting now
                        // would drop the message and open a seq hole
                        // (repeated holes discard the chat in the
                        // original helper). Hold the cursor here and
                        // retry shortly; head-of-line delay is
                        // seconds, a hole is permanent.
                        deferred = true;
                        break;
                    }
                    if (local == null
                            || local instanceof TLRPC.TL_encryptedChatDiscarded
                                    && local.history_deleted) {
                        // Device-bound: no key on this device (or
                        // history deleted). Skip permanently for
                        // THIS device's cursor only.
                        newCursor = Math.max(newCursor, qts);
                        continue;
                    }
                    TL_update.TL_updateNewEncryptedMessage update =
                            messageUpdate(row);
                    if (update == null) {
                        // Poisoned ciphertext row: skip it alone,
                        // never wedge sync or crash-loop on it.
                        FileLog.e("FlashSecret skipping poisoned qts "
                                + qts);
                        newCursor = Math.max(newCursor, qts);
                        continue;
                    }
                    batch.add(update);
                    pushedQts[FlashBridge.currentAccount()].add(qts);
                    newCursor = Math.max(newCursor, qts);
                }
                if (!batch.isEmpty()) {
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    updates.updates.addAll(batch);
                    updates.date = (int) (System.currentTimeMillis() / 1000);
                    FlashBridge.pushUpdates(updates);
                }
            }
            if (newCursor > after) saveCursor(me, newCursor);
            again = deferred
                    || (messages != null && messages.length() >= 100);
            if (deferred) {
                FlashGuard.delayed("secret-sync-retry", 3_000,
                        () -> syncSoon(true));
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Sync failure never crashes startup/realtime; next
            // realtime event, reconnect or reopen retries.
            FileLog.e("FlashSecret sync");
            FileLog.e(e);
        } finally {
            boolean pending;
            int account = FlashBridge.currentAccount();
            synchronized (FlashSecret.class) {
                syncInFlight[account] = false;
                pending = syncPending[account];
                syncPending[account] = false;
            }
            if (again || pending) syncSoon(true);
        }
    }

    private static TLRPC.EncryptedChat localChat(int chatId) {
        try {
            return MessagesController.getInstance(
                    FlashBridge.currentAccount())
                    .getEncryptedChatDB(chatId, false);
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
            return null;
        }
    }

    private static Map<String, TLRPC.TL_user> prefetchPeers(
            JSONArray chats, String me) {
        Map<String, TLRPC.TL_user> users = new HashMap<>();
        if (chats == null) return users;
        Set<String> missing = new HashSet<>();
        for (int i = 0; i < chats.length(); i++) {
            JSONObject row = chats.optJSONObject(i);
            if (row == null) continue;
            String peer = peerOf(row, me);
            if (peer == null) continue;
            TLRPC.TL_user cached = peerUserCache[FlashBridge.currentAccount()].get(peer);
            if (cached != null) users.put(peer, cached);
            else missing.add(peer);
        }
        if (!missing.isEmpty()) {
            try {
                StringBuilder ids = new StringBuilder();
                for (String id : missing) {
                    if (ids.length() > 0) ids.append(',');
                    ids.append(id);
                }
                JSONArray rows = selectBlocking("profiles",
                        "id=in.(" + ids + ")");
                if (rows != null) {
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject profile = rows.optJSONObject(i);
                        if (profile == null) continue;
                        TLRPC.TL_user user =
                                FlashBridge.toUser(profile, false);
                        String id = profile.optString("id");
                        peerUserCache[FlashBridge.currentAccount()].put(id, user);
                        users.put(id, user);
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
            for (String id : missing) {
                if (!users.containsKey(id)) {
                    users.put(id, FlashBridge.placeholderUser(id));
                }
            }
        }
        return users;
    }

    private static String peerOf(JSONObject row, String me) {
        String admin = row.optString("admin_id");
        String participant = row.optString("participant_id");
        return me.equals(admin) ? participant : admin;
    }

    private static void processChatRow(JSONObject row, String me,
            Map<String, TLRPC.TL_user> users) {
        try {
            int chatId = (int) row.optLong("id", 0);
            if (chatId <= 0) return;
            String state = row.optString("state");
            boolean iAmAdmin = me.equals(row.optString("admin_id"));
            TLRPC.EncryptedChat local = localChat(chatId);
            String peer = peerOf(row, me);
            TLRPC.TL_user peerUser = users == null ? null : users.get(peer);

            if ("requested".equals(state)) {
                if (!iAmAdmin && local == null) {
                    // New invite: original flow auto-accepts inside
                    // processUpdateEncryption (no invented prompt).
                    pushChatUpdate(row, me, peerUser);
                } else if (!iAmAdmin
                        && local instanceof TLRPC.TL_encryptedChatRequested) {
                    // Accept failed/was interrupted earlier: retry
                    // with the stored g_a, original helper path.
                    SecretChatHelper.getInstance(
                            FlashBridge.currentAccount())
                            .acceptSecretChat(local);
                }
                // iAmAdmin + local waiting: nothing to do. iAmAdmin
                // + no local: created on another device, no a_or_b
                // here, deliberately no dialog.
            } else if ("accepted".equals(state)) {
                if (iAmAdmin
                        && local instanceof TLRPC.TL_encryptedChatWaiting) {
                    pushChatUpdate(row, me, peerUser);
                } else if (!iAmAdmin
                        && local instanceof TLRPC.TL_encryptedChatRequested) {
                    SecretChatHelper.getInstance(
                            FlashBridge.currentAccount())
                            .acceptSecretChat(local);
                }
            } else if ("discarded".equals(state)) {
                if (local != null
                        && !(local instanceof TLRPC.TL_encryptedChatDiscarded)) {
                    pushChatUpdate(row, me, peerUser);
                }
            }
            if (local != null) {
                ensureDialog(row, local, peerUser);
                // Offline read receipts: peer read max from server.
                int peerRead = iAmAdmin
                        ? row.optInt("participant_read_max_date", 0)
                        : row.optInt("admin_read_max_date", 0);
                if (peerRead > 0) pushRead(chatId, peerRead);
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    /** Push TL_updateEncryption; original helper owns the state
     *  machine, dialog creation, accept and discard handling. */
    private static void pushChatUpdate(JSONObject row, String me,
                                       TLRPC.TL_user peerUser) {
        TLRPC.EncryptedChat chat = chatFromRow(row, me);
        if (chat == null) return;
        TL_update.TL_updateEncryption update =
                new TL_update.TL_updateEncryption();
        update.chat = chat;
        update.date = (int) row.optLong("date",
                System.currentTimeMillis() / 1000);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = update.date;
        if (peerUser != null) updates.users.add(peerUser);
        FlashBridge.pushUpdates(updates);
    }

    private static TLRPC.EncryptedChat chatFromRow(JSONObject row,
                                                   String me) {
        if (row == null) return null;
        String state = row.optString("state");
        boolean iAmAdmin = me != null
                && me.equals(row.optString("admin_id"));
        TLRPC.EncryptedChat chat;
        if ("requested".equals(state)) {
            chat = iAmAdmin ? new TLRPC.TL_encryptedChatWaiting()
                    : new TLRPC.TL_encryptedChatRequested();
        } else if ("accepted".equals(state)) {
            chat = new TLRPC.TL_encryptedChat();
        } else if ("discarded".equals(state)) {
            TLRPC.TL_encryptedChatDiscarded discarded =
                    new TLRPC.TL_encryptedChatDiscarded();
            discarded.history_deleted =
                    row.optBoolean("history_deleted", false);
            chat = discarded;
        } else {
            return null;
        }
        chat.id = (int) row.optLong("id", 0);
        chat.access_hash = row.optLong("access_hash", 0);
        chat.date = (int) row.optLong("date", 0);
        chat.admin_id = FlashBridge.longId(row.optString("admin_id"));
        chat.participant_id =
                FlashBridge.longId(row.optString("participant_id"));
        chat.g_a = hexDecode(row.optString("g_a", null));
        chat.g_a_or_b = hexDecode(iAmAdmin
                ? row.optString("g_b", null)
                : row.optString("g_a", null));
        chat.key_fingerprint = row.optLong("key_fingerprint", 0);
        chat.folder_id = 0;
        return chat;
    }

    /** Restore the dialog row if a cache quarantine wiped dialogs
     *  (enc_chats keys survive quarantine; without this the secret
     *  chat would be orphaned with a live key and no entry). */
    private static void ensureDialog(JSONObject row,
            TLRPC.EncryptedChat local, TLRPC.TL_user peerUser) {
        try {
            if (local instanceof TLRPC.TL_encryptedChatDiscarded
                    && local.history_deleted) return;
            if ("1".equals(FlashBridge.idMapString(
                    "secret_deleted_" + local.id))) return;
            long dialogId = DialogObject.makeEncryptedDialogId(local.id);
            MessagesController controller = MessagesController.getInstance(
                    FlashBridge.currentAccount());
            if (controller.dialogs_dict.get(dialogId) != null) return;
            TLRPC.TL_dialog dialog = new TLRPC.TL_dialog();
            dialog.id = dialogId;
            dialog.unread_count = 0;
            dialog.top_message = 0;
            long last = row.optLong("last_message_at", 0);
            dialog.last_message_date = (int) (last > 0 ? last
                    : row.optLong("date", 0));
            TLRPC.TL_messages_dialogs dialogs =
                    new TLRPC.TL_messages_dialogs();
            dialogs.dialogs.add(dialog);
            if (peerUser != null) dialogs.users.add(peerUser);
            MessagesStorage.getInstance(FlashBridge.currentAccount())
                    .putDialogs(dialogs, 0);
            final int secretAccount = FlashBridge.currentAccount();
            AndroidUtilities.runOnUIThread(() ->
                    FlashSupabaseClient.withAccount(secretAccount, () -> {
                try {
                    if (controller.dialogs_dict.get(dialogId) == null) {
                        controller.dialogs_dict.put(dialogId, dialog);
                        ArrayList<TLRPC.Dialog> all =
                                controller.getAllDialogs();
                        boolean present = false;
                        for (TLRPC.Dialog d : all) {
                            if (d.id == dialogId) { present = true; break; }
                        }
                        if (!present) all.add(dialog);
                        controller.sortDialogs(null);
                        NotificationCenter.getInstance(
                                FlashBridge.currentAccount())
                                .postNotificationName(
                                        NotificationCenter.dialogsNeedReload);
                    }
                } catch (Throwable e) {
                    if (e instanceof VirtualMachineError) {
                        throw (VirtualMachineError) e;
                    }
                    FileLog.e(e);
                }
            }));
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private static TL_update.TL_updateNewEncryptedMessage messageUpdate(
            JSONObject row) {
        byte[] bytes = hexDecode(row.optString("data", null));
        if (bytes == null || bytes.length < 24) return null;
        TLRPC.EncryptedMessage message;
        if ("service".equals(row.optString("kind"))) {
            message = new TLRPC.TL_encryptedMessageService();
        } else {
            TLRPC.TL_encryptedMessage full =
                    new TLRPC.TL_encryptedMessage();
            JSONObject file = row.optJSONObject("file");
            full.file = file == null
                    ? new TLRPC.TL_encryptedFileEmpty()
                    : encryptedFile(file);
            message = full;
        }
        message.random_id = row.optLong("random_id", 0);
        message.chat_id = (int) row.optLong("chat_id", 0);
        message.date = (int) row.optLong("date", 0);
        message.bytes = bytes;
        TL_update.TL_updateNewEncryptedMessage update =
                new TL_update.TL_updateNewEncryptedMessage();
        update.message = message;
        long qts = row.optLong("qts", 0);
        update.qts = qts > Integer.MAX_VALUE
                ? Integer.MAX_VALUE : (int) qts;
        return update;
    }

    private static void pushTyping(int chatId) {
        // In-memory only: this runs on the realtime socket thread and
        // must never block it on a storage latch.
        if (chatId <= 0) return;
        try {
            if (MessagesController.getInstance(FlashBridge.currentAccount())
                    .getEncryptedChat(chatId) == null) return;
        } catch (Exception e) {
            return;
        }
        TL_update.TL_updateEncryptedChatTyping update =
                new TL_update.TL_updateEncryptedChatTyping();
        update.chat_id = chatId;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = (int) (System.currentTimeMillis() / 1000);
        FlashBridge.pushUpdates(updates);
    }

    private static void pushRead(int chatId, int maxDate) {
        if (chatId <= 0 || maxDate <= 0) return;
        Integer pushed = readPushedMax[FlashBridge.currentAccount()].get(chatId);
        if (pushed != null && pushed >= maxDate) return;
        readPushedMax[FlashBridge.currentAccount()].put(chatId, maxDate);
        TL_update.TL_updateEncryptedMessagesRead update =
                new TL_update.TL_updateEncryptedMessagesRead();
        update.chat_id = chatId;
        update.max_date = maxDate;
        update.date = (int) (System.currentTimeMillis() / 1000);
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        updates.date = update.date;
        FlashBridge.pushUpdates(updates);
    }

    // ---------- RPC plumbing ----------

    private interface RpcCallback {
        void onOk(JSONObject row);
        void onError(int code, String msg);
    }

    private static JSONObject args(Object... pairs) {
        JSONObject args = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) {
                args.put(String.valueOf(pairs[i]), pairs[i + 1]);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return args;
    }

    private static void rpc(String fn, JSONObject args,
                            RpcCallback callback) {
        try {
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    if (callback == null) return;
                    JSONObject row = rows != null && rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    callback.onOk(row);
                }
                @Override public void onError(int code, String msg) {
                    if (callback != null) callback.onError(code, msg);
                    else FileLog.d("FlashSecret " + fn + " " + code);
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
            if (callback != null) callback.onError(500, "FLASH_ERROR");
        }
    }

    /** Blocking RPC for the sync pool thread only. */
    private static JSONArray rpcBlocking(String fn, JSONObject args)
            throws Exception {
        String text = FlashBridge.client().rawRequest("POST",
                FlashServerConfig.REST_URL + "/rpc/" + fn,
                args.toString().getBytes(StandardCharsets.UTF_8),
                "application/json", true);
        if (text == null || text.trim().isEmpty()) return new JSONArray();
        String t = text.trim();
        JSONArray rows = t.startsWith("[") ? new JSONArray(t)
                : new JSONArray().put(t.startsWith("{")
                        ? new JSONObject(t) : t);
        return FlashSupabaseClient.stripNulls(rows);
    }

    private static JSONArray selectBlocking(String table, String query)
            throws Exception {
        String text = FlashBridge.client().rawRequest("GET",
                FlashServerConfig.REST_URL + "/" + table + "?" + query
                        + "&select=" + FlashSupabaseClient.PROFILE_SAFE_SELECT,
                null, null, true);
        if (text == null || text.trim().isEmpty()) return new JSONArray();
        return FlashSupabaseClient.stripNulls(new JSONArray(text.trim()));
    }

    private static String errorText(String msg) {
        String m = msg == null ? "" : msg;
        String[] known = {
            "USER_BLOCKED", "YOU_BLOCKED_USER", "USER_ID_INVALID",
            "ENCRYPTION_ID_INVALID", "ENCRYPTION_DECLINED",
            "ENCRYPTION_ALREADY_ACCEPTED", "FILE_REFERENCE_EXPIRED",
            "FLOOD_WAIT_3600"
        };
        for (String code : known) {
            if (m.contains(code)) return code;
        }
        if (m.contains("account_frozen")) return "USER_RESTRICTED";
        if (m.contains("user_restricted")) return "USER_RESTRICTED";
        if (m.contains("auth_required")) return "AUTH_KEY_UNREGISTERED";
        FileLog.e("FlashSecret rpc error: " + m);
        return "FLASH_ERROR";
    }

    private static int errorCode(String msg) {
        String text = errorText(msg);
        if ("AUTH_KEY_UNREGISTERED".equals(text)) return 401;
        if ("FLOOD_WAIT_3600".equals(text)) return 420;
        if ("FLASH_ERROR".equals(text)) return 500;
        return 400;
    }

    // ---------- hex ----------

    static String hexEncode(byte[] bytes) {
        if (bytes == null) return null;
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b >> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    static byte[] hexDecode(String hex) {
        if (hex == null) return null;
        String value = hex.trim();
        if (value.startsWith("\\x")) value = value.substring(2);
        if (value.isEmpty() || value.length() % 2 != 0) return null;
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(value.charAt(i * 2), 16);
            int lo = Character.digit(value.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}


