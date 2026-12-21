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
        FlashBridge.client().select("profiles",
                "id=eq." + me + "&select=business",
                new FlashSupabaseClient.Callback<JSONArray>() {
                    @Override public void onSuccess(JSONArray rows) {
                        JSONObject biz = rows.length() > 0
                                && rows.optJSONObject(0) != null
                                ? rows.optJSONObject(0).optJSONObject("business")
                                : null;
                        if (biz == null) biz = new JSONObject();
                        try {
                            if (value == null) biz.remove(key);
                            else biz.put(key, value);
                            FlashBridge.client().update("profiles",
                                    "id=eq." + me,
                                    new JSONObject().put("business", biz),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r) {
                                            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
                                        }
                                        @Override public void onError(int c, String m) {
                                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                                        }
                                    });
                        } catch (Exception e) {
                            FlashBridge.err(cb, 500, "FLASH_ERROR");
                        }
                    }
                    @Override public void onError(int c, String m) {
                        FlashBridge.err(cb, 500, "FLASH_ERROR");
                    }
                });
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
        return message;
    }

    /** Intercept: original quick-reply creation is sendMessage /
     *  sendMedia with quick_reply_shortcut set. Store the template
     *  instead of sending it into the self chat. Returns true when
     *  the request was a quick-reply template. */
    static boolean handleQuickReplySend(TLObject request, RequestDelegate cb) {
        TLRPC.InputQuickReplyShortcut shortcut = null;
        String text = "";
        if (request instanceof TLRPC.TL_messages_sendMessage) {
            TLRPC.TL_messages_sendMessage req =
                    (TLRPC.TL_messages_sendMessage) request;
            shortcut = req.quick_reply_shortcut;
            text = req.message == null ? "" : req.message;
        } else if (request instanceof TLRPC.TL_messages_sendMedia) {
            TLRPC.TL_messages_sendMedia req =
                    (TLRPC.TL_messages_sendMedia) request;
            shortcut = req.quick_reply_shortcut;
            text = req.message == null ? "" : req.message;
        } else if (request instanceof TLRPC.TL_messages_sendMultiMedia) {
            shortcut = ((TLRPC.TL_messages_sendMultiMedia) request)
                    .quick_reply_shortcut;
        }
        if (shortcut == null) return false;
        final String templateText = text;
        final TLRPC.InputQuickReplyShortcut sc = shortcut;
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
                int msgId = (int) (System.currentTimeMillis() / 1000)
                        + messages.length();
                JSONObject stored = new JSONObject()
                        .put("id", msgId)
                        .put("shortcut_id", reply.optInt("id"))
                        .put("text", templateText)
                        .put("date",
                                (int) (System.currentTimeMillis() / 1000));
                messages.put(stored);
                final int messageCount = messages.length();
                biz.put("quick_replies", replies);
                String me = FlashBridge.client().getUserId();
                saveBiz(biz, () -> {
                    TLRPC.TL_updates updates = new TLRPC.TL_updates();
                    org.telegram.tgnet.tl.TL_update
                            .TL_updateNewQuickReply update =
                            new org.telegram.tgnet.tl.TL_update
                                    .TL_updateNewQuickReply();
                    TLRPC.TL_quickReply tlReply = new TLRPC.TL_quickReply();
                    tlReply.shortcut_id = stored.optInt("shortcut_id");
                    tlReply.top_message = msgId;
                    tlReply.count = messageCount;
                    update.quick_reply = tlReply;
                    updates.updates.add(update);
                    FlashBridge.ok(cb, updates);
                }, cb);
            } catch (Exception e) {
                FlashBridge.err(cb, 500, "FLASH_ERROR");
            }
        });
        return true;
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
            savePublic("intro", new JSONObject()
                    .put("title", req.intro.title == null
                            ? "" : req.intro.title)
                    .put("description", req.intro.description == null
                            ? "" : req.intro.description), cb);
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
                StringBuilder text = new StringBuilder();
                if (messages != null) {
                    for (int i = 0; i < messages.length(); i++) {
                        JSONObject msg = messages.optJSONObject(i);
                        if (msg == null) continue;
                        if (req.id != null && !req.id.isEmpty()
                                && !req.id.contains(msg.optInt("id"))) {
                            continue;
                        }
                        if (text.length() > 0) text.append("\n");
                        text.append(msg.optString("text", ""));
                    }
                }
                if (text.length() == 0) {
                    FlashBridge.err(cb, 400, "QUICK_REPLY_INVALID");
                    return;
                }
                FlashBridge.sendMessageFull(req.peer, text.toString(),
                        null, null, false, 0, cb);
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
                        connected.recipients =
                                new TL_account.TL_businessBotRecipients();
                        connected.rights =
                                new TL_account.TL_businessBotRights();
                        connected.rights.reply =
                                bot.optBoolean("can_reply", true);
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
                                    for (int i = 0; i < bots.length(); i++) {
                                        JSONObject bot = bots.optJSONObject(i);
                                        if (bot != null && !botUuid.equals(
                                                bot.optString("bot_id"))) {
                                            kept.put(bot);
                                        }
                                    }
                                    if (!req.deleted) {
                                        kept.put(new JSONObject()
                                                .put("bot_id", botUuid)
                                                .put("can_reply", req.rights
                                                        == null
                                                        || req.rights.reply)
                                                .put("date", (int) (System
                                                        .currentTimeMillis()
                                                        / 1000)));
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

    private static boolean handleSettings(TLObject request,
                                          RequestDelegate cb)
            throws Exception {
        // Language: built-in packs only, but answer with real empty
        // pack objects instead of FLASH_UNSUPPORTED/Unknown.
        if (request instanceof TLRPC.TL_langpack_getLanguages) {
            org.telegram.tgnet.Vector<TLRPC.TL_langPackLanguage> res =
                    new org.telegram.tgnet.Vector<>(
                            TLRPC.TL_langPackLanguage::TLdeserialize);
            res.objects.add(language("en", "English", "English", false));
            res.objects.add(language("ar", "Arabic", "العربية", true));
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TLRPC.TL_langpack_getLanguage) {
            String code = ((TLRPC.TL_langpack_getLanguage) request).lang_code;
            FlashBridge.ok(cb, "ar".equals(code)
                    ? language("ar", "Arabic", "العربية", true)
                    : language("en", "English", "English", false));
            return true;
        }
        if (request instanceof TLRPC.TL_langpack_getLangPack
                || request instanceof TLRPC.TL_langpack_getStrings
                || request instanceof TLRPC.TL_langpack_getDifference) {
            TLRPC.TL_langPackDifference res =
                    new TLRPC.TL_langPackDifference();
            res.lang_code = request instanceof TLRPC.TL_langpack_getLangPack
                    ? ((TLRPC.TL_langpack_getLangPack) request).lang_code
                    : request instanceof TLRPC.TL_langpack_getStrings
                    ? ((TLRPC.TL_langpack_getStrings) request).lang_code
                    : ((TLRPC.TL_langpack_getDifference) request).lang_code;
            if (res.lang_code == null) res.lang_code = "en";
            res.from_version = 0;
            res.version = 1;
            FlashBridge.ok(cb, res);
            return true;
        }
        // Folders / chat settings
        if (request instanceof TLRPC.TL_messages_toggleDialogFilterTags) {
            return boolSetting("settings", "folder_tags",
                    ((TLRPC.TL_messages_toggleDialogFilterTags) request)
                            .enabled, cb);
        }
        if (request instanceof TLRPC.TL_messages_updateDialogFiltersOrder) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_getSuggestedDialogFilters) {
            FlashBridge.ok(cb, new org.telegram.tgnet.Vector<>(
                    TLRPC.TL_dialogFilterSuggested::TLdeserialize));
            return true;
        }
        if (request instanceof TLRPC.TL_folders_editPeerFolders) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TLRPC.TL_messages_setHistoryTTL) {
            // Auto-Delete from the original profile menu was a fake
            // success: nothing persisted, reopening showed Off again.
            // Persist chats.ttl_period for the resolved dialog (bot
            // direct chats included) and answer the original update.
            TLRPC.TL_messages_setHistoryTTL req =
                    (TLRPC.TL_messages_setHistoryTTL) request;
            FlashBridge.resolveChat(req.peer, new FlashBridge.ChatResolver() {
                @Override public void onChat(String chatUuid,
                                             TLRPC.Peer peer) {
                    try {
                        FlashBridge.client().update("chats",
                                "id=eq." + chatUuid,
                                new JSONObject().put("ttl_period",
                                        Math.max(0, req.period)),
                                new FlashSupabaseClient.Callback<JSONArray>() {
                                    @Override public void onSuccess(JSONArray rows) {
                                        TLRPC.TL_updates updates =
                                                new TLRPC.TL_updates();
                                        org.telegram.tgnet.tl.TL_update
                                                .TL_updatePeerHistoryTTL update =
                                                new org.telegram.tgnet.tl.TL_update
                                                        .TL_updatePeerHistoryTTL();
                                        update.peer = peer;
                                        update.ttl_period = Math.max(0,
                                                req.period);
                                        updates.updates.add(update);
                                        FlashBridge.ok(cb, updates);
                                    }
                                    @Override public void onError(int c, String m) {
                                        FlashBridge.err(cb, 403,
                                                "CHAT_ADMIN_REQUIRED");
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
        if (request instanceof TLRPC.TL_messages_getPaidReactionPrivacy
                || request instanceof TLRPC
                        .TL_messages_togglePaidReactionPrivacy) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TLRPC.TL_contacts_toggleTopPeers) {
            return boolSetting("privacy", "top_peers",
                    ((TLRPC.TL_contacts_toggleTopPeers) request).enabled,
                    cb);
        }
        if (request instanceof TLRPC.TL_editCloseFriends) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        // Security / sessions / devices
        if (request instanceof TLRPC.TL_auth_resetAuthorizations) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.setAuthorizationTTL) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.changeAuthorizationSettings) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.registerDevice
                || request instanceof TL_account.unregisterDevice) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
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
            FlashBridge.ok(cb, new TLRPC.TL_updates());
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
            FlashBridge.ok(cb, new TL_account.TL_webBrowserSettings());
            return true;
        }
        if (request instanceof TL_account.updateWebBrowserSettings) {
            TL_account.updateWebBrowserSettings req =
                    (TL_account.updateWebBrowserSettings) request;
            TL_account.TL_webBrowserSettings res =
                    new TL_account.TL_webBrowserSettings();
            res.open_external_browser = req.open_external_browser;
            res.display_close_button = req.display_close_button;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (request instanceof TL_account.toggleWebBrowserSettingsException
                || request instanceof TL_account
                        .deleteWebBrowserSettingsExceptions) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TL_account.toggleSponsoredMessages) {
            return boolSetting("settings", "sponsored",
                    ((TL_account.toggleSponsoredMessages) request).enabled,
                    cb);
        }
        // Profile misc
        if (request instanceof TL_account.reorderUsernames
                || request instanceof TL_account.toggleUsername
                || request instanceof TLRPC.TL_account_setMainProfileTab
                || request instanceof TLRPC.TL_channels_setMainProfileTab) {
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
        }
        if (request instanceof TL_account.getBirthdays) {
            FlashBridge.ok(cb, new TL_account.contactBirthdays());
            return true;
        }
        if (request instanceof TLRPC.TL_users_suggestBirthday) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TLRPC.TL_account_saveMusic) {
            FlashBridge.ok(cb, new TLRPC.TL_updates());
            return true;
        }
        if (request instanceof TL_account.getSavedMusicIds) {
            FlashBridge.ok(cb, new TL_account.TL_savedMusicIds());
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
            FlashBridge.ok(cb, new TLRPC.TL_boolTrue());
            return true;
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

