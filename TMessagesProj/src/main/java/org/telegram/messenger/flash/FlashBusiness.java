package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_account;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.UUID;

/**
 * Business + remaining Settings surfaces, original screens only.
 *
 * Root cause of Naruto's "Business Hours -> Unknown": NONE of the
 * business TL requests had a handler, so every one fell through
 * FlashBridge.handle to err(501, FLASH_UNSUPPORTED), which
 * BulletinFactory renders as "Unknown error code: FLASH_UNSUPPORTED".
 *
 * Storage (migration v35):
 *  - profiles.business jsonb: PUBLIC part (work hours, location,
 *    intro) so a second account sees it in the original profile
 *    screen via users.getFullUser (FlashExtra.applyBusiness).
 *  - user_settings.business jsonb: PRIVATE part (greeting/away
 *    config + recipients, quick replies, chat links, connected
 *    bots/agents, paused/disabled peers). RLS own-row only; chat
 *    links resolve for other users through the security-definer
 *    RPC resolve_business_chat_link, and greeting/away auto-send
 *    runs server-side in a messages trigger (v35) so it works
 *    while the owner is offline.
 * Pre-v35 the private column may not exist yet: reads degrade to
 * empty and writes surface a friendly FLASH_ERROR instead of
 * FLASH_UNSUPPORTED/Unknown (integrator applies v35 before build).
 */
final class FlashBusiness {

    private FlashBusiness() {}

    private static int parseIntSafe(String v) {
        try { return Integer.parseInt(v); } catch (Exception e) { return 0; }
    }

    private static long parseLongSafe(String v) {
        try { return Long.parseLong(v); } catch (Exception e) { return 0; }
    }

    // ---------- private business json (user_settings.business) ----------

    interface BizCallback { void onBiz(JSONObject biz); }

    static void getBiz(BizCallback callback) {
        FlashExtra.getSettings("business", callback::onBiz);
    }

    static void saveBiz(JSONObject biz, Runnable done, RequestDelegate cb) {
        FlashExtra.saveSettingsReplace("business", biz, done, cb);
    }

    // ---------- public business json (profiles.business) ----------

    private static void savePublic(String key, JSONObject value,
                                   RequestDelegate cb) {
        String me = FlashBridge.client().getUserId();
        if (me == null) { FlashBridge.err(cb, 401, "AUTH_KEY_UNREGISTERED"); return; }
        // Server RPC (security definer, own-row only): direct
        // PostgREST select+PATCH on profiles.business failed on
        // device with a generic error and lost the real cause.
        // The RPC merges one key atomically and preserves the rest.
        try {
            JSONObject args = new JSONObject()
                    .put("p_key", key)
                    .put("p_value", value == null ? JSONObject.NULL : value);
            FlashBridge.client().rpc("flash_save_business_public", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int c, String m) {
                            org.telegram.messenger.FileLog.e(
                                    "savePublic " + key + " " + c + " " + m);
                            FlashBridge.err(cb, c == 401 ? 401 : 500,
                                    c == 401 ? "AUTH_KEY_UNREGISTERED"
                                            : "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            org.telegram.messenger.FileLog.e(e);
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    /** Fill original UserFull business fields from stored json.
     *  Public fields for everyone; greeting/away only for self
     *  (recipients are private). Called from FlashExtra.getFullUser. */
    static void applyToFullUser(TLRPC.TL_userFull full, JSONObject profile,
                                boolean self, Runnable done) {
        JSONObject biz = profile == null ? null
                : profile.optJSONObject("business");
        if (biz != null) {
            JSONObject hours = biz.optJSONObject("work_hours");
            if (hours != null) {
                TL_account.TL_businessWorkHours wh =
                        new TL_account.TL_businessWorkHours();
                wh.timezone_id = hours.optString("timezone_id", "Africa/Cairo");
                JSONArray open = hours.optJSONArray("weekly_open");
                if (open != null) {
                    for (int i = 0; i < open.length(); i++) {
                        JSONArray pair = open.optJSONArray(i);
                        if (pair == null || pair.length() < 2) continue;
                        TL_account.TL_businessWeeklyOpen w =
                                new TL_account.TL_businessWeeklyOpen();
                        w.start_minute = pair.optInt(0);
                        w.end_minute = pair.optInt(1);
                        wh.weekly_open.add(w);
                    }
                }
                wh.open_now = isOpenNow(wh);
                wh.flags |= 1;
                full.business_work_hours = wh;
                full.flags2 |= 1;
            }
            JSONObject loc = biz.optJSONObject("location");
            if (loc != null) {
                TLRPC.TL_businessLocation location =
                        new TLRPC.TL_businessLocation();
                location.address = loc.optString("address", "");
                if (!loc.isNull("lat")) {
                    TLRPC.TL_geoPoint point = new TLRPC.TL_geoPoint();
                    point.lat = loc.optDouble("lat");
                    point._long = loc.optDouble("long");
                    location.geo_point = point;
                    location.flags |= 1;
                }
                full.business_location = location;
                full.flags2 |= 1 << 1;
            }
            JSONObject intro = biz.optJSONObject("intro");
            if (intro != null) {
                TL_account.TL_businessIntro value =
                        new TL_account.TL_businessIntro();
                value.title = intro.optString("title", "");
                value.description = intro.optString("description", "");
                value.sticker = FlashFiles.document(
                        intro.optJSONObject("sticker_media"));
                if (value.sticker != null) value.flags |= 1;
                full.business_intro = value;
                full.flags2 |= 1 << 4;
            }
        }
        if (!self) { done.run(); return; }
        getBiz(priv -> {
            JSONObject greeting = priv.optJSONObject("greeting");
            if (greeting != null) {
                full.business_greeting_message = greetingFromJson(greeting);
                full.flags2 |= 1 << 2;
            }
            JSONObject away = priv.optJSONObject("away");
            if (away != null) {
                full.business_away_message = awayFromJson(away);
                full.flags2 |= 1 << 3;
            }
            done.run();
        });
    }

    static boolean isOpenNow(TL_account.TL_businessWorkHours wh) {
        try {
            ZoneId zone = ZoneId.of(wh.timezone_id == null
                    ? "Africa/Cairo" : wh.timezone_id);
            java.time.ZonedDateTime now = Instant.now().atZone(zone);
            int minute = (now.getDayOfWeek().getValue() - 1) * 1440
                    + now.getHour() * 60 + now.getMinute();
            for (TL_account.TL_businessWeeklyOpen w : wh.weekly_open) {
                if (minute >= w.start_minute && minute < w.end_minute) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    // ---------- recipients json <-> TL ----------

    private static JSONObject recipientsJson(
            TL_account.TL_inputBusinessRecipients r) throws Exception {
        JSONObject json = new JSONObject();
        if (r == null) return json;
        json.put("existing_chats", r.existing_chats)
                .put("new_chats", r.new_chats)
                .put("contacts", r.contacts)
                .put("non_contacts", r.non_contacts)
                .put("exclude_selected", r.exclude_selected);
        JSONArray users = new JSONArray();
        if (r.users != null) {
            for (TLRPC.InputUser u : r.users) {
                String uuid = u instanceof TLRPC.TL_inputUserSelf
                        ? FlashBridge.client().getUserId()
                        : FlashBridge.uuidForLong(u.user_id);
                if (uuid != null) users.put(uuid);
            }
        }
        return json.put("users", users);
    }

    private static TL_account.TL_businessRecipients recipientsFromJson(
            JSONObject json) {
        TL_account.TL_businessRecipients r =
                new TL_account.TL_businessRecipients();
        if (json == null) return r;
        r.existing_chats = json.optBoolean("existing_chats");
        r.new_chats = json.optBoolean("new_chats");
        r.contacts = json.optBoolean("contacts");
        r.non_contacts = json.optBoolean("non_contacts");
        r.exclude_selected = json.optBoolean("exclude_selected");
        JSONArray users = json.optJSONArray("users");
        if (users != null) {
            for (int i = 0; i < users.length(); i++) {
                r.users.add(FlashBridge.longId(users.optString(i)));
            }
        }
        return r;
    }

    private static JSONObject botRecipientsJson(
            TL_account.TL_inputBusinessBotRecipients r) throws Exception {
        JSONObject json = new JSONObject();
        if (r == null) return json;
        json.put("existing_chats", r.existing_chats)
                .put("new_chats", r.new_chats)
                .put("contacts", r.contacts)
                .put("non_contacts", r.non_contacts)
                .put("exclude_selected", r.exclude_selected);
        JSONArray users = new JSONArray();
        if (r.users != null) {
            for (TLRPC.InputUser u : r.users) {
                String uuid = u instanceof TLRPC.TL_inputUserSelf
                        ? FlashBridge.client().getUserId()
                        : FlashBridge.uuidForLong(u.user_id);
                if (uuid != null) users.put(uuid);
            }
        }
        JSONArray excluded = new JSONArray();
        if (r.exclude_users != null) {
            for (TLRPC.InputUser u : r.exclude_users) {
                String uuid = FlashBridge.uuidForLong(u.user_id);
                if (uuid != null) excluded.put(uuid);
            }
        }
        return json.put("users", users).put("exclude_users", excluded);
    }

    private static TL_account.TL_businessBotRecipients botRecipientsFromJson(
            JSONObject json) {
        TL_account.TL_businessBotRecipients r =
                new TL_account.TL_businessBotRecipients();
        if (json == null) return r;
        r.existing_chats = json.optBoolean("existing_chats");
        r.new_chats = json.optBoolean("new_chats");
        r.contacts = json.optBoolean("contacts");
        r.non_contacts = json.optBoolean("non_contacts");
        r.exclude_selected = json.optBoolean("exclude_selected");
        JSONArray users = json.optJSONArray("users");
        if (users != null) {
            for (int i = 0; i < users.length(); i++) {
                r.users.add(FlashBridge.longId(users.optString(i)));
            }
        }
        JSONArray excluded = json.optJSONArray("exclude_users");
        if (excluded != null) {
            for (int i = 0; i < excluded.length(); i++) {
                r.exclude_users.add(
                        FlashBridge.longId(excluded.optString(i)));
            }
        }
        return r;
    }

    private static JSONObject rightsJson(
            TL_account.TL_businessBotRights r) throws Exception {
        if (r == null) r = new TL_account.TL_businessBotRights();
        return new JSONObject()
                .put("reply", r.reply)
                .put("read_messages", r.read_messages)
                .put("delete_sent_messages", r.delete_sent_messages)
                .put("delete_received_messages", r.delete_received_messages)
                .put("edit_name", r.edit_name)
                .put("edit_bio", r.edit_bio)
                .put("edit_profile_photo", r.edit_profile_photo)
                .put("edit_username", r.edit_username)
                .put("view_gifts", r.view_gifts)
                .put("sell_gifts", r.sell_gifts)
                .put("change_gift_settings", r.change_gift_settings)
                .put("transfer_and_upgrade_gifts",
                        r.transfer_and_upgrade_gifts)
                .put("transfer_stars", r.transfer_stars)
                .put("manage_stories", r.manage_stories);
    }

    private static TL_account.TL_businessBotRights rightsFromJson(
            JSONObject json, boolean legacyCanReply) {
        TL_account.TL_businessBotRights r =
                new TL_account.TL_businessBotRights();
        if (json == null) {
            r.reply = legacyCanReply;
            return r;
        }
        r.reply = json.optBoolean("reply", legacyCanReply);
        r.read_messages = json.optBoolean("read_messages");
        r.delete_sent_messages = json.optBoolean("delete_sent_messages");
        r.delete_received_messages =
                json.optBoolean("delete_received_messages");
        r.edit_name = json.optBoolean("edit_name");
        r.edit_bio = json.optBoolean("edit_bio");
        r.edit_profile_photo = json.optBoolean("edit_profile_photo");
        r.edit_username = json.optBoolean("edit_username");
        r.view_gifts = json.optBoolean("view_gifts");
        r.sell_gifts = json.optBoolean("sell_gifts");
        r.change_gift_settings = json.optBoolean("change_gift_settings");
        r.transfer_and_upgrade_gifts =
                json.optBoolean("transfer_and_upgrade_gifts");
        r.transfer_stars = json.optBoolean("transfer_stars");
        r.manage_stories = json.optBoolean("manage_stories");
        return r;
    }

    private static TL_account.TL_businessGreetingMessage greetingFromJson(
            JSONObject json) {
        TL_account.TL_businessGreetingMessage g =
                new TL_account.TL_businessGreetingMessage();
        g.shortcut_id = json.optInt("shortcut_id");
        g.no_activity_days = json.optInt("no_activity_days", 14);
        g.recipients = recipientsFromJson(json.optJSONObject("recipients"));
        return g;
    }

    private static TL_account.TL_businessAwayMessage awayFromJson(
            JSONObject json) {
        TL_account.TL_businessAwayMessage a =
                new TL_account.TL_businessAwayMessage();
        a.offline_only = json.optBoolean("offline_only");
        a.shortcut_id = json.optInt("shortcut_id");
        String schedule = json.optString("schedule", "always");
        if ("outside_work_hours".equals(schedule)) {
            a.schedule =
                    new TL_account.TL_businessAwayMessageScheduleOutsideWorkHours();
        } else if ("custom".equals(schedule)) {
            TL_account.TL_businessAwayMessageScheduleCustom custom =
                    new TL_account.TL_businessAwayMessageScheduleCustom();
            custom.start_date = json.optInt("start_date");
            custom.end_date = json.optInt("end_date");
            a.schedule = custom;
        } else {
            a.schedule = new TL_account.TL_businessAwayMessageScheduleAlways();
        }
        a.recipients = recipientsFromJson(json.optJSONObject("recipients"));
        return a;
    }

    // ---------- quick replies (private json) ----------

    private static JSONArray quickReplies(JSONObject biz) {
        JSONArray replies = biz.optJSONArray("quick_replies");
        return replies == null ? new JSONArray() : replies;
    }

    private static JSONObject findReply(JSONArray replies, int shortcutId) {
        for (int i = 0; i < replies.length(); i++) {
            JSONObject reply = replies.optJSONObject(i);
            if (reply != null && reply.optInt("id") == shortcutId) {
                return reply;
            }
        }
        return null;
    }

    private static int nextReplyId(JSONArray replies) {
        int max = 0;
        for (int i = 0; i < replies.length(); i++) {
            JSONObject reply = replies.optJSONObject(i);
            if (reply != null) max = Math.max(max, reply.optInt("id"));
        }
        return max + 1;
    }

    private static TLRPC.TL_message replyMessage(JSONObject msg, String me) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = msg.optInt("id");
        message.out = true;
        message.date = msg.optInt("date",
                (int) (System.currentTimeMillis() / 1000));
        message.message = msg.optString("text", "");
        TLRPC.TL_peerUser peer = new TLRPC.TL_peerUser();
        peer.user_id = FlashBridge.longId(me);
        message.peer_id = peer;
        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = peer.user_id;
        message.from_id = from;
        message.quick_reply_shortcut_id = msg.optInt("shortcut_id");
        JSONArray entities = msg.optJSONArray("entities");
        if (entities != null) {
            for (int i = 0; i < entities.length(); i++) {
                TLRPC.MessageEntity entity = FlashBridge.parseEntity(
                        entities.optJSONObject(i));
                if (entity != null) message.entities.add(entity);
            }
        }
        JSONObject media = msg.optJSONObject("media");
        if (media != null) {
            message.media = FlashFiles.messageMedia(
                    media, msg.optString("kind", "text"));
        }
        return message;
    }

    /** Intercept: original quick-reply creation is sendMessage /
     *  sendMedia with quick_reply_shortcut set. Store the template
     *  instead of sending it into the self chat. Returns true when
     *  the request was a quick-reply template. */
    static boolean handleQuickReplySend(TLObject request, RequestDelegate cb) {
        TLRPC.InputQuickReplyShortcut shortcut = null;
        // Each template message: [text, entities, InputMedia or null].
        ArrayList<Object[]> templates = new ArrayList<>();
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage req =
                    (TLRPC.TL_messages_sendMessage) request;
            shortcut = req.quick_reply_shortcut;
            templates.add(new Object[]{
                    req.message == null ? "" : req.message,
                    req.entities, null});
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req =
                    (TLRPC.TL_messages_sendMedia) request;
            shortcut = req.quick_reply_shortcut;
            templates.add(new Object[]{
                    req.message == null ? "" : req.message,
                    req.entities, req.media});
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            TLRPC.TL_messages_sendMultiMedia req =
                    (TLRPC.TL_messages_sendMultiMedia) request;
            shortcut = req.quick_reply_shortcut;
            if (req.multi_media != null) {
                for (TLRPC.TL_inputSingleMedia single : req.multi_media) {
                    templates.add(new Object[]{
                            single.message == null ? "" : single.message,
                            single.entities, single.media});
                }
            }
        }
        if (shortcut == null) return false;
        final TLRPC.InputQuickReplyShortcut sc = shortcut;
        // Upload template media first (same pipeline as a real send),
        // so a photo/video/file quick reply keeps its media instead
        // of degrading to an empty text template.
        ArrayList<JSONObject> storedTemplates = new ArrayList<>();
        uploadTemplates(templates, 0, storedTemplates, () -> {
            getBiz(biz -> {
                try {
                    JSONArray replies = quickReplies(biz);
                    JSONObject reply = null;
                    if (sc instanceof TLRPC.TL_inputQuickReplyShortcutId) {
                        reply = findReply(replies,
                                ((TLRPC.TL_inputQuickReplyShortcutId) sc)
                                        .shortcut_id);
                    } else if (sc instanceof TLRPC.TL_inputQuickReplyShortcut) {
                        String name = ((TLRPC.TL_inputQuickReplyShortcut) sc)
                                .shortcut;
                        for (int i = 0; i < replies.length(); i++) {
                            JSONObject candidate = replies.optJSONObject(i);
                            if (candidate != null && name != null
                                    && name.equals(candidate.optString("name"))) {
                                reply = candidate;
                                break;
                            }
                        }
                        if (reply == null) {
                            reply = new JSONObject()
                                    .put("id", nextReplyId(replies))
                                    .put("name", name == null ? "" : name)
                                    .put("messages", new JSONArray());
                            replies.put(reply);
                        }
                    }
                    if (reply == null) {
                        FlashBridge.err(cb, 400, "QUICK_REPLY_INVALID");
                        return;
                    }
                    JSONArray messages = reply.optJSONArray("messages");
                    if (messages == null) {
                        messages = new JSONArray();
                        reply.put("messages", messages);
                    }
                    int lastMsgId = 0;
                    for (JSONObject stored : storedTemplates) {
                        int msgId = (int) (System.currentTimeMillis() / 1000)
                                + messages.length();
                        stored.put("id", msgId)
                                .put("shortcut_id", reply.optInt("id"))
                                .put("date", (int) (System
                                        .currentTimeMillis() / 1000));
                        messages.put(stored);
                        lastMsgId = msgId;
                    }
                    final int messageCount = messages.length();
                    final int topMsgId = lastMsgId;
                    final int replyId = reply.optInt("id");
                    biz.put("quick_replies", replies);
                    saveBiz(biz, () -> {
                        TLRPC.TL_updates updates = new TLRPC.TL_updates();
                        org.telegram.tgnet.tl.TL_update
                                .TL_updateNewQuickReply update =
                                new org.telegram.tgnet.tl.TL_update
                                        .TL_updateNewQuickReply();
                        TLRPC.TL_quickReply tlReply = new TLRPC.TL_quickReply();
                        tlReply.shortcut_id = replyId;
                        tlReply.top_message = topMsgId;
                        tlReply.count = messageCount;
                        update.quick_reply = tlReply;
                        updates.updates.add(update);
                        FlashBridge.ok(cb, updates);
                    }, cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
        }, cb);
        return true;
    }

    private static void uploadTemplates(ArrayList<Object[]> templates,
            int index, ArrayList<JSONObject> out, Runnable done,
            RequestDelegate cb) {
        if (index >= templates.size()) {
            done.run();
            return;
        }
        Object[] template = templates.get(index);
        String text = (String) template[0];
        @SuppressWarnings("unchecked")
        ArrayList<TLRPC.MessageEntity> entities =
                (ArrayList<TLRPC.MessageEntity>) template[1];
        TLRPC.InputMedia media = (TLRPC.InputMedia) template[2];
        try {
            JSONObject stored = new JSONObject()
                    .put("text", text)
                    .put("entities", FlashBridge.entitiesJson(entities))
                    .put("kind", "text");
            if (media == null) {
                out.add(stored);
                uploadTemplates(templates, index + 1, out, done, cb);
                return;
            }
            String me = FlashBridge.client().getUserId();
            FlashBridge.uploadInputMedia(media, "media",
                    "quick-replies/" + me, (mediaJson, kind) -> {
                        try {
                            if (mediaJson != null) {
                                stored.put("media", mediaJson)
                                        .put("kind", kind == null
                                                ? "text" : kind);
                            }
                            out.add(stored);
                            uploadTemplates(templates, index + 1, out,
                                    done, cb);
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    private static void sendTemplates(String chatUuid,
            ArrayList<JSONObject> templates, int index,
            RequestDelegate cb) {
        if (index >= templates.size()) {
            FlashBridge.loadDialogs(null);
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return;
        }
        JSONObject msg = templates.get(index);
        try {
            JSONObject row = new JSONObject()
                    .put("chat_id", chatUuid)
                    .put("sender_id", FlashBridge.client().getUserId())
                    .put("text", msg.optString("text", ""))
                    .put("kind", msg.optString("kind", "text"))
                    .put("media", msg.optJSONObject("media") == null
                            ? new JSONObject()
                            : msg.optJSONObject("media"))
                    .put("entities", msg.optJSONArray("entities") == null
                            ? new JSONArray()
                            : msg.optJSONArray("entities"));
            FlashBridge.client().insert("messages", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    sendTemplates(chatUuid, templates, index + 1, cb);
                }
                @Override public void onError(int code, String message) {
                    FlashBridge.err(cb, code == 401 ? 401 : 500,
                            code == 401 ? "AUTH_KEY_UNREGISTERED"
                                    : "FLASH_ERROR");
                }
            });
        } catch (Exception e) {
            FlashBridge.err(cb, 500, "FLASH_ERROR");
        }
    }

    // ---------- dispatch ----------

    static boolean handle(TLObject request, RequestDelegate cb) {
        try {
            return handleInner(request, cb);
        } catch (Throwable e) {
            org.telegram.messenger.FileLog.e(e);
            // Unknown local failure: silent 406, never generic banner.
            FlashBridge.errSilent(cb, "FLASH_ERROR");
            return true;
        }
    }

    private static boolean handleInner(TLObject request, RequestDelegate cb)
            throws Exception {
        // ----- Business Hours (Naruto's screenshot) -----
        if (request instanceof TL_account.updateBusinessWorkHours) {
            TL_account.updateBusinessWorkHours req =
                    (TL_account.updateBusinessWorkHours) request;
            if (req.business_work_hours == null) {
                savePublic("work_hours", null, cb);
                return true;
            }
            String timezone = req.business_work_hours.timezone_id;
            if (timezone == null || timezone.isEmpty()) {
                timezone = ZoneId.systemDefault().getId();
            }
            try {
                ZoneId.of(timezone);
            } catch (Exception e) {
                FlashBridge.err(cb, 400, "TIMEZONE_INVALID");
                return true;
            }
            JSONArray open = new JSONArray();
            if (req.business_work_hours.weekly_open != null) {
                for (TL_account.TL_businessWeeklyOpen w
                        : req.business_work_hours.weekly_open) {
                    if (w.start_minute < 0 || w.end_minute > 7 * 1440
                            || w.end_minute <= w.start_minute) {
                        FlashBridge.err(cb, 400, "WORK_HOURS_INVALID");
                        return true;
                    }
                    open.put(new JSONArray()
                            .put(w.start_minute).put(w.end_minute));
                }
            }
            savePublic("work_hours", new JSONObject()
                    .put("timezone_id", timezone)
                    .put("weekly_open", open), cb);
            return true;
        }
        if (request instanceof TLRPC.TL_help_getTimezonesList) {
            // Real zone list with CURRENT offsets (Africa/Cairo
            // follows Egypt DST rules via java.time), so the
            // original timezone selector shows/saves correctly.
            TLRPC.TL_help_timezonesList res =
                    new TLRPC.TL_help_timezonesList();
            ArrayList<String> ids =
                    new ArrayList<>(ZoneId.getAvailableZoneIds());
            Collections.sort(ids);
            Instant now = Instant.now();
            for (String id : ids) {
                TLRPC.TL_timezone tz = new TLRPC.TL_timezone();
                tz.id = id;
                tz.name = id.replace('_', ' ');
                tz.utc_offset = ZoneId.of(id).getRules()
                        .getOffset(now).getTotalSeconds();
                res.timezones.add(tz);
            }
            res.hash = ids.size();
            FlashBridge.ok(cb, res);
            return true;
        }
        // ----- Business location / intro (public) -----
        if (request instanceof TL_account.updateBusinessLocation) {
            TL_account.updateBusinessLocation req =
                    (TL_account.updateBusinessLocation) request;
            if (req.address == null && req.geo_point == null) {
                savePublic("location", null, cb);
                return true;
            }
            JSONObject loc = new JSONObject()
                    .put("address", req.address == null ? "" : req.address);
            if (req.geo_point instanceof TLRPC.TL_inputGeoPoint) {
                TLRPC.TL_inputGeoPoint point =
                        (TLRPC.TL_inputGeoPoint) req.geo_point;
                loc.put("lat", point.lat).put("long", point._long);
            }
            savePublic("location", loc, cb);
            return true;
        }
        if (request instanceof TL_account.updateBusinessIntro) {
            TL_account.updateBusinessIntro req =
                    (TL_account.updateBusinessIntro) request;
            if (req.intro == null) {
                savePublic("intro", null, cb);
                return true;
            }
            JSONObject introJson = new JSONObject()
                    .put("title", req.intro.title == null
                            ? "" : req.intro.title)
                    .put("description", req.intro.description == null
                            ? "" : req.intro.description);
            // Persist the intro sticker too (was silently dropped).
            try {
                if (req.intro.sticker instanceof TLRPC.TL_inputDocument) {
                    TLRPC.TL_inputDocument doc =
                            (TLRPC.TL_inputDocument) req.intro.sticker;
                    String[] ref = FlashFiles.parseReference(doc.file_reference);
                    if (ref != null) {
                        introJson.put("sticker_media", FlashFiles.mediaJson(
                                ref[0], ref[1], ref[2],
                                parseIntSafe(ref[4]), parseIntSafe(ref[5]),
                                parseLongSafe(ref[6]), parseLongSafe(ref[3]),
                                ref[7], "sticker"));
                    }
                }
            } catch (Exception e) {
                org.telegram.messenger.FileLog.e(e);
            }
            savePublic("intro", introJson, cb);
            return true;
        }
        // ----- Greeting / away (private; auto-send server-side) -----
        if (request instanceof TL_account.updateBusinessGreetingMessage) {
            TL_account.updateBusinessGreetingMessage req =
                    (TL_account.updateBusinessGreetingMessage) request;
            getBiz(biz -> {
                try {
                    if (req.message == null) {
                        biz.remove("greeting");
                    } else {
                        biz.put("greeting", new JSONObject()
                                .put("shortcut_id", req.message.shortcut_id)
                                .put("no_activity_days",
                                        req.message.no_activity_days)
                                .put("recipients", recipientsJson(
                                        req.message.recipients)));
                    }
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.updateBusinessAwayMessage) {
            TL_account.updateBusinessAwayMessage req =
                    (TL_account.updateBusinessAwayMessage) request;
            getBiz(biz -> {
                try {
                    if (req.message == null) {
                        biz.remove("away");
                    } else {
                        JSONObject away = new JSONObject()
                                .put("shortcut_id", req.message.shortcut_id)
                                .put("offline_only", req.message.offline_only)
                                .put("recipients", recipientsJson(
                                        req.message.recipients));
                        if (req.message.schedule instanceof TL_account
                                .TL_businessAwayMessageScheduleOutsideWorkHours) {
                            away.put("schedule", "outside_work_hours");
                        } else if (req.message.schedule instanceof TL_account
                                .TL_businessAwayMessageScheduleCustom) {
                            TL_account.TL_businessAwayMessageScheduleCustom c =
                                    (TL_account
                                            .TL_businessAwayMessageScheduleCustom)
                                            req.message.schedule;
                            away.put("schedule", "custom")
                                    .put("start_date", c.start_date)
                                    .put("end_date", c.end_date);
                        } else {
                            away.put("schedule", "always");
                        }
                        biz.put("away", away);
                    }
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        // ----- Quick replies -----
        if (request instanceof TLRPC.TL_messages_getQuickReplies) {
            getBiz(biz -> {
                JSONArray replies = quickReplies(biz);
                TLRPC.TL_messages_quickReplies res =
                        new TLRPC.TL_messages_quickReplies();
                String me = FlashBridge.client().getUserId();
                for (int i = 0; i < replies.length(); i++) {
                    JSONObject reply = replies.optJSONObject(i);
                    if (reply == null) continue;
                    JSONArray messages = reply.optJSONArray("messages");
                    TLRPC.TL_quickReply tl = new TLRPC.TL_quickReply();
                    tl.shortcut_id = reply.optInt("id");
                    tl.shortcut = reply.optString("name", "");
                    tl.count = messages == null ? 0 : messages.length();
                    if (messages != null && messages.length() > 0) {
                        JSONObject top = messages.optJSONObject(
                                messages.length() - 1);
                        if (top != null) {
                            tl.top_message = top.optInt("id");
                            res.messages.add(replyMessage(top, me));
                        }
                    }
                    res.quick_replies.add(tl);
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getQuickReplyMessages) {
            TLRPC.TL_messages_getQuickReplyMessages req =
                    (TLRPC.TL_messages_getQuickReplyMessages) request;
            getBiz(biz -> {
                JSONObject reply = findReply(quickReplies(biz),
                        req.shortcut_id);
                TLRPC.TL_messages_messages res =
                        new TLRPC.TL_messages_messages();
                if (reply != null) {
                    JSONArray messages = reply.optJSONArray("messages");
                    String me = FlashBridge.client().getUserId();
                    if (messages != null) {
                        for (int i = 0; i < messages.length(); i++) {
                            JSONObject msg = messages.optJSONObject(i);
                            if (msg != null) {
                                res.messages.add(replyMessage(msg, me));
                            }
                        }
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_checkQuickReplyShortcut) {
            String name = ((TLRPC.TL_messages_checkQuickReplyShortcut)
                    request).shortcut;
            getBiz(biz -> {
                JSONArray replies = quickReplies(biz);
                boolean taken = false;
                for (int i = 0; i < replies.length(); i++) {
                    JSONObject reply = replies.optJSONObject(i);
                    if (reply != null && name != null
                            && name.equals(reply.optString("name"))) {
                        taken = true;
                    }
                }
                FlashBridge.ok(cb, taken
                        ? new TLRPC.TL_boolFalse() : new TLRPC.TL_boolTrue());
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_editQuickReplyShortcut) {
            TLRPC.TL_messages_editQuickReplyShortcut req =
                    (TLRPC.TL_messages_editQuickReplyShortcut) request;
            getBiz(biz -> {
                try {
                    JSONObject reply = findReply(quickReplies(biz),
                            req.shortcut_id);
                    if (reply == null) {
                        FlashBridge.err(cb, 400, "QUICK_REPLY_INVALID");
                        return;
                    }
                    reply.put("name", req.shortcut == null
                            ? "" : req.shortcut);
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteQuickReplyShortcut) {
            int shortcutId = ((TLRPC.TL_messages_deleteQuickReplyShortcut)
                    request).shortcut_id;
            getBiz(biz -> {
                try {
                    JSONArray replies = quickReplies(biz);
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < replies.length(); i++) {
                        JSONObject reply = replies.optJSONObject(i);
                        if (reply != null
                                && reply.optInt("id") != shortcutId) {
                            kept.put(reply);
                        }
                    }
                    biz.put("quick_replies", kept);
                    // Greeting/away pointing at a deleted shortcut
                    // would auto-send nothing: clear them too.
                    JSONObject greeting = biz.optJSONObject("greeting");
                    if (greeting != null
                            && greeting.optInt("shortcut_id") == shortcutId) {
                        biz.remove("greeting");
                    }
                    JSONObject away = biz.optJSONObject("away");
                    if (away != null
                            && away.optInt("shortcut_id") == shortcutId) {
                        biz.remove("away");
                    }
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_deleteQuickReplyMessages) {
            TLRPC.TL_messages_deleteQuickReplyMessages req =
                    (TLRPC.TL_messages_deleteQuickReplyMessages) request;
            getBiz(biz -> {
                try {
                    JSONObject reply = findReply(quickReplies(biz),
                            req.shortcut_id);
                    if (reply != null && req.id != null) {
                        JSONArray messages = reply.optJSONArray("messages");
                        JSONArray kept = new JSONArray();
                        if (messages != null) {
                            for (int i = 0; i < messages.length(); i++) {
                                JSONObject msg = messages.optJSONObject(i);
                                if (msg != null
                                        && !req.id.contains(msg.optInt("id"))) {
                                    kept.put(msg);
                                }
                            }
                        }
                        reply.put("messages", kept);
                    }
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_updates()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_reorderQuickReplies) {
            TLRPC.TL_messages_reorderQuickReplies req =
                    (TLRPC.TL_messages_reorderQuickReplies) request;
            getBiz(biz -> {
                try {
                    JSONArray replies = quickReplies(biz);
                    JSONArray ordered = new JSONArray();
                    if (req.order != null) {
                        for (Integer id : req.order) {
                            JSONObject reply = findReply(replies, id);
                            if (reply != null) ordered.put(reply);
                        }
                    }
                    for (int i = 0; i < replies.length(); i++) {
                        JSONObject reply = replies.optJSONObject(i);
                        if (reply != null && (req.order == null
                                || !req.order.contains(reply.optInt("id")))) {
                            ordered.put(reply);
                        }
                    }
                    biz.put("quick_replies", ordered);
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_sendQuickReplyMessages) {
            TLRPC.TL_messages_sendQuickReplyMessages req =
                    (TLRPC.TL_messages_sendQuickReplyMessages) request;
            getBiz(biz -> {
                JSONObject reply = findReply(quickReplies(biz),
                        req.shortcut_id);
                if (reply == null) {
                    FlashBridge.err(cb, 400, "QUICK_REPLY_INVALID");
                    return;
                }
                JSONArray messages = reply.optJSONArray("messages");
                ArrayList<JSONObject> chosen = new ArrayList<>();
                if (messages != null) {
                    for (int i = 0; i < messages.length(); i++) {
                        JSONObject msg = messages.optJSONObject(i);
                        if (msg == null) continue;
                        if (req.id != null && !req.id.isEmpty()
                                && !req.id.contains(msg.optInt("id"))) {
                            continue;
                        }
                        if (msg.optString("text", "").isEmpty()
                                && msg.optJSONObject("media") == null) {
                            continue;
                        }
                        chosen.add(msg);
                    }
                }
                if (chosen.isEmpty()) {
                    FlashBridge.err(cb, 400, "QUICK_REPLY_INVALID");
                    return;
                }
                // Send every template as its own message (media and
                // entities intact) instead of one merged text blob.
                FlashBridge.resolveChat(req.peer,
                        new FlashBridge.ChatResolver() {
                    @Override public void onChat(String chatUuid,
                            TLRPC.Peer peer) {
                        sendTemplates(chatUuid, chosen, 0, cb);
                    }
                    @Override public void onError() {
                        FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                    }
                });
            });
            return true;
        }
        // ----- Business chat links -----
        if (request instanceof TL_account.getBusinessChatLinks) {
            getBiz(biz -> {
                TL_account.businessChatLinks res =
                        new TL_account.businessChatLinks();
                JSONArray links = biz.optJSONArray("chat_links");
                if (links != null) {
                    for (int i = 0; i < links.length(); i++) {
                        JSONObject link = links.optJSONObject(i);
                        if (link != null) res.links.add(chatLink(link));
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.createBusinessChatLink) {
            TL_account.createBusinessChatLink req =
                    (TL_account.createBusinessChatLink) request;
            getBiz(biz -> {
                try {
                    JSONArray links = biz.optJSONArray("chat_links");
                    if (links == null) links = new JSONArray();
                    String slug = UUID.randomUUID().toString()
                            .replace("-", "").substring(0, 16);
                    JSONObject link = new JSONObject()
                            .put("slug", slug)
                            .put("message", req.link == null
                                    || req.link.message == null
                                    ? "" : req.link.message)
                            .put("title", req.link == null
                                    || req.link.title == null
                                    ? "" : req.link.title)
                            .put("views", 0);
                    links.put(link);
                    biz.put("chat_links", links);
                    saveBiz(biz, () -> FlashBridge.ok(cb, chatLink(link)),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.editBusinessChatLink) {
            TL_account.editBusinessChatLink req =
                    (TL_account.editBusinessChatLink) request;
            getBiz(biz -> {
                try {
                    JSONArray links = biz.optJSONArray("chat_links");
                    JSONObject found = null;
                    if (links != null) {
                        for (int i = 0; i < links.length(); i++) {
                            JSONObject link = links.optJSONObject(i);
                            if (link != null && req.slug != null
                                    && req.slug.equals(
                                            link.optString("slug"))) {
                                found = link;
                            }
                        }
                    }
                    if (found == null) {
                        FlashBridge.err(cb, 400, "LINK_INVALID");
                        return;
                    }
                    if (req.link != null) {
                        found.put("message", req.link.message == null
                                ? "" : req.link.message);
                        found.put("title", req.link.title == null
                                ? "" : req.link.title);
                    }
                    JSONObject result = found;
                    saveBiz(biz, () -> FlashBridge.ok(cb, chatLink(result)),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.deleteBusinessChatLink) {
            String slug = ((TL_account.deleteBusinessChatLink) request).slug;
            getBiz(biz -> {
                try {
                    JSONArray links = biz.optJSONArray("chat_links");
                    JSONArray kept = new JSONArray();
                    if (links != null) {
                        for (int i = 0; i < links.length(); i++) {
                            JSONObject link = links.optJSONObject(i);
                            if (link != null && !slugEquals(link, slug)) {
                                kept.put(link);
                            }
                        }
                    }
                    biz.put("chat_links", kept);
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.resolveBusinessChatLink) {
            String slug = ((TL_account.resolveBusinessChatLink) request).slug;
            try {
                FlashBridge.client().rpc("resolve_business_chat_link",
                        new JSONObject().put("p_slug",
                                slug == null ? "" : slug),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject row = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (row == null) {
                                    FlashBridge.err(cb, 400, "LINK_INVALID");
                                    return;
                                }
                                TL_account.resolvedBusinessChatLinks res =
                                        new TL_account
                                                .resolvedBusinessChatLinks();
                                TLRPC.TL_peerUser peer =
                                        new TLRPC.TL_peerUser();
                                peer.user_id = FlashBridge.longId(
                                        row.optString("owner_id"));
                                res.peer = peer;
                                res.message = row.optString("message", "");
                                FlashBridge.ok(cb, res);
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.err(cb, 400, "LINK_INVALID");
                            }
                        });
            } catch (Exception e) {
                FlashBridge.err(cb, 400, "LINK_INVALID");
            }
            return true;
        }
        // ----- Connected bots / agents -----
        if (request instanceof TL_account.getConnectedBots) {
            getBiz(biz -> {
                TL_account.connectedBots res = new TL_account.connectedBots();
                JSONArray bots = biz.optJSONArray("connected_bots");
                if (bots != null) {
                    for (int i = 0; i < bots.length(); i++) {
                        JSONObject bot = bots.optJSONObject(i);
                        if (bot == null) continue;
                        TL_account.TL_connectedBot connected =
                                new TL_account.TL_connectedBot();
                        connected.bot_id =
                                FlashBridge.longId(bot.optString("bot_id"));
                        connected.date = bot.optInt("date");
                        connected.device = "Android";
                        connected.location = "";
                        connected.recipients = botRecipientsFromJson(
                                bot.optJSONObject("recipients"));
                        connected.rights = rightsFromJson(
                                bot.optJSONObject("rights"),
                                bot.optBoolean("can_reply", true));
                        res.connected_bots.add(connected);
                    }
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.updateConnectedBot) {
            TL_account.updateConnectedBot req =
                    (TL_account.updateConnectedBot) request;
            String botUuid = req.bot == null ? null
                    : FlashBridge.uuidForLong(req.bot.user_id);
            if (botUuid == null) {
                FlashBridge.err(cb, 400, "BOT_INVALID");
                return true;
            }
            // Agent must be a real bot on our server.
            FlashBridge.client().select("bots",
                    "id=eq." + botUuid + "&is_active=eq.true&select=id",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            if (rows.length() == 0) {
                                FlashBridge.err(cb, 400, "BOT_INVALID");
                                return;
                            }
                            getBiz(biz -> {
                                try {
                                    JSONArray bots = biz.optJSONArray(
                                            "connected_bots");
                                    if (bots == null) bots = new JSONArray();
                                    JSONArray kept = new JSONArray();
                                    String connectionId = null;
                                    int connectedDate = (int) (System
                                            .currentTimeMillis() / 1000);
                                    for (int i = 0; i < bots.length(); i++) {
                                        JSONObject bot = bots.optJSONObject(i);
                                        if (bot != null && botUuid.equals(
                                                bot.optString("bot_id"))) {
                                            connectionId = bot.optString(
                                                    "connection_id", null);
                                            if (bot.optInt("date") > 0) {
                                                connectedDate =
                                                        bot.optInt("date");
                                            }
                                        } else if (bot != null) {
                                            kept.put(bot);
                                        }
                                    }
                                    if (!req.deleted) {
                                        if (connectionId == null
                                                || connectionId.isEmpty()) {
                                            connectionId = UUID.randomUUID()
                                                    .toString();
                                        }
                                        kept.put(new JSONObject()
                                                .put("bot_id", botUuid)
                                                .put("connection_id",
                                                        connectionId)
                                                .put("can_reply", req.rights
                                                        == null
                                                        || req.rights.reply)
                                                .put("rights", rightsJson(
                                                        req.rights))
                                                .put("recipients",
                                                        botRecipientsJson(
                                                                req.recipients))
                                                .put("date", connectedDate));
                                    }
                                    biz.put("connected_bots", kept);
                                    saveBiz(biz, () -> FlashBridge.ok(cb,
                                            new TLRPC.TL_updates()), cb);
                                } catch (Exception e) {
                                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                                }
                            });
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TL_account.toggleConnectedBotPaused
                || request instanceof TL_account.disablePeerConnectedBot) {
            TLRPC.InputPeer peer = request instanceof TL_account
                    .toggleConnectedBotPaused
                    ? ((TL_account.toggleConnectedBotPaused) request).peer
                    : ((TL_account.disablePeerConnectedBot) request).peer;
            boolean paused = request instanceof TL_account
                    .disablePeerConnectedBot
                    || ((TL_account.toggleConnectedBotPaused) request).paused;
            String peerUuid = peer == null ? null
                    : FlashBridge.uuidForLong(peer.user_id);
            getBiz(biz -> {
                try {
                    JSONArray list = biz.optJSONArray("paused_peers");
                    if (list == null) list = new JSONArray();
                    JSONArray kept = new JSONArray();
                    for (int i = 0; i < list.length(); i++) {
                        if (!list.optString(i).equals(peerUuid)) {
                            kept.put(list.optString(i));
                        }
                    }
                    if (paused && peerUuid != null) kept.put(peerUuid);
                    biz.put("paused_peers", kept);
                    saveBiz(biz,
                            () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                            cb);
                } catch (Exception e) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        if (request instanceof TL_account.confirmBotConnection) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        return handleSettings(request, cb);
    }

    private static boolean slugEquals(JSONObject link, String slug) {
        return slug != null && slug.equals(link.optString("slug"));
    }

    private static TL_account.TL_businessChatLink chatLink(JSONObject link) {
        TL_account.TL_businessChatLink res =
                new TL_account.TL_businessChatLink();
        res.link = FlashBridge.profileLinkBase() + "m/"
                + link.optString("slug");
        res.message = link.optString("message", "");
        res.title = link.optString("title", "");
        res.views = link.optInt("views");
        if (!res.title.isEmpty()) res.flags |= 1;
        return res;
    }

    // ---------- remaining Settings surfaces ----------

    private static boolean boolSetting(String section, String key,
                                       boolean value, RequestDelegate cb) {
        FlashExtra.getSettings(section, json -> {
            try {
                json.put(key, value);
                FlashExtra.saveSettings(section, json,
                        () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()),
                        cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
        return true;
    }

    // Settings persistence (track J): generic user_settings json
    // write/read for original settings surfaces that used to answer
    // fake success / empty defaults and revert on reopen.
    interface JsonMutator { void mutate(JSONObject json) throws Exception; }

    private static boolean jsonSetting(String section, JsonMutator mutator,
                                       Runnable done, RequestDelegate cb) {
        FlashExtra.getSettings(section, json -> {
            try {
                mutator.mutate(json);
                FlashExtra.saveSettings(section, json, done, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
        return true;
    }

    private static Object field(Object target, String name) {
        try {
            java.lang.reflect.Field f =
                    target.getClass().getField(name);
            return f.get(target);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean handleSettings(TLObject request,
                                          RequestDelegate cb)
            throws Exception {
        // Language packs from Naruto's server (lang_packs /
        // lang_strings), original LocaleController cache/fallback:
        // on any server failure answer the built-in en/ar metadata
        // and an empty difference so internal strings stay in use.
        if (request instanceof TLRPC.TL_langpack_getLanguages) {
            FlashBridge.client().select("lang_packs",
                    "is_enabled=eq.true&select=*&order=sort_order.asc",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    org.telegram.tgnet.Vector<TLRPC.TL_langPackLanguage> res =
                            new org.telegram.tgnet.Vector<>(
                                    TLRPC.TL_langPackLanguage::TLdeserialize);
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        if (row != null) res.objects.add(languageFromRow(row));
                    }
                    if (res.objects.isEmpty()) {
                        res.objects.add(language("en", "English",
                                "English", false));
                        res.objects.add(language("ar", "Arabic",
                                "العربية", true));
                    }
                    FlashBridge.ok(cb, res);
                }
                @Override public void onError(int c, String m) {
                    org.telegram.tgnet.Vector<TLRPC.TL_langPackLanguage> res =
                            new org.telegram.tgnet.Vector<>(
                                    TLRPC.TL_langPackLanguage::TLdeserialize);
                    res.objects.add(language("en", "English",
                            "English", false));
                    res.objects.add(language("ar", "Arabic",
                            "العربية", true));
                    FlashBridge.ok(cb, res);
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_langpack_getLanguage) {
            String code = ((TLRPC.TL_langpack_getLanguage) request).lang_code;
            String safe = code == null ? "en"
                    : code.replaceAll("[^A-Za-z0-9_-]", "");
            FlashBridge.client().select("lang_packs",
                    "lang_code=eq." + safe + "&select=*&limit=1",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    JSONObject row = rows.length() > 0
                            ? rows.optJSONObject(0) : null;
                    FlashBridge.ok(cb, row != null
                            ? languageFromRow(row)
                            : "ar".equals(safe)
                                    ? language("ar", "Arabic",
                                            "العربية", true)
                                    : language("en", "English",
                                            "English", false));
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.ok(cb, "ar".equals(safe)
                            ? language("ar", "Arabic", "العربية", true)
                            : language("en", "English", "English", false));
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_langpack_getLangPack
                || request instanceof TLRPC.TL_langpack_getStrings
                || request instanceof TLRPC.TL_langpack_getDifference) {
            String code = request instanceof TLRPC.TL_langpack_getLangPack
                    ? ((TLRPC.TL_langpack_getLangPack) request).lang_code
                    : request instanceof TLRPC.TL_langpack_getStrings
                    ? ((TLRPC.TL_langpack_getStrings) request).lang_code
                    : ((TLRPC.TL_langpack_getDifference) request).lang_code;
            int fromVersion = request instanceof
                    TLRPC.TL_langpack_getDifference
                    ? ((TLRPC.TL_langpack_getDifference) request).from_version
                    : 0;
            java.util.List<String> keys = null;
            if (request instanceof TLRPC.TL_langpack_getStrings) {
                keys = ((TLRPC.TL_langpack_getStrings) request).keys;
            }
            langPackDifference(code, fromVersion, keys, cb);
            return true;
        }
        // Folders / chat settings
        if (request instanceof TLRPC.TL_messages_toggleDialogFilterTags) {
            boolean enabled =
                    ((TLRPC.TL_messages_toggleDialogFilterTags) request)
                            .enabled;
            return jsonSetting("settings",
                    json -> json.put("folder_tags", enabled),
                    () -> {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        FlashBridge.pushDialogFiltersUpdate();
                    }, cb);
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            Object order = field(request, "order");
            JSONArray ids = new JSONArray();
            if (order instanceof java.util.List) {
                for (Object id : (java.util.List<?>) order) {
                    ids.put(id instanceof Number
                            ? ((Number) id).intValue() : 0);
                }
            }
            return jsonSetting("settings",
                    json -> json.put("folder_order", ids),
                    () -> {
                        // Persist order on the folder rows too, so
                        // getDialogFilters (position order) and
                        // other devices agree with the main screen.
                        String me = FlashBridge.client().getUserId();
                        FlashBridge.client().select("chat_folders",
                                "owner_id=eq." + me
                                        + "&select=id,client_id",
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                for (int pos = 0; pos < ids.length();
                                        pos++) {
                                    int wanted = ids.optInt(pos, 0);
                                    for (int i = 0; i < rows.length();
                                            i++) {
                                        JSONObject row =
                                                rows.optJSONObject(i);
                                        if (row == null) continue;
                                        int clientId =
                                                row.optInt("client_id", 0);
                                        int id = clientId != 0 ? clientId
                                                : FlashBridge.intId(
                                                        row.optString("id"));
                                        if (id != wanted) continue;
                                        try {
                                            FlashBridge.client().update(
                                                    "chat_folders",
                                                    "id=eq." + row
                                                            .optString("id")
                                                            + "&owner_id=eq."
                                                            + me,
                                                    new JSONObject().put(
                                                            "position", pos),
                                                    new FlashSupabaseClient
                                                            .Callback<JSONArray>() {
                                                @Override public void onSuccess(JSONArray r) {}
                                                @Override public void onError(int c, String m) {}
                                            });
                                        } catch (Exception ignored) {}
                                    }
                                }
                                FlashBridge.pushDialogFiltersUpdate();
                            }
                            @Override public void onError(int c, String m) {
                                FlashBridge.pushDialogFiltersUpdate();
                            }
                        });
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }, cb);
        }
        if (request instanceof TLRPC.TL_messages_getSuggestedDialogFilters) {
            FlashBridge.ok(cb, new org.telegram.tgnet.Vector<>(
                    TLRPC.TL_dialogFilterSuggested::TLdeserialize));
            return true;
        }
        if (request instanceof TLRPC.TL_folders_editPeerFolders) {
            // Archive/unarchive peers: persist chat_members.is_archived
            // (was fake success; archived chats came back on reload).
            Object peers = field(request, "folder_peers");
            if (!(peers instanceof java.util.List)
                    || ((java.util.List<?>) peers).isEmpty()) {
                FlashBridge.ok(cb, new TLRPC.TL_updates());
                return true;
            }
            java.util.List<?> list = (java.util.List<?>) peers;
            final int[] remaining = {list.size()};
            Runnable step = () -> {
                if (--remaining[0] <= 0) {
                    FlashBridge.ok(cb, new TLRPC.TL_updates());
                }
            };
            for (Object folderPeer : list) {
                Object peer = field(folderPeer, "peer");
                Object folderId = field(folderPeer, "folder_id");
                boolean archive = folderId instanceof Number
                        && ((Number) folderId).intValue() == 1;
                if (!(peer instanceof TLRPC.InputPeer)) { step.run(); continue; }
                FlashBridge.resolveChat((TLRPC.InputPeer) peer,
                        new FlashBridge.ChatResolver() {
                    @Override public void onChat(String chatUuid,
                                                 TLRPC.Peer resolved) {
                        try {
                            FlashBridge.client().update("chat_members",
                                    "chat_id=eq." + chatUuid + "&user_id=eq."
                                            + FlashBridge.client().getUserId(),
                                    new JSONObject().put("is_archived", archive),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray rows) { step.run(); }
                                        @Override public void onError(
                                                int c, String m) { step.run(); }
                                    });
                        } catch (Exception e) { step.run(); }
                    }
                    @Override public void onError() { step.run(); }
                });
            }
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setHistoryTTL) {
            // Per-chat Auto-Delete override from the original
            // surface. The server RPC owns permission (either party
            // in a direct chat, change_info admins in groups),
            // admin-config validation, and the original service
            // line both sides see; expiry itself is stamped and
            // purged server-side from send time. A direct table
            // update (the old path) let only the chat owner change
            // it and produced no service message.
            TLRPC.TL_messages_setHistoryTTL req =
                    (TLRPC.TL_messages_setHistoryTTL) request;
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid,
                                             TLRPC.Peer peer) {
                    try {
                        FlashBridge.client().rpc("flash_set_chat_ttl",
                                new JSONObject()
                                        .put("p_chat", chatUuid)
                                        .put("p_period", Math.max(0,
                                                req.period)),
                                new FlashSupabaseClient
                                        .Callback<JSONArray>() {
                                    @Override public void onSuccess(
                                            JSONArray rows) {
                                        JSONObject result =
                                                rows.length() > 0
                                                ? rows.optJSONObject(0)
                                                : null;
                                        int period = result == null
                                                ? Math.max(0, req.period)
                                                : result.optInt(
                                                        "ttl_period", 0);
                                        TLRPC.TL_updates updates =
                                                new TLRPC.TL_updates();
                                        org.telegram.tgnet.tl.TL_update
                                                .TL_updatePeerHistoryTTL update =
                                                new org.telegram.tgnet.tl.TL_update
                                                        .TL_updatePeerHistoryTTL();
                                        update.peer = peer;
                                        update.ttl_period = period;
                                        updates.updates.add(update);
                                        JSONObject msg = result == null
                                                ? null : result
                                                        .optJSONObject(
                                                                "message");
                                        if (msg != null) {
                                            FlashBridge
                                                    .registerMessageRow(msg);
                                            TLRPC.Message service =
                                                    FlashBridge.toMessage(
                                                            msg, peer);
                                            if (peer instanceof TLRPC
                                                    .TL_peerChannel) {
                                                org.telegram.tgnet.tl
                                                        .TL_update
                                                        .TL_updateNewChannelMessage nm =
                                                        new org.telegram
                                                                .tgnet.tl
                                                                .TL_update
                                                                .TL_updateNewChannelMessage();
                                                nm.message = service;
                                                nm.pts = service.id;
                                                nm.pts_count = 1;
                                                updates.updates.add(nm);
                                            } else {
                                                org.telegram.tgnet.tl
                                                        .TL_update
                                                        .TL_updateNewMessage nm =
                                                        new org.telegram
                                                                .tgnet.tl
                                                                .TL_update
                                                                .TL_updateNewMessage();
                                                nm.message = service;
                                                nm.pts = service.id;
                                                nm.pts_count = 1;
                                                updates.updates.add(nm);
                                            }
                                            updates.date = service.date;
                                        }
                                        FlashBridge.ok(cb, updates);
                                        FlashBridge.loadDialogs(null);
                                    }
                                    @Override public void onError(
                                            int c, String m) {
                                        String msg = m == null ? "" : m;
                                        if (msg.contains(
                                                "AUTO_DELETE_DISABLED")) {
                                            FlashBridge.err(cb, 403,
                                                    "AUTO_DELETE_DISABLED");
                                        } else if (msg.contains(
                                                "AUTO_DELETE_PERIOD")) {
                                            FlashBridge.err(cb, 400,
                                                    "AUTO_DELETE_PERIOD_NOT_ALLOWED");
                                        } else if (msg.contains(
                                                "CHAT_ADMIN_REQUIRED")) {
                                            FlashBridge.err(cb, 403,
                                                    "CHAT_ADMIN_REQUIRED");
                                        } else {
                                            FlashBridge.err(cb, 500,
                                                    "FLASH_ERROR");
                                        }
                                    }
                                });
                    } catch (Exception e) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                }
                @Override public void onError() {
                    FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getPaidReactionPrivacy) {
            // Persisted paid-reaction privacy (was empty updates /
            // always Default; also shadows FlashThemes' copy).
            FlashExtra.getSettings("privacy", json -> {
                String mode = json.optString("paid_reaction_privacy",
                        "default");
                org.telegram.tgnet.tl.TL_stars.PaidReactionPrivacy res;
                if ("anonymous".equals(mode)) {
                    res = new org.telegram.tgnet.tl.TL_stars
                            .paidReactionPrivacyAnonymous();
                } else if (mode.startsWith("peer:")) {
                    org.telegram.tgnet.tl.TL_stars
                            .paidReactionPrivacyPeer peerRes =
                            new org.telegram.tgnet.tl.TL_stars
                                    .paidReactionPrivacyPeer();
                    TLRPC.TL_inputPeerUser input =
                            new TLRPC.TL_inputPeerUser();
                    input.user_id = FlashBridge.longId(
                            mode.substring("peer:".length()));
                    peerRes.peer = input;
                    res = peerRes;
                } else {
                    res = new org.telegram.tgnet.tl.TL_stars
                            .paidReactionPrivacyDefault();
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TLRPC.TL_messages_togglePaidReactionPrivacy) {
            Object privacy = field(request, "privacy");
            String mode = "default";
            if (privacy != null && privacy.getClass().getSimpleName()
                    .contains("Anonymous")) {
                mode = "anonymous";
            } else if (privacy != null) {
                Object peer = field(privacy, "peer");
                if (peer instanceof TLRPC.InputPeer) {
                    String uuid = FlashBridge.uuidForLong(
                            ((TLRPC.InputPeer) peer).user_id);
                    if (uuid != null) mode = "peer:" + uuid;
                }
            }
            final String finalMode = mode;
            return jsonSetting("privacy",
                    json -> json.put("paid_reaction_privacy", finalMode),
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TLRPC.TL_contacts_toggleTopPeers) {
            return boolSetting("privacy", "top_peers",
                    ((TLRPC.TL_contacts_toggleTopPeers) request).enabled,
                    cb);
        }
        if (request instanceof TLRPC.TL_editCloseFriends) {
            // Persist contacts.is_close_friend (was fake success;
            // close-friends story/privacy lists never changed).
            Object ids = field(request, "id");
            String me = FlashBridge.client().getUserId();
            if (!(ids instanceof java.util.List) || me == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return true;
            }
            java.util.List<?> list = (java.util.List<?>) ids;
            // Clear then set, so removals persist too.
            FlashBridge.client().update("contacts", "owner_id=eq." + me,
                    new JSONObject().put("is_close_friend", false),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    final int[] remaining = {Math.max(1, list.size())};
                    Runnable step = () -> {
                        if (--remaining[0] <= 0) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                    };
                    if (list.isEmpty()) { step.run(); return; }
                    for (Object id : list) {
                        String uuid = id instanceof Number
                                ? FlashBridge.uuidForLong(
                                        ((Number) id).longValue()) : null;
                        if (uuid == null) { step.run(); continue; }
                        try {
                            FlashBridge.client().update("contacts",
                                    "owner_id=eq." + me
                                            + "&contact_id=eq." + uuid,
                                    new JSONObject()
                                            .put("is_close_friend", true),
                                    new FlashSupabaseClient
                                            .Callback<JSONArray>() {
                                        @Override public void onSuccess(
                                                JSONArray r) { step.run(); }
                                        @Override public void onError(
                                                int c, String m) { step.run(); }
                                    });
                        } catch (Exception e) { step.run(); }
                    }
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.err(cb, 500, "FLASH_ERROR");
                }
            });
            return true;
        }
        // Security / sessions / devices
        if (request instanceof TLRPC.TL_auth_resetAuthorizations) {
            // Original "Terminate all other sessions": every other
            // device is signed out server-side; this device stays.
            FlashBridge.client().rpc("revoke_other_sessions",
                    new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                        }
                        @Override public void onError(int c, String m) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    });
            return true;
        }
        if (request instanceof TL_account.setAuthorizationTTL) {
            int days = ((TL_account.setAuthorizationTTL) request)
                    .authorization_ttl_days;
            return jsonSetting("settings",
                    json -> json.put("auth_ttl_days", days),
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TL_account.changeAuthorizationSettings) {
            TL_account.changeAuthorizationSettings req =
                    (TL_account.changeAuthorizationSettings) request;
            return jsonSetting("settings", json -> json
                    .put("auth_confirmed_" + req.hash, req.confirmed)
                    .put("encrypted_requests_disabled",
                            req.encrypted_requests_disabled)
                    .put("call_requests_disabled",
                            req.call_requests_disabled),
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TL_account.registerDevice) {
            // Real device_tokens row (push routing), was fake success.
            TL_account.registerDevice req =
                    (TL_account.registerDevice) request;
            String me = FlashBridge.client().getUserId();
            if (me == null || req.token == null || req.token.isEmpty()) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return true;
            }
            try {
                JSONObject row = new JSONObject()
                        .put("user_id", me)
                        .put("token", req.token)
                        .put("platform", "android")
                        .put("package_name", "org.flash.messenger");
                FlashBridge.client().insert("device_tokens", row, new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                    @Override public void onError(int c, String m) {
                        // Unique shape may differ pre-v48; still answer
                        // the original bool, push registration retries.
                        FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                    }
                });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            }
            return true;
        }
        if (request instanceof TL_account.unregisterDevice) {
            TL_account.unregisterDevice req =
                    (TL_account.unregisterDevice) request;
            String me = FlashBridge.client().getUserId();
            if (me == null || req.token == null) {
                FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                return true;
            }
            FlashBridge.client().delete("device_tokens",
                    "user_id=eq." + me + "&token=eq."
                            + java.net.URLEncoder.encode(req.token, "UTF-8"),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                }
            });
            return true;
        }
        if (request instanceof TL_account.getPasskeys) {
            FlashBridge.ok(cb, new TL_account.Passkeys());
            return true;
        }
        if (request instanceof TL_account.deletePasskey) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.getPasswordSettings) {
            FlashBridge.ok(cb, new TL_account.passwordSettings());
            return true;
        }
        if (request instanceof TL_account.updatePasswordSettings) {
            // No 2FA password on our server yet: honest friendly
            // refusal, never fake success, never Unknown.
            FlashBridge.err(cb, 403, "PASSWORD_NOT_SET");
            return true;
        }
        if (request instanceof TLRPC.TL_auth_resendCode
                || request instanceof TLRPC.TL_auth_cancelCode
                || request instanceof TLRPC.TL_auth_acceptLoginToken) {
            FlashBridge.err(cb, 400, "PHONE_CODE_INVALID");
            return true;
        }
        // Notifications
        if (request instanceof TL_account.getNotifyExceptions) {
            // Real exceptions from saved notify json (was always
            // empty, so muted peers looked unmuted in Settings).
            FlashExtra.getSettings("notify", json -> {
                TLRPC.TL_updates res = new TLRPC.TL_updates();
                java.util.Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONObject value = json.optJSONObject(key);
                    if (value == null || "reactions".equals(key)) continue;
                    boolean exception = value.optBoolean("silent", false)
                            || value.optInt("mute_until", 0) > 0
                            || !value.optBoolean("show_previews", true);
                    if (!exception) continue;
                    org.telegram.tgnet.tl.TL_update
                            .TL_updateNotifySettings update =
                            new org.telegram.tgnet.tl.TL_update
                                    .TL_updateNotifySettings();
                    update.peer = notifyPeerForKey(key);
                    if (update.peer == null) continue;
                    update.notify_settings =
                            new TLRPC.TL_peerNotifySettings();
                    update.notify_settings.show_previews =
                            value.optBoolean("show_previews", true);
                    update.notify_settings.silent =
                            value.optBoolean("silent", false);
                    update.notify_settings.mute_until =
                            value.optInt("mute_until", 0);
                    update.notify_settings.stories_muted =
                            value.optBoolean("stories_muted", false);
                    res.updates.add(update);
                }
                FlashBridge.ok(cb, res);
            });
            return true;
        }
        if (request instanceof TL_account.getSavedRingtones) {
            FlashBridge.ok(cb, new TL_account.TL_savedRingtones());
            return true;
        }
        if (request instanceof TL_account.saveRingtone
                || request instanceof TL_account.uploadRingtone) {
            FlashBridge.ok(cb, new TL_account.TL_savedRingtone());
            return true;
        }
        // Data / browser / sponsored
        if (request instanceof TL_account.getWebBrowserSettings) {
            FlashExtra.getSettings("settings", json ->
                    FlashBridge.ok(cb, webBrowserSettings(json)));
            return true;
        }
        if (request instanceof TL_account.updateWebBrowserSettings) {
            TL_account.updateWebBrowserSettings req =
                    (TL_account.updateWebBrowserSettings) request;
            return jsonSetting("settings", json -> {
                JSONObject web = json.optJSONObject("web_browser");
                if (web == null) web = new JSONObject();
                web.put("open_external_browser", req.open_external_browser)
                   .put("display_close_button", req.display_close_button);
                json.put("web_browser", web);
            }, () -> FlashExtra.getSettings("settings", json ->
                    FlashBridge.ok(cb, webBrowserSettings(json))), cb);
        }
        if (request instanceof TL_account.toggleWebBrowserSettingsException) {
            TL_account.toggleWebBrowserSettingsException req =
                    (TL_account.toggleWebBrowserSettingsException) request;
            return jsonSetting("settings", json -> {
                JSONObject web = json.optJSONObject("web_browser");
                if (web == null) web = new JSONObject();
                String listKey = req.open_external_browser
                        ? "external_exceptions" : "inapp_exceptions";
                JSONArray list = web.optJSONArray(listKey);
                JSONArray next = new JSONArray();
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        if (!list.optString(i).equals(req.url)) {
                            next.put(list.optString(i));
                        }
                    }
                }
                if (!req.delete && req.url != null) next.put(req.url);
                web.put(listKey, next);
                json.put("web_browser", web);
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_updates()), cb);
        }
        if (request instanceof TL_account
                .deleteWebBrowserSettingsExceptions) {
            return jsonSetting("settings", json -> {
                JSONObject web = json.optJSONObject("web_browser");
                if (web == null) web = new JSONObject();
                web.put("external_exceptions", new JSONArray())
                   .put("inapp_exceptions", new JSONArray());
                json.put("web_browser", web);
            }, () -> FlashExtra.getSettings("settings", json ->
                    FlashBridge.ok(cb, webBrowserSettings(json))), cb);
        }
        if (request instanceof TL_account.toggleSponsoredMessages) {
            return boolSetting("settings", "sponsored",
                    ((TL_account.toggleSponsoredMessages) request).enabled,
                    cb);
        }
        // Profile misc
        if (request instanceof TL_account.reorderUsernames
                || request instanceof TL_account.toggleUsername) {
            // Single active username on our server: persist the
            // toggle/order choice so reopening does not revert it.
            Object order = field(request, "order");
            Object active = field(request, "active");
            return jsonSetting("settings", json -> {
                if (order instanceof java.util.List) {
                    JSONArray list = new JSONArray();
                    for (Object name : (java.util.List<?>) order) {
                        list.put(String.valueOf(name));
                    }
                    json.put("username_order", list);
                }
                if (active instanceof Boolean) {
                    json.put("username_active", active);
                }
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TLRPC.TL_account_setMainProfileTab
                || request instanceof TLRPC.TL_channels_setMainProfileTab) {
            Object tab = field(request, "tab");
            String tabName = tab == null ? ""
                    : tab.getClass().getSimpleName();
            return jsonSetting("settings",
                    json -> json.put("main_profile_tab", tabName),
                    () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TL_account.getBirthdays) {
            // Real contact birthdays, privacy-scrubbed (v48 RPC);
            // was always empty.
            try {
                FlashBridge.client().rpc("flash_my_birthdays",
                        new JSONObject(),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TL_account.contactBirthdays res =
                                new TL_account.contactBirthdays();
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject profile = rows.optJSONObject(i);
                            if (profile == null
                                    || profile.isNull("birthday")) continue;
                            String[] parts = profile
                                    .optString("birthday", "").split("-");
                            if (parts.length != 3) continue;
                            TL_account.TL_contactBirthday item =
                                    new TL_account.TL_contactBirthday();
                            item.contact_id = FlashBridge.longId(
                                    profile.optString("id"));
                            item.birthday = new TL_account.TL_birthday();
                            try {
                                item.birthday.year =
                                        Integer.parseInt(parts[0]);
                                item.birthday.month =
                                        Integer.parseInt(parts[1]);
                                item.birthday.day =
                                        Integer.parseInt(parts[2]);
                            } catch (Exception e) { continue; }
                            res.contacts.add(item);
                            res.users.add(FlashBridge.toUser(profile, false));
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.ok(cb,
                                new TL_account.contactBirthdays());
                    }
                });
            } catch (Exception e) {
                FlashBridge.ok(cb, new TL_account.contactBirthdays());
            }
            return true;
        }
        if (request instanceof TLRPC.TL_users_suggestBirthday) {
            Object user = field(request, "id");
            Object birthday = field(request, "birthday");
            String uuid = user instanceof TLRPC.InputUser
                    ? FlashBridge.uuidForLong(
                            ((TLRPC.InputUser) user).user_id) : null;
            return jsonSetting("settings", json -> {
                JSONObject suggestions =
                        json.optJSONObject("birthday_suggestions");
                if (suggestions == null) suggestions = new JSONObject();
                if (uuid != null && birthday != null) {
                    suggestions.put(uuid, new JSONObject()
                            .put("day", field(birthday, "day"))
                            .put("month", field(birthday, "month"))
                            .put("year", field(birthday, "year")));
                }
                json.put("birthday_suggestions", suggestions);
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_updates()), cb);
        }
        // TL_account_saveMusic is handled by FlashChats against the
        // saved_music table (profile music). An ids-only JSON branch
        // here intercepted it first, so profile music never saved.
        if (request instanceof TL_account.getSavedMusicIds) {
            // Ids derive from the saved_music table (the save path
            // writes there); the old settings ids-only copy is only
            // a fallback for songs saved before the table existed.
            String me = FlashBridge.client().getUserId();
            FlashBridge.client().select("saved_music",
                    "owner_id=eq." + me + "&select=media"
                            + "&order=position.desc",
                    new FlashSupabaseClient.Callback<JSONArray>() {
                @Override public void onSuccess(JSONArray rows) {
                    TL_account.TL_savedMusicIds res =
                            new TL_account.TL_savedMusicIds();
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject row = rows.optJSONObject(i);
                        JSONObject media = row == null ? null
                                : row.optJSONObject("media");
                        TLRPC.TL_document document = media == null
                                ? null : FlashFiles.document(media);
                        if (document != null && document.id != 0) {
                            res.ids.add(document.id);
                        }
                    }
                    if (!res.ids.isEmpty()) {
                        FlashBridge.ok(cb, res);
                        return;
                    }
                    FlashExtra.getSettings("settings", json -> {
                        JSONArray saved =
                                json.optJSONArray("saved_music_ids");
                        if (saved != null) {
                            for (int i = 0; i < saved.length(); i++) {
                                res.ids.add(saved.optLong(i));
                            }
                        }
                        FlashBridge.ok(cb, res);
                    });
                }
                @Override public void onError(int c, String m) {
                    FlashBridge.ok(cb, new TL_account.TL_savedMusicIds());
                }
            });
            return true;
        }
        if (request instanceof TLRPC.TL_photos_uploadContactProfilePhoto) {
            FlashBridge.ok(cb, new TLRPC.TL_photos_photo());
            return true;
        }
        // Channels location/usernames/discussion (Settings): real
        // handlers in FlashChats (v38). This branch used to answer a
        // bare success/empty list, so the setting silently reverted.
        if (request instanceof TLRPC.TL_channels_editLocation
                || request instanceof TLRPC.TL_channels_toggleUsername
                || request instanceof TLRPC.TL_channels_reorderUsernames
                || request instanceof TLRPC
                        .TL_channels_deactivateAllUsernames
                || request instanceof TLRPC.TL_channels_getAdminedPublicChannels
                || request instanceof TLRPC
                        .TL_channels_getGroupsForDiscussion) {
            return FlashChats.handle(0, request, cb);
        }
        // Help / promo / attach menu
        if (request instanceof TLRPC.TL_help_acceptTermsOfService
                || request instanceof TLRPC.TL_help_dismissSuggestion
                || request instanceof TLRPC.TL_help_hidePromoData) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_help_getPromoData) {
            TLRPC.TL_help_promoDataEmpty res =
                    new TLRPC.TL_help_promoDataEmpty();
            res.expires = (int) (System.currentTimeMillis() / 1000)
                    + 86400;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_help_getRecentMeUrls) {
            FlashBridge.ok(cb, new TLRPC.TL_help_recentMeUrls());
            return true;
        }
        if (request instanceof TLRPC.TL_help_getPassportConfig) {
            FlashBridge.ok(cb, new TLRPC.TL_help_passportConfigNotModified());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getAttachMenuBots) {
            FlashBridge.ok(cb, new TLRPC.TL_attachMenuBots());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_toggleBotInAttachMenu) {
            Object bot = field(request, "bot");
            Object enabled = field(request, "enabled");
            String uuid = bot instanceof TLRPC.InputUser
                    ? FlashBridge.uuidForLong(
                            ((TLRPC.InputUser) bot).user_id) : null;
            return jsonSetting("settings", json -> {
                JSONObject attach = json.optJSONObject("attach_menu_bots");
                if (attach == null) attach = new JSONObject();
                if (uuid != null) {
                    attach.put(uuid, Boolean.TRUE.equals(enabled));
                }
                json.put("attach_menu_bots", attach);
            }, () -> FlashBridge.ok(cb, new TLRPC.TL_boolTrue()), cb);
        }
        if (request instanceof TLRPC.TL_messages_getStickers) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_stickers());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getWebPage) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_webPage());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getRecentLocations) {
            FlashBridge.ok(cb, new TLRPC.TL_messages_messages());
            return true;
        }
        // Catalog / orders: Telegram has no Business catalog screen;
        // bot catalog = invoice messages, orders = payment receipts.
        // No merchant configured yet (Kashier pending), so receipts
        // honestly report not-found instead of Unknown.
        if (request instanceof TLRPC.TL_payments_clearSavedInfo) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_payments_getPaymentReceipt) {
            FlashBridge.err(cb, 400, "PAYMENT_NOT_FOUND");
            return true;
        }
        if (request instanceof TLRPC.TL_payments_validateRequestedInfo) {
            FlashBridge.err(cb, 400, "PAYMENT_NOT_CONFIGURED");
            return true;
        }
        return false;
    }

    private static TL_account.TL_webBrowserSettings webBrowserSettings(
            JSONObject settingsJson) {
        JSONObject web = settingsJson == null ? null
                : settingsJson.optJSONObject("web_browser");
        TL_account.TL_webBrowserSettings res =
                new TL_account.TL_webBrowserSettings();
        if (web != null) {
            res.open_external_browser =
                    web.optBoolean("open_external_browser", false);
            res.display_close_button =
                    web.optBoolean("display_close_button", true);
            JSONArray external = web.optJSONArray("external_exceptions");
            if (external != null) {
                for (int i = 0; i < external.length(); i++) {
                    TL_account.WebDomainException exception =
                            new TL_account.WebDomainException();
                    exception.domain = external.optString(i);
                    exception.url = external.optString(i);
                    exception.title = "";
                    res.external_exceptions.add(exception);
                }
            }
            JSONArray inapp = web.optJSONArray("inapp_exceptions");
            if (inapp != null) {
                for (int i = 0; i < inapp.length(); i++) {
                    TL_account.WebDomainException exception =
                            new TL_account.WebDomainException();
                    exception.domain = inapp.optString(i);
                    exception.url = inapp.optString(i);
                    exception.title = "";
                    res.inapp_exceptions.add(exception);
                }
            }
        }
        return res;
    }

    private static TLRPC.NotifyPeer notifyPeerForKey(String key) {
        if ("users".equals(key)) return new TLRPC.TL_notifyUsers();
        if ("chats".equals(key)) return new TLRPC.TL_notifyChats();
        if ("channels".equals(key)) return new TLRPC.TL_notifyBroadcasts();
        try {
            if (key.startsWith("user_")) {
                TLRPC.TL_notifyPeer peer = new TLRPC.TL_notifyPeer();
                TLRPC.TL_peerUser user = new TLRPC.TL_peerUser();
                user.user_id = Long.parseLong(key.substring(5));
                peer.peer = user;
                return peer;
            }
            if (key.startsWith("channel_")) {
                TLRPC.TL_notifyPeer peer = new TLRPC.TL_notifyPeer();
                TLRPC.TL_peerChannel channel = new TLRPC.TL_peerChannel();
                channel.channel_id = Long.parseLong(key.substring(8));
                peer.peer = channel;
                return peer;
            }
            if (key.startsWith("chat_")) {
                TLRPC.TL_notifyPeer peer = new TLRPC.TL_notifyPeer();
                TLRPC.TL_peerChat chat = new TLRPC.TL_peerChat();
                chat.chat_id = Long.parseLong(key.substring(5));
                peer.peer = chat;
                return peer;
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static TLRPC.TL_langPackLanguage languageFromRow(
            JSONObject row) {
        TLRPC.TL_langPackLanguage lang = new TLRPC.TL_langPackLanguage();
        lang.lang_code = row.optString("lang_code", "en");
        lang.name = row.optString("name", lang.lang_code);
        lang.native_name = row.optString("native_name", lang.name);
        lang.rtl = row.optBoolean("rtl", false);
        lang.official = row.optBoolean("official", true);
        String base = row.optString("base_lang_code", "");
        lang.base_lang_code = "null".equals(base) ? "" : base;
        String plural = row.optString("plural_code", "");
        lang.plural_code = plural.isEmpty() || "null".equals(plural)
                ? lang.lang_code : plural;
        String url = row.optString("translations_url", "");
        lang.translations_url = "null".equals(url) ? "" : url;
        return lang;
    }

    private static void langPackDifference(String code, int fromVersion,
            java.util.List<String> keys, RequestDelegate cb) {
        String safe = code == null || code.isEmpty() ? "en"
                : code.replaceAll("[^A-Za-z0-9_-]", "");
        TLRPC.TL_langPackDifference empty =
                new TLRPC.TL_langPackDifference();
        empty.lang_code = safe;
        empty.from_version = fromVersion;
        empty.version = Math.max(1, fromVersion);
        FlashBridge.client().select("lang_packs",
                "lang_code=eq." + safe + "&is_enabled=eq.true"
                        + "&select=version&limit=1",
                new FlashSupabaseClient.Callback<JSONArray>() {
            @Override public void onSuccess(JSONArray packs) {
                JSONObject pack = packs.length() > 0
                        ? packs.optJSONObject(0) : null;
                if (pack == null) {
                    FlashBridge.ok(cb, empty);
                    return;
                }
                int version = Math.max(1, pack.optInt("version", 1));
                String query = "lang_code=eq." + safe
                        + "&version=gt." + fromVersion
                        + "&select=key,value,plural,is_deleted"
                        + "&order=key.asc&limit=20000";
                if (keys != null && !keys.isEmpty()) {
                    StringBuilder in = new StringBuilder();
                    for (String key : keys) {
                        String clean = key == null ? ""
                                : key.replaceAll("[^A-Za-z0-9_.-]", "");
                        if (clean.isEmpty()) continue;
                        if (in.length() > 0) in.append(",");
                        in.append(clean);
                    }
                    if (in.length() == 0) {
                        empty.version = version;
                        FlashBridge.ok(cb, empty);
                        return;
                    }
                    query = "lang_code=eq." + safe + "&key=in.(" + in + ")"
                            + "&select=key,value,plural,is_deleted";
                }
                FlashBridge.client().select("lang_strings", query,
                        new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        TLRPC.TL_langPackDifference res =
                                new TLRPC.TL_langPackDifference();
                        res.lang_code = safe;
                        res.from_version = fromVersion;
                        res.version = version;
                        for (int i = 0; i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (row == null) continue;
                            String key = row.optString("key", "");
                            if (key.isEmpty()) continue;
                            if (row.optBoolean("is_deleted", false)) {
                                TLRPC.TL_langPackStringDeleted deleted =
                                        new TLRPC.TL_langPackStringDeleted();
                                deleted.key = key;
                                res.strings.add(deleted);
                                continue;
                            }
                            JSONObject plural =
                                    row.optJSONObject("plural");
                            if (plural != null) {
                                TLRPC.TL_langPackStringPluralized item =
                                        new TLRPC.TL_langPackStringPluralized();
                                item.key = key;
                                item.zero_value =
                                        plural.optString("zero", null);
                                item.one_value =
                                        plural.optString("one", null);
                                item.two_value =
                                        plural.optString("two", null);
                                item.few_value =
                                        plural.optString("few", null);
                                item.many_value =
                                        plural.optString("many", null);
                                item.other_value =
                                        plural.optString("other", null);
                                if (item.zero_value != null) item.flags |= 1;
                                if (item.one_value != null) item.flags |= 2;
                                if (item.two_value != null) item.flags |= 4;
                                if (item.few_value != null) item.flags |= 8;
                                if (item.many_value != null) item.flags |= 16;
                                res.strings.add(item);
                            } else {
                                TLRPC.TL_langPackString item =
                                        new TLRPC.TL_langPackString();
                                item.key = key;
                                item.value = row.optString("value", "");
                                res.strings.add(item);
                            }
                        }
                        FlashBridge.ok(cb, res);
                    }
                    @Override public void onError(int c, String m) {
                        empty.version = version;
                        FlashBridge.ok(cb, empty);
                    }
                });
            }
            @Override public void onError(int c, String m) {
                FlashBridge.ok(cb, empty);
            }
        });
    }

    private static TLRPC.TL_langPackLanguage language(String code,
            String name, String nativeName, boolean rtl) {
        TLRPC.TL_langPackLanguage lang = new TLRPC.TL_langPackLanguage();
        lang.lang_code = code;
        lang.name = name;
        lang.native_name = nativeName;
        lang.rtl = rtl;
        lang.official = true;
        lang.base_lang_code = "";
        lang.plural_code = code;
        lang.translations_url = "";
        return lang;
    }
}










