package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_stats;
import org.telegram.tgnet.tl.TL_stories;

import java.util.ArrayList;
import java.util.List;

/**
 * Channel/group Boost on our server (v64 chat_boosts), original
 * screens only: premium.getMyBoosts / getBoostsStatus / applyBoost /
 * getBoostsList previously fell through to silent FLASH_UNSUPPORTED,
 * so BoostsActivity, the boost sheet, reassign sheet and the
 * subscribers/boosters list never loaded. Premium gating, slots,
 * transfer cooldown and expiry are enforced server-side
 * (flash_apply_boost); level/story/emoji-status/reaction unlocks come
 * from flash_boost_level. Realtime: chat_boosts is in the
 * supabase_realtime publication, FlashRealtime reloads dialogs/full
 * on change so a second account sees the new level.
 */
public final class FlashBoosts {
    private FlashBoosts() {}

    public static boolean handle(Object object, RequestDelegate cb) {
        try {
            if (object instanceof TL_stories.TL_premium_getMyBoosts) {
                myBoosts(cb);
            } else if (object instanceof TL_stories.TL_premium_getBoostsStatus) {
                status(((TL_stories.TL_premium_getBoostsStatus) object).peer, cb);
            } else if (object instanceof TL_stories.TL_premium_applyBoost) {
                TL_stories.TL_premium_applyBoost req =
                        (TL_stories.TL_premium_applyBoost) object;
                apply(req.peer, req.slots, cb);
            } else if (object instanceof TL_stories.TL_premium_getBoostsList) {
                TL_stories.TL_premium_getBoostsList req =
                        (TL_stories.TL_premium_getBoostsList) object;
                list(req, cb);
            } else {
                return false;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
        return true;
    }

    private static String chatUuid(TLRPC.InputPeer peer) {
        if (peer instanceof TLRPC.TL_inputPeerChannel) {
            return FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerChannel) peer).channel_id);
        }
        if (peer instanceof TLRPC.TL_inputPeerChat) {
            return FlashBridge.uuidForLong(
                    ((TLRPC.TL_inputPeerChat) peer).chat_id);
        }
        return null;
    }

    private interface JsonCallback { void run(JSONObject row); }

    private static void rpc(String fn, JSONObject args, RequestDelegate cb,
                            JsonCallback done) {
        try {
            FlashBridge.client().rpc(fn, args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject row = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (row == null) {
                                FlashBridge.errSilent(cb, "FLASH_ERROR");
                                return;
                            }
                            done.run(row);
                        }
                        @Override public void onError(int code, String msg) {
                            String m = msg == null ? "" : msg;
                            // Original error texts the boost screens
                            // already render (Premium upsell, flood
                            // wait, empty slots).
                            if (m.contains("PREMIUM_REQUIRED")) {
                                FlashBridge.err(cb, 403, "PREMIUM_REQUIRED");
                            } else if (m.contains("BOOST_COOLDOWN")) {
                                FlashBridge.err(cb, 420, "FLOOD_WAIT_3600");
                            } else if (m.contains("BOOSTS_EMPTY")) {
                                FlashBridge.err(cb, 400, "BOOSTS_EMPTY");
                            } else if (m.contains("PEER_ID_INVALID")) {
                                FlashBridge.err(cb, 400, "PEER_ID_INVALID");
                            } else {
                                FlashBridge.errSilent(cb, "FLASH_ERROR");
                            }
                        }
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static TL_stories.TL_premium_myBoosts toMyBoosts(JSONObject row) {
        TL_stories.TL_premium_myBoosts res =
                new TL_stories.TL_premium_myBoosts();
        JSONArray boosts = row.optJSONArray("my_boosts");
        if (boosts == null) return res;
        for (int i = 0; i < boosts.length(); i++) {
            JSONObject b = boosts.optJSONObject(i);
            if (b == null) continue;
            TL_stories.TL_myBoost boost = new TL_stories.TL_myBoost();
            boost.slot = b.optInt("slot", i + 1);
            String chatId = FlashBridge.cleanText(b.optString("chat_id", null));
            if (chatId != null) {
                boost.flags |= 1;
                TLRPC.TL_peerChannel peer = new TLRPC.TL_peerChannel();
                peer.channel_id = FlashBridge.longId(chatId);
                boost.peer = peer;
                JSONObject chat = new JSONObject();
                try {
                    chat.put("id", chatId);
                    chat.put("type", b.optString("chat_type", "channel"));
                    chat.put("title", b.optString("title", ""));
                    chat.put("username", b.optString("username", ""));
                    chat.put("avatar_url", b.optString("avatar_url", ""));
                } catch (Exception ignored) {}
                res.chats.add(FlashBridge.toChat(chat, 0));
            }
            boost.date = (int) b.optLong("date", 0);
            boost.expires = (int) b.optLong("expires", 0);
            long cooldown = b.optLong("cooldown_until_date", 0);
            if (cooldown > 0) {
                boost.flags |= 2;
                boost.cooldown_until_date = (int) cooldown;
            }
            res.my_boosts.add(boost);
        }
        return res;
    }

    private static void myBoosts(RequestDelegate cb) {
        rpc("flash_my_boosts", new JSONObject(), cb,
                row -> FlashBridge.ok(cb, toMyBoosts(row)));
    }

    private static void status(TLRPC.InputPeer peer, RequestDelegate cb) {
        String chatId = chatUuid(peer);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            rpc("flash_boost_status",
                    new JSONObject().put("p_chat", chatId), cb, row -> {
                        TL_stories.TL_premium_boostsStatus res =
                                new TL_stories.TL_premium_boostsStatus();
                        res.level = row.optInt("level", 0);
                        res.current_level_boosts =
                                row.optInt("current_level_boosts", 0);
                        res.boosts = row.optInt("boosts", 0);
                        res.gift_boosts = row.optInt("gift_boosts", 0);
                        if (res.gift_boosts > 0) res.flags |= 16;
                        res.next_level_boosts =
                                row.optInt("next_level_boosts", 0);
                        res.my_boost = row.optBoolean("my_boost", false);
                        if (res.my_boost) res.flags |= 4;
                        String url = FlashBridge.cleanText(
                                row.optString("boost_url", null));
                        res.boost_url = url != null ? url
                                : FlashBridge.profileLinkBase() + "boost/";
                        // flag1 = next_level_boosts present (0 at max
                        // level, original isMaxLvl check), flag2 =
                        // premium_audience, flag4 = my_boost+slots,
                        // flag8 = prepaid_giveaways (none), flag16 =
                        // gift_boosts.
                        res.flags |= 1;
                        JSONObject audience =
                                row.optJSONObject("premium_audience");
                        if (audience != null) {
                            TL_stats.TL_statsPercentValue value =
                                    new TL_stats.TL_statsPercentValue();
                            value.part = audience.optDouble("part", 0);
                            value.total = audience.optDouble("total", 0);
                            res.premium_audience = value;
                            res.flags |= 2;
                        }
                        JSONArray slots = row.optJSONArray("my_boost_slots");
                        if (slots != null && slots.length() > 0) {
                            res.my_boost = true;
                            res.flags |= 4;
                            for (int i = 0; i < slots.length(); i++) {
                                res.my_boost_slots.add(slots.optInt(i));
                            }
                        }
                        FlashBridge.ok(cb, res);
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void apply(TLRPC.InputPeer peer, List<Integer> slots,
                              RequestDelegate cb) {
        String chatId = chatUuid(peer);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        try {
            JSONArray arr = new JSONArray();
            if (slots != null) {
                for (Integer slot : slots) {
                    if (slot != null) arr.put(slot.intValue());
                }
            }
            rpc("flash_apply_boost", new JSONObject()
                    .put("p_chat", chatId).put("p_slots", arr), cb,
                    row -> {
                        FlashBridge.ok(cb, toMyBoosts(row));
                        // Level/unlocks changed: refresh full + dialogs
                        // so story/emoji/reaction slots update here;
                        // other accounts get it via realtime.
                        FlashBridge.loadDialogs(null);
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }

    private static void list(TL_stories.TL_premium_getBoostsList req,
                             RequestDelegate cb) {
        String chatId = chatUuid(req.peer);
        if (chatId == null) {
            FlashBridge.err(cb, 400, "PEER_ID_INVALID");
            return;
        }
        int offset = 0;
        try {
            if (req.offset != null && !req.offset.isEmpty()) {
                offset = Integer.parseInt(req.offset);
            }
        } catch (Exception ignored) {}
        try {
            rpc("flash_boosts_list", new JSONObject()
                    .put("p_chat", chatId).put("p_offset", offset)
                    .put("p_limit", req.limit > 0 ? req.limit : 50)
                    .put("p_gifts", req.gifts), cb, row -> {
                        TL_stories.TL_premium_boostsList res =
                                new TL_stories.TL_premium_boostsList();
                        res.count = row.optInt("count", 0);
                        String next = FlashBridge.cleanText(
                                row.optString("next_offset", null));
                        if (next != null) {
                            res.flags |= 1;
                            res.next_offset = next;
                        }
                        JSONArray boosts = row.optJSONArray("boosts");
                        ArrayList<String> userIds = new ArrayList<>();
                        if (boosts != null) {
                            for (int i = 0; i < boosts.length(); i++) {
                                JSONObject b = boosts.optJSONObject(i);
                                if (b == null) continue;
                                TL_stories.TL_boost boost =
                                        new TL_stories.TL_boost();
                                boost.id = b.optString("id", "");
                                String source = b.optString("source", "");
                                boost.gift = "gift".equals(source)
                                        || "stars".equals(source);
                                if (boost.gift) boost.flags |= 2;
                                boost.giveaway = "giveaway".equals(source);
                                if (boost.giveaway) boost.flags |= 4;
                                String userId = FlashBridge.cleanText(
                                        b.optString("user_id", null));
                                if (userId != null) {
                                    boost.flags |= 1;
                                    boost.user_id =
                                            FlashBridge.longId(userId);
                                    userIds.add(userId);
                                }
                                boost.date = (int) b.optLong("date", 0);
                                boost.expires = (int) b.optLong("expires", 0);
                                String slug = FlashBridge.cleanText(
                                        b.optString("gift_slug", null));
                                if (slug != null) {
                                    boost.flags |= 16;
                                    boost.used_gift_slug = slug;
                                }
                                boost.multiplier =
                                        b.optInt("multiplier", 1);
                                boost.stars = b.optLong("stars", 0);
                                res.boosts.add(boost);
                            }
                        }
                        FlashBridge.loadProfiles(userIds, users -> {
                            res.users.addAll(users);
                            FlashBridge.ok(cb, res);
                        });
                    });
        } catch (Exception e) {
            FlashBridge.errSilent(cb, "FLASH_ERROR");
        }
    }
}
