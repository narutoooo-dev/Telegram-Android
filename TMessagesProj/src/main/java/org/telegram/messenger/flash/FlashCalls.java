package org.telegram.messenger.flash;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_phone;
import org.telegram.tgnet.tl.TL_update;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 1:1 voice/video calls on Naruto's own server, inside the ORIGINAL
 * Telegram call screens (VoIPService). Signaling rides call_signals +
 * Supabase Realtime; media is the original tgcalls WebRTC stack with
 * STUN by default and TURN from server config (get_call_config RPC:
 * urls in app_config, username/credential only in the private
 * call_provider_config table, owner-set from Admin). Without TURN,
 * strict-NAT calls may fail to connect — honest limit, never faked.
 *
 * State machine mirrors the original phone-call protocol:
 * request -> ringing -> accept -> confirm -> signaling* -> discard,
 * with busy/missed/disconnect discard reasons and the peer's
 * phoneCallProtocol (library versions) carried in every leg, which
 * VoIPService requires to start the native instance.
 * Killed-app ringing: enqueue_call_push -> push_outbox -> call-push
 * Edge Function -> FCM data message (needs Firebase service-account
 * secret; until then ringing works while the app process lives).
 *
 * Group calls / voice chat / live / story-live: SFU abstraction exists
 * server-side (group_call_rooms + sfu-token Edge Function), but the
 * original group-call screen speaks Telegram's group signaling, not
 * LiveKit/mediasoup — entry points stay honestly gated
 * (GROUP_CALL_UNAVAILABLE) until an SFU provider is configured AND a
 * signaling bridge is built. No fake group UI.
 */
final class FlashCalls {

    private FlashCalls() {}

    private static final class State {
        String callId;
        String peerUuid;
        long peerLong;
        boolean video;
        boolean outgoing;
        boolean accepted;
        long startedAtMs;
        JSONObject peerProtocol;
    }

    private static final ConcurrentHashMap<String, State> BY_PEER =
            new ConcurrentHashMap<>();
    private static final JSONObject[] cachedConfig = new JSONObject[4];

    // ---------- config / connections ----------

    private interface ConfigCallback { void onConfig(JSONObject config); }

    private static void loadConfig(ConfigCallback cb) {
        FlashBridge.client().rpc("get_call_config", new JSONObject(),
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject cfg = rows.length() > 0
                                ? rows.optJSONObject(0) : null;
                        if (cfg != null) cachedConfig[FlashBridge.currentAccount()] = cfg;
                        cb.onConfig(cfg != null ? cfg : defaultConfig());
                    }
                    @Override public void onError(int code, String msg) {
                        JSONObject cached =
                                cachedConfig[FlashBridge.currentAccount()];
                        cb.onConfig(cached != null
                                ? cached : defaultConfig());
                    }
                });
    }

    private static JSONObject defaultConfig() {
        try {
            return new JSONObject()
                    .put("enabled", true)
                    .put("p2p_allowed", true)
                    .put("stun_urls", new JSONArray()
                            .put("stun:stun.l.google.com:19302")
                            .put("stun:stun1.l.google.com:19302"))
                    .put("turn_urls", new JSONArray())
                    .put("turn_username", "")
                    .put("turn_credential", "");
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Parse stun:/turn:/turns: urls into original WebRTC connections.
     *  Hostnames are resolved to IPs: tgcalls endpoints expect IPs. */
    private static ArrayList<TLRPC.PhoneConnection> connections(JSONObject cfg) {
        ArrayList<TLRPC.PhoneConnection> out = new ArrayList<>();
        long id = 1;
        JSONArray stun = cfg.optJSONArray("stun_urls");
        if (stun != null) {
            for (int i = 0; i < stun.length(); i++) {
                TLRPC.TL_phoneConnectionWebrtc c = parseUrl(
                        stun.optString(i, ""), "", "", id++);
                if (c != null) { c.stun = true; c.turn = false; out.add(c); }
            }
        }
        JSONArray turn = cfg.optJSONArray("turn_urls");
        String user = cfg.optString("turn_username", "");
        String pass = cfg.optString("turn_credential", "");
        if (turn != null && !user.isEmpty()) {
            for (int i = 0; i < turn.length(); i++) {
                TLRPC.TL_phoneConnectionWebrtc c = parseUrl(
                        turn.optString(i, ""), user, pass, id++);
                if (c != null) { c.turn = true; c.stun = false; out.add(c); }
            }
        }
        return out;
    }

    private static TLRPC.TL_phoneConnectionWebrtc parseUrl(
            String url, String user, String pass, long id) {
        try {
            String s = url.trim();
            boolean tls = s.startsWith("turns:");
            s = s.replaceFirst("^(stun|turn|turns):", "");
            int q = s.indexOf('?');
            if (q >= 0) s = s.substring(0, q);
            String host = s;
            int port = tls ? 5349 : 3478;
            int colon = s.lastIndexOf(':');
            if (colon > 0 && s.indexOf(':') == colon) {
                host = s.substring(0, colon);
                port = Integer.parseInt(s.substring(colon + 1));
            }
            String ip = host;
            try {
                ip = InetAddress.getByName(host).getHostAddress();
            } catch (Exception ignored) {
                // keep hostname; native stack may still resolve it
            }
            TLRPC.TL_phoneConnectionWebrtc c = new TLRPC.TL_phoneConnectionWebrtc();
            c.id = id;
            c.ip = ip;
            c.ipv6 = "";
            c.port = port;
            c.username = user == null ? "" : user;
            c.password = pass == null ? "" : pass;
            return c;
        } catch (Exception e) {
            FileLog.e(e);
            return null;
        }
    }

    // ---------- protocol (de)serialization ----------

    private static JSONObject protocolToJson(TL_phone.PhoneCallProtocol p) {
        JSONObject json = new JSONObject();
        try {
            if (p == null) return json;
            json.put("udp_p2p", p.udp_p2p)
                    .put("udp_reflector", p.udp_reflector)
                    .put("min_layer", p.min_layer)
                    .put("max_layer", p.max_layer);
            JSONArray versions = new JSONArray();
            if (p.library_versions != null) {
                for (String v : p.library_versions) versions.put(v);
            }
            json.put("library_versions", versions);
        } catch (Exception ignored) {}
        return json;
    }

    private static TL_phone.TL_phoneCallProtocol protocolFromJson(JSONObject json) {
        TL_phone.TL_phoneCallProtocol p = new TL_phone.TL_phoneCallProtocol();
        p.udp_p2p = true;
        p.udp_reflector = true;
        p.min_layer = 65;
        p.max_layer = 92;
        if (json != null) {
            p.udp_p2p = json.optBoolean("udp_p2p", true);
            p.udp_reflector = json.optBoolean("udp_reflector", true);
            p.min_layer = json.optInt("min_layer", p.min_layer);
            p.max_layer = json.optInt("max_layer", p.max_layer);
            JSONArray versions = json.optJSONArray("library_versions");
            if (versions != null) {
                for (int i = 0; i < versions.length(); i++) {
                    p.library_versions.add(versions.optString(i, ""));
                }
            }
        }
        if (p.library_versions.isEmpty()) p.library_versions.add("2.7.7");
        return p;
    }

    // ---------- signaling transport ----------

    private static void insertSignal(State state, String kind, JSONObject payload,
                                     Runnable done) {
        try {
            JSONObject row = new JSONObject()
                    .put("call_id", state.callId)
                    .put("from_user_id", FlashBridge.client().getUserId())
                    .put("to_user_id", state.peerUuid)
                    .put("kind", kind)
                    .put("payload", payload);
            FlashBridge.client().insert("call_signals", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) { done.run(); }
                        @Override public void onError(int code, String msg) {
                            FileLog.e("call signal " + kind + " failed " + code);
                            done.run();
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            done.run();
        }
    }

    /** Killed-app ring hook: push_outbox -> call-push function -> FCM. */
    private static void enqueuePush(State state, String type) {
        try {
            JSONObject payload = new JSONObject()
                    .put("type", type)
                    .put("call_id", state.callId)
                    .put("video", state.video);
            JSONObject args = new JSONObject()
                    .put("p_to", state.peerUuid)
                    .put("p_payload", payload);
            FlashBridge.client().rpc("enqueue_call_push", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {}
                        @Override public void onError(int code, String msg) {}
                    });
        } catch (Exception ignored) {}
    }

    private static State stateFor(String peerUuid, long peerLong) {
        State state = BY_PEER.get(FlashBridge.currentAccount() + ":" + peerUuid);
        if (state == null) {
            state = new State();
            state.callId = UUID.randomUUID().toString();
            state.peerUuid = peerUuid;
            state.peerLong = peerLong;
            state.startedAtMs = System.currentTimeMillis();
            BY_PEER.put(FlashBridge.currentAccount() + ":" + peerUuid, state);
        }
        return state;
    }

    private static String b64(byte[] data) {
        return Base64.encodeToString(
                data == null ? new byte[0] : data, Base64.NO_WRAP);
    }

    private static byte[] unb64(String s) {
        try {
            return Base64.decode(s == null ? "" : s, Base64.NO_WRAP);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    // ---------- TL request handling (original call screens) ----------

    static boolean handle(TLObject request, RequestDelegate cb) {
        if (request instanceof TL_phone.requestCall) {
            requestCall((TL_phone.requestCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.acceptCall) {
            acceptCall((TL_phone.acceptCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.confirmCall) {
            confirmCall((TL_phone.confirmCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.discardCall) {
            discardCall((TL_phone.discardCall) request, cb);
            return true;
        }
        if (request instanceof TL_phone.sendSignalingData) {
            sendSignaling((TL_phone.sendSignalingData) request, cb);
            return true;
        }
        if (request instanceof TL_phone.receivedCall) {
            TL_phone.receivedCall req = (TL_phone.receivedCall) request;
            String peer = req.peer == null ? null
                    : FlashBridge.uuidForLong(req.peer.id);
            if (peer != null) {
                insertSignal(stateFor(peer, req.peer.id), "ringing",
                        new JSONObject(), () -> {});
            }
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_phone.setCallRating
                || request instanceof TL_phone.saveCallDebug
                || request instanceof TL_phone.saveCallLog) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_phone.getCallConfig) {
            loadConfig(cfg -> {
                TLRPC.TL_dataJSON res = new TLRPC.TL_dataJSON();
                // tgcalls server config JSON; empty = library defaults.
                res.data = cfg.optString("tgcalls_config", "{}");
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (isGroupCallRequest(request)) {
            // Honest gate: SFU abstraction is server-side; original group
            // screen needs a Telegram-signaling bridge to the SFU first.
            FlashBridge.err(cb, 403, "GROUP_CALL_UNAVAILABLE");
            return true;
        }
        return false;
    }

    private static boolean isGroupCallRequest(TLObject request) {
        return request instanceof TL_phone.createGroupCall
                || request instanceof TL_phone.joinGroupCall
                || request instanceof TL_phone.leaveGroupCall
                || request instanceof TL_phone.inviteToGroupCall
                || request instanceof TL_phone.discardGroupCall
                || request instanceof TL_phone.toggleGroupCallSettings
                || request instanceof TL_phone.getGroupCall
                || request instanceof TL_phone.getGroupParticipants
                || request instanceof TL_phone.checkGroupCall
                || request instanceof TL_phone.toggleGroupCallRecord
                || request instanceof TL_phone.editGroupCallParticipant
                || request instanceof TL_phone.editGroupCallTitle
                || request instanceof TL_phone.getGroupCallJoinAs
                || request instanceof TL_phone.exportGroupCallInvite
                || request instanceof TL_phone.toggleGroupCallStartSubscription
                || request instanceof TL_phone.startScheduledGroupCall
                || request instanceof TL_phone.saveDefaultGroupCallJoinAs
                || request instanceof TL_phone.joinGroupCallPresentation
                || request instanceof TL_phone.leaveGroupCallPresentation
                || request instanceof TL_phone.getGroupCallStreamChannels
                || request instanceof TL_phone.getGroupCallStreamRtmpUrl
                || request instanceof TL_phone.createConferenceCall
                || request instanceof TL_phone.deleteConferenceCallParticipants
                || request instanceof TL_phone.sendConferenceCallBroadcast
                || request instanceof TL_phone.inviteConferenceCallParticipant
                || request instanceof TL_phone.declineConferenceCallInvite
                || request instanceof TL_phone.getGroupCallChainBlocks
                || request instanceof TL_phone.sendGroupCallMessage
                || request instanceof TL_phone.sendGroupCallEncryptedMessage
                || request instanceof TL_phone.deleteGroupCallMessages
                || request instanceof TL_phone.deleteGroupCallParticipantMessages
                || request instanceof TL_phone.getGroupCallStars
                || request instanceof TL_phone.saveDefaultSendAs;
    }

    private static void requestCall(TL_phone.requestCall req, RequestDelegate cb) {
        String toUser = req.user_id == null ? null
                : FlashBridge.uuidForLong(req.user_id.user_id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "USER_ID_INVALID");
            return;
        }
        State state = stateFor(toUser, FlashBridge.longId(toUser));
        state.callId = UUID.randomUUID().toString();
        state.video = req.video;
        state.outgoing = true;
        state.accepted = false;
        state.startedAtMs = System.currentTimeMillis();
        loadConfig(cfg -> {
            if (!cfg.optBoolean("enabled", true)) {
                FlashBridge.err(cb, 403, "CALLS_DISABLED");
                return;
            }
            try {
                JSONObject payload = new JSONObject()
                        .put("video", req.video)
                        .put("random_id", req.random_id)
                        .put("g_a_hash", b64(req.g_a_hash))
                        .put("protocol", protocolToJson(req.protocol));
                insertSignal(state, "request", payload, () -> {
                    enqueuePush(state, "incoming_call");
                    // Killed-app ringing: direct push-send (verifies the
                    // recent request signal server-side) in addition to
                    // the push_outbox/call-push drain path.
                    FlashPush.requestCallPush(state.peerUuid, state.video);
                    TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
                    TL_phone.TL_phoneCallWaiting waiting =
                            new TL_phone.TL_phoneCallWaiting();
                    waiting.id = state.peerLong;
                    waiting.access_hash = waiting.id;
                    waiting.date = (int) (System.currentTimeMillis() / 1000);
                    waiting.admin_id = FlashBridge.longId(
                            FlashBridge.client().getUserId());
                    waiting.participant_id = waiting.id;
                    waiting.video = req.video;
                    waiting.protocol = protocolFromJson(protocolToJson(req.protocol));
                    res.phone_call = waiting;
                    FlashBridge.ok(cb, res);
                });
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
    }

    private static void acceptCall(TL_phone.acceptCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null
                : FlashBridge.uuidForLong(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        State state = stateFor(toUser, req.peer.id);
        state.accepted = true;
        try {
            JSONObject payload = new JSONObject()
                    .put("g_b", b64(req.g_b))
                    .put("protocol", protocolToJson(req.protocol));
            insertSignal(state, "accept", payload, () -> {
                TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
                TL_phone.TL_phoneCallAccepted accepted =
                        new TL_phone.TL_phoneCallAccepted();
                accepted.id = req.peer.id;
                accepted.access_hash = req.peer.access_hash;
                accepted.date = (int) (System.currentTimeMillis() / 1000);
                accepted.admin_id = req.peer.id;
                accepted.participant_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                accepted.g_b = req.g_b;
                accepted.video = state.video;
                accepted.protocol = protocolFromJson(protocolToJson(req.protocol));
                res.phone_call = accepted;
                FlashBridge.ok(cb, res);
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static TL_phone.TL_phoneCall establishedCall(
            State state, byte[] gAorB, long fingerprint, JSONObject cfg) {
        TL_phone.TL_phoneCall call = new TL_phone.TL_phoneCall();
        call.id = state.peerLong;
        call.access_hash = state.peerLong;
        call.date = (int) (state.startedAtMs / 1000);
        call.admin_id = state.outgoing
                ? FlashBridge.longId(FlashBridge.client().getUserId())
                : state.peerLong;
        call.participant_id = state.outgoing
                ? state.peerLong
                : FlashBridge.longId(FlashBridge.client().getUserId());
        call.g_a_or_b = gAorB;
        call.key_fingerprint = fingerprint;
        call.video = state.video;
        call.p2p_allowed = cfg.optBoolean("p2p_allowed", true);
        call.protocol = protocolFromJson(state.peerProtocol);
        call.connections = connections(cfg);
        call.start_date = (int) (System.currentTimeMillis() / 1000);
        return call;
    }

    private static void confirmCall(TL_phone.confirmCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null
                : FlashBridge.uuidForLong(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        State state = stateFor(toUser, req.peer.id);
        try {
            JSONObject payload = new JSONObject()
                    .put("g_a", b64(req.g_a))
                    .put("key_fingerprint", req.key_fingerprint)
                    .put("protocol", protocolToJson(req.protocol));
            insertSignal(state, "confirm", payload, () ->
                    loadConfig(cfg -> {
                        TL_phone.TL_phone_phoneCall res =
                                new TL_phone.TL_phone_phoneCall();
                        res.phone_call = establishedCall(
                                state, req.g_a, req.key_fingerprint, cfg);
                        FlashBridge.ok(cb, res);
                    }));
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static String reasonName(TLRPC.PhoneCallDiscardReason reason) {
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonBusy) return "busy";
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonMissed) return "missed";
        if (reason instanceof TLRPC.TL_phoneCallDiscardReasonDisconnect) {
            return "disconnect";
        }
        return "hangup";
    }

    private static TLRPC.PhoneCallDiscardReason reasonObject(String name) {
        if ("busy".equals(name)) return new TLRPC.TL_phoneCallDiscardReasonBusy();
        if ("missed".equals(name)) return new TLRPC.TL_phoneCallDiscardReasonMissed();
        if ("disconnect".equals(name)) {
            return new TLRPC.TL_phoneCallDiscardReasonDisconnect();
        }
        return new TLRPC.TL_phoneCallDiscardReasonHangup();
    }

    private static void discardCall(TL_phone.discardCall req, RequestDelegate cb) {
        String toUser = req.peer == null ? null
                : FlashBridge.uuidForLong(req.peer.id);
        if (toUser != null) {
            State state = stateFor(toUser, req.peer.id);
            String reason = reasonName(req.reason);
            try {
                JSONObject payload = new JSONObject()
                        .put("reason", reason)
                        .put("duration", req.duration);
                insertSignal(state,
                        "busy".equals(reason) ? "busy" : "discard",
                        payload, () -> {});
                if (state.outgoing && !state.accepted) {
                    enqueuePush(state, "call_cancelled");
                }
            } catch (Exception ignored) {}
            BY_PEER.remove(FlashBridge.currentAccount() + ":" + toUser);
        }
        TL_phone.TL_phone_phoneCall res = new TL_phone.TL_phone_phoneCall();
        TL_phone.TL_phoneCallDiscarded discarded =
                new TL_phone.TL_phoneCallDiscarded();
        discarded.id = req.peer == null ? 0 : req.peer.id;
        discarded.need_rating = false;
        discarded.need_debug = false;
        discarded.reason = req.reason;
        discarded.duration = req.duration;
        res.phone_call = discarded;
        FlashBridge.ok(cb, res);
    }

    private static void sendSignaling(TL_phone.sendSignalingData req,
                                      RequestDelegate cb) {
        String toUser = req.peer == null ? null
                : FlashBridge.uuidForLong(req.peer.id);
        if (toUser == null) {
            FlashBridge.err(cb, 400, "CALL_PEER_INVALID");
            return;
        }
        try {
            JSONObject payload = new JSONObject().put("data", b64(req.data));
            insertSignal(stateFor(toUser, req.peer.id), "signaling", payload,
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()));
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- realtime inbound (call_signals rows) ----------

    // Dedup + staleness: realtime reconnect/catch-up replayed old
    // call signals and the joining/ringing sound started by itself
    // on app open, repeatedly. A real invitation is fresh and each
    // signal is acted on once.
    private static final java.util.Set<String> SEEN_SIGNALS =
            java.util.Collections.synchronizedSet(
                    new java.util.LinkedHashSet<>());

    static void clearAccount(int account) {
        String prefix = account + ":";
        BY_PEER.keySet().removeIf(k -> k.startsWith(prefix));
    }

    static void realtimeCall(JSONObject record) {
        if (record == null) return;
        String kind = record.optString("kind", "");
        String signalId = record.optString("id", "");
        if (!signalId.isEmpty()) {
            synchronized (SEEN_SIGNALS) {
                if (!SEEN_SIGNALS.add(signalId)) return;
                if (SEEN_SIGNALS.size() > 512) {
                    java.util.Iterator<String> it =
                            SEEN_SIGNALS.iterator();
                    while (SEEN_SIGNALS.size() > 256 && it.hasNext()) {
                        it.next();
                        it.remove();
                    }
                }
            }
        }
        if ("request".equals(kind) || "ringing".equals(kind)
                || "accept".equals(kind) || "confirm".equals(kind)) {
            long created = FlashBridge.epochSeconds(
                    record.optString("created_at", null));
            if (created > 0 && System.currentTimeMillis() / 1000
                    - created > 90) {
                return;
            }
        }
        String from = record.optString("from_user_id", null);
        if (from == null || from.equals(FlashBridge.client().getUserId())) return;
        JSONObject payload = record.optJSONObject("payload");
        if (payload == null) payload = new JSONObject();
        long peerLong = FlashBridge.longId(from);
        State state = stateFor(from, peerLong);
        String callId = record.optString("call_id", "");
        if (!callId.isEmpty()) state.callId = callId;
        if (payload.has("protocol")) {
            state.peerProtocol = payload.optJSONObject("protocol");
        }

        switch (kind) {
            case "request": {
                // Busy: already in a call with someone else.
                for (java.util.Map.Entry<String, State> entry
                        : BY_PEER.entrySet()) {
                    State other = entry.getValue();
                    if (entry.getKey().startsWith(
                                    FlashBridge.currentAccount() + ":")
                            && !other.peerUuid.equals(from)
                            && other.accepted) {
                        try {
                            insertSignal(state, "busy",
                                    new JSONObject().put("reason", "busy"),
                                    () -> {});
                        } catch (Exception ignored) {}
                        return;
                    }
                }
                state.video = payload.optBoolean("video", false);
                state.outgoing = false;
                state.accepted = false;
                state.startedAtMs = System.currentTimeMillis();
                TL_phone.phoneCallRequested requested =
                        new TL_phone.phoneCallRequested();
                requested.id = peerLong;
                requested.access_hash = peerLong;
                requested.date = (int) (System.currentTimeMillis() / 1000);
                requested.admin_id = peerLong;
                requested.participant_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                requested.video = state.video;
                requested.g_a_hash = unb64(payload.optString("g_a_hash", ""));
                requested.protocol = protocolFromJson(state.peerProtocol);
                pushPhoneCall(requested);
                insertSignal(state, "ringing", new JSONObject(), () -> {});
                break;
            }
            case "ringing": {
                TL_phone.TL_phoneCallWaiting waiting =
                        new TL_phone.TL_phoneCallWaiting();
                waiting.id = peerLong;
                waiting.access_hash = peerLong;
                waiting.date = (int) (state.startedAtMs / 1000);
                waiting.admin_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                waiting.participant_id = peerLong;
                waiting.video = state.video;
                waiting.protocol = protocolFromJson(state.peerProtocol);
                waiting.receive_date = (int) (System.currentTimeMillis() / 1000);
                pushPhoneCall(waiting);
                break;
            }
            case "accept": {
                state.accepted = true;
                TL_phone.TL_phoneCallAccepted accepted =
                        new TL_phone.TL_phoneCallAccepted();
                accepted.id = peerLong;
                accepted.access_hash = peerLong;
                accepted.date = (int) (System.currentTimeMillis() / 1000);
                accepted.admin_id = FlashBridge.longId(
                        FlashBridge.client().getUserId());
                accepted.participant_id = peerLong;
                accepted.g_b = unb64(payload.optString("g_b", ""));
                accepted.video = state.video;
                accepted.protocol = protocolFromJson(state.peerProtocol);
                pushPhoneCall(accepted);
                break;
            }
            case "confirm": {
                byte[] gA = unb64(payload.optString("g_a", ""));
                long fingerprint = payload.optLong("key_fingerprint", 0);
                loadConfig(cfg -> pushPhoneCall(
                        establishedCall(state, gA, fingerprint, cfg)));
                break;
            }
            case "signaling": {
                TL_update.TL_updatePhoneCallSignalingData update =
                        new TL_update.TL_updatePhoneCallSignalingData();
                update.phone_call_id = peerLong;
                update.data = unb64(payload.optString("data", ""));
                TLRPC.TL_updates updates = new TLRPC.TL_updates();
                updates.updates.add(update);
                FlashBridge.pushUpdates(updates);
                break;
            }
            case "discard":
            case "busy":
            case "hangup": {
                TL_phone.TL_phoneCallDiscarded discarded =
                        new TL_phone.TL_phoneCallDiscarded();
                discarded.id = peerLong;
                discarded.need_rating = false;
                discarded.need_debug = false;
                discarded.video = state.video;
                discarded.reason = reasonObject("busy".equals(kind)
                        ? "busy" : payload.optString("reason", "hangup"));
                discarded.duration = payload.optInt("duration", 0);
                pushPhoneCall(discarded);
                BY_PEER.remove(FlashBridge.currentAccount() + ":" + from);
                break;
            }
            default:
                break;
        }
    }

    private static void pushPhoneCall(TL_phone.PhoneCall phoneCall) {
        TL_update.TL_updatePhoneCall update = new TL_update.TL_updatePhoneCall();
        update.phone_call = phoneCall;
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        updates.updates.add(update);
        FlashBridge.pushUpdates(updates);
    }
}
