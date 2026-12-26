package org.telegram.messenger.flash;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.Person;
import androidx.core.app.RemoteInput;

import com.google.firebase.messaging.FirebaseMessaging;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;

import java.util.Map;

/**
 * FCM token registration + killed-app push display for Naruto's own
 * Supabase server.
 *
 * Registration: device_tokens (RLS: own rows only), from the original
 * GcmPushListenerService.onNewToken and after login.
 *
 * Display: our server sends DATA-ONLY high-priority FCM messages with
 * flash_type=message|call (see edge-functions/push-send). The original
 * service hands those to handlePush() here, which posts a notification
 * with the original small icon and the original open-chat intent
 * (action "com.tmessages.openchat" + userId/chatId extras, exactly what
 * LaunchActivity already handles). No new screens. Reply reuses the
 * original WearReplyReceiver; Mark-as-read / Mute run through
 * FlashNotificationReceiver against our server. Notifications group
 * per chat (MessagingStyle, last messages kept) with a summary,
 * clear when the chat is read, and dedupe against realtime delivery
 * so push + socket never double-notify the same message.
 *
 * Push SENDING is server-side only (Firebase service-account key in
 * Supabase Edge Function secrets, entered securely by Naruto, never in
 * the app or chat). Until that key exists push-send returns
 * not_configured and no notification is sent; nothing here pretends
 * otherwise.
 */
public final class FlashPush {
    private FlashPush() {}

    private static final String CHANNEL_MESSAGES = "flash_messages";
    private static final String CHANNEL_CALLS = "flash_calls";

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext
                .getSharedPreferences("flash_push", Context.MODE_PRIVATE);
    }

    /** Called from GcmPushListenerService.onNewToken (original service). */
    public static void onNewToken(String token) {
        if (token == null || token.isEmpty()) return;
        prefs().edit().putString("fcm_token", token).apply();
        register(token);
    }

    /** Called after login: fetch current token and register it. */
    public static void registerCurrent() {
        try {
            FirebaseMessaging.getInstance().getToken().addOnCompleteListener(task -> {
                if (task.isSuccessful() && task.getResult() != null) {
                    onNewToken(task.getResult());
                } else {
                    String saved = prefs().getString("fcm_token", null);
                    if (saved != null) register(saved);
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Called on sign-out so a shared device stops receiving this account. */
    public static void unregisterCurrent() {
        // Logout of one account removes only THAT account's token
        // row; other accounts on this device keep receiving push.
        String token = prefs().getString("fcm_token", null);
        if (token == null) return;
        FlashSupabaseClient client = FlashBridge.client();
        if (!client.isLoggedIn() || client.getUserId() == null) return;
        try {
            client.delete("device_tokens",
                    "token=eq." + java.net.URLEncoder.encode(token, "UTF-8")
                            + "&user_id=eq." + client.getUserId(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {}
                        @Override public void onError(int c, String m) {}
                    });
        } catch (Exception ignored) {}
    }

    private static void register(String token) {
        // Multi-account: the same FCM token is registered for EVERY
        // signed-in account on this device (server keeps one row per
        // user+token), so push reaches background accounts too and
        // adding an account never steals the first one's push.
        for (int a = 0; a < FlashSupabaseClient.MAX_ACCOUNTS; a++) {
            final int slot = a;
            FlashSupabaseClient.withAccount(slot,
                    () -> registerForAccount(token, slot));
        }
    }

    private static void registerForAccount(String token, int account) {
        FlashSupabaseClient client = FlashSupabaseClient.get(
                ApplicationLoader.applicationContext, account);
        if (!client.isLoggedIn()) return; // registered after login instead
        try {
            JSONObject row = new JSONObject()
                    .put("user_id", client.getUserId())
                    .put("token", token)
                    .put("platform", "android")
                    .put("package_name",
                            ApplicationLoader.applicationContext.getPackageName())
                    .put("device_key_hash", FlashSessions.deviceKeyHash());
            client.insert("device_tokens", row,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FileLog.d("FlashPush token registered");
                        }
                        @Override public void onError(int code, String msg) {
                            // Token already known: refresh owner/package.
                            // RLS only lets the current owner update, so a
                            // token left by a previous account on this
                            // device is reclaimed via the RPC below.
                            reclaim(token, account);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void reclaim(String token, int account) {
        FlashSupabaseClient client = FlashSupabaseClient.get(
                ApplicationLoader.applicationContext, account);
        try {
            JSONObject args = new JSONObject()
                    .put("p_token", token)
                    .put("p_package", ApplicationLoader.applicationContext
                            .getPackageName())
                    .put("p_device_key_hash", FlashSessions.deviceKeyHash());
            client.rpc("claim_device_token", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray r) {
                            FileLog.d("FlashPush token claimed");
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.d("FlashPush token claim failed: " + c);
                        }
                    });
        } catch (Exception ignored) {}
    }

    // ---------- requesting a push (sender side) ----------

    /** After a message is stored, ask the server to push other members. */
    public static void requestMessagePush(String messageId) {
        if (messageId == null || messageId.isEmpty()) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "message")
                    .put("message_id", messageId));
        } catch (Exception ignored) {}
    }

    /** After a secret-chat invite/message, ask the server to push
     *  the other participant. Payload is generic by design (original
     *  secret push): sender name + "You have a new message", never
     *  content, which the server cannot read anyway. */
    public static void requestSecretPush(long secretChatId) {
        if (secretChatId <= 0) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "secret")
                    .put("secret_chat_id", secretChatId));
        } catch (Exception ignored) {}
    }

    /** New-login alert: ask the server to push the account's OTHER
     *  devices (the official-chat warning itself is already stored
     *  and arrives by realtime; this covers the killed-app case).
     *  The server verifies the alert message and excludes this
     *  install's tokens, so the new device does not warn itself. */
    public static void requestLoginAlertPush(String messageId) {
        if (messageId == null || messageId.isEmpty()) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "login_alert")
                    .put("message_id", messageId));
        } catch (Exception ignored) {}
    }

    /** When starting a 1:1 call, ask the server to ring the callee. */
    public static void requestCallPush(String toUserId, boolean video) {
        if (toUserId == null || toUserId.isEmpty()) return;
        try {
            requestPush(new JSONObject()
                    .put("type", "call")
                    .put("to_user_id", toUserId)
                    .put("video", video));
        } catch (Exception ignored) {}
    }

    private static void requestPush(JSONObject body) {
        FlashSupabaseClient client = FlashBridge.client();
        if (!client.isLoggedIn()) return;
        client.request("POST", FlashServerConfig.FUNCTIONS_URL + "/push-send",
                body, true, new FlashSupabaseClient.Callback<JSONObject>() {
                    @Override public void onSuccess(JSONObject r) {}
                    @Override public void onError(int c, String m) {
                        // 503 not_configured until Naruto sets the Firebase
                        // service-account secret; message itself is stored.
                        FileLog.d("FlashPush push-send: " + c);
                    }
                });
    }

    // ---------- displaying a push (receiver side, killed app) ----------

    // message uuid -> noted-at ms (realtime already delivered it).
    private static final Map<String, Long> realtimeNoted =
            new java.util.concurrent.ConcurrentHashMap<>();
    // message uuid -> pending display runnable (foreground race).
    private static final Map<String, Runnable> pendingDisplays =
            new java.util.concurrent.ConcurrentHashMap<>();
    // chat uuid -> message uuid currently displayed by push.
    private static final Map<String, String> displayedByChat =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final android.os.Handler pushHandler =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /** Realtime delivered this message: cancel a pending push display
     *  for it, and clear an already-displayed push notification so the
     *  original NotificationsController entry is the only one. */
    public static void noteRealtimeMessage(String messageId, String chatUuid) {
        if (messageId == null || messageId.isEmpty()) return;
        // Per account: A and B in the same group both get their own
        // delivery/badge/notification for the same message uuid.
        String dedupKey = FlashBridge.currentAccount() + ":" + messageId;
        realtimeNoted.put(dedupKey, System.currentTimeMillis());
        Runnable pending = pendingDisplays.remove(dedupKey);
        if (pending != null) pushHandler.removeCallbacks(pending);
        String acctTag = FlashBridge.currentAccount() + ":" + chatUuid;
        if (chatUuid != null && messageId.equals(displayedByChat.get(acctTag))) {
            clearChatNotification(chatUuid);
        }
        // Bound the dedupe set.
        if (realtimeNoted.size() > 200) {
            long cutoff = System.currentTimeMillis() - 600_000;
            realtimeNoted.entrySet().removeIf(e -> e.getValue() < cutoff);
        }
    }

    /** Clear push notifications for a chat (read in app, mark-read
     *  action, delete). Also drops its grouped message history. */
    public static void clearChatNotification(String chatUuid) {
        if (chatUuid == null || chatUuid.isEmpty()) return;
        String acctTag = FlashBridge.currentAccount() + ":" + chatUuid;
        displayedByChat.remove(acctTag);
        try {
            prefs().edit().remove("hist_" + acctTag).apply();
        } catch (Exception ignored) {}
        try {
            Context context = ApplicationLoader.applicationContext;
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            manager.cancel(acctTag + ":0", 1001);
            try {
                for (android.service.notification.StatusBarNotification sbn
                        : manager.getActiveNotifications()) {
                    String tag = sbn.getTag();
                    if (tag != null && tag.startsWith(acctTag + ":")) {
                        manager.cancel(tag, sbn.getId());
                    }
                }
            } catch (Exception ignored) {}
            // Summary only while at least one chat notification stays.
            boolean anyLeft = false;
            try {
                for (android.service.notification.StatusBarNotification sbn
                        : manager.getActiveNotifications()) {
                    Notification n = sbn.getNotification();
                    if (("flash_messages_"
                            + FlashBridge.currentAccount())
                            .equals(n.getGroup())
                            && (n.flags & Notification
                                    .FLAG_GROUP_SUMMARY) == 0) {
                        anyLeft = true;
                        break;
                    }
                }
            } catch (Exception ignored) {}
            if (!anyLeft) {
                manager.cancel("flash_summary_"
                        + FlashBridge.currentAccount(), 1000);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static void handlePush(Map<String, String> data) {
        try {
            if (data == null) return;
            String messageId = data.getOrDefault("message_id", "");
            int recipientAccount = accountForRecipient(
                    data.get("recipient_id"));
            if (recipientAccount < 0) {
                // Stamped for an account not signed in on this
                // device: never paint it into the selected account.
                return;
            }
            String dedupKey = recipientAccount + ":" + messageId;
            if (!messageId.isEmpty()
                    && realtimeNoted.containsKey(dedupKey)) {
                return; // realtime already notified via original path
            }
            boolean foreground = !ApplicationLoader.mainInterfacePaused;
            if (foreground && !messageId.isEmpty()
                    && !"call".equals(data.get("flash_type"))) {
                // App open: realtime + original NotificationsController
                // own the notification (incl. open-chat suppression).
                // Give the socket a short race window; display only
                // if realtime is dead and never noted the message.
                Runnable display = () -> {
                    pendingDisplays.remove(dedupKey);
                    if (!realtimeNoted.containsKey(dedupKey)) {
                        displayPush(data);
                    }
                };
                pendingDisplays.put(dedupKey, display);
                pushHandler.postDelayed(display, 1200);
                return;
            }
            displayPush(data);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void displayPush(Map<String, String> data) {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null || data == null) return;
            String type = data.get("flash_type");
            boolean isCall = "call".equals(type);
            String title = data.getOrDefault("title", "Flash X");
            if ("Flash".equals(title) || "Flash Messenger".equals(title)
                    || "Telegram".equals(title)) {
                title = "Flash X";
            }
            String body = data.getOrDefault("body", "");
            String senderName = data.getOrDefault("sender_name", title);
            String chatType = data.getOrDefault("chat_type", "direct");
            boolean isGroup = !"direct".equals(chatType)
                    && !"private".equals(chatType);
            long userId = parseLong(data.get("sender_dialog_id"));
            long chatId = parseLong(data.get("chat_dialog_id"));
            long topicId = parseLong(data.get("topic_id"));
            long messageSeq = parseLong(data.get("message_seq"));
            long secretChatId = parseLong(data.get("secret_chat_id"));
            String chatUuid = data.getOrDefault("chat_id", "");
            String messageId = data.getOrDefault("message_id", "");
            long dialogId = chatId != 0 ? -chatId : userId;
            // Which local account is this push FOR? Server stamps
            // recipient_id; map it to its slot so the notification
            // opens that account + chat, never the selected one.
            int account = accountForRecipient(data.get("recipient_id"));
            if (account < 0) return;
            String acctTag = account + ":" + chatUuid;

            ensureChannels(context);

            Intent intent = new Intent("com.tmessages.openchat");
            intent.setPackage(context.getPackageName());
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (secretChatId != 0
                    && secretChatId <= Integer.MAX_VALUE) {
                intent.putExtra("encId", (int) secretChatId);
            } else {
                if (chatId != 0) intent.putExtra("chatId", chatId);
                if (userId != 0) intent.putExtra("userId", userId);
            }
            if (topicId != 0) intent.putExtra("topicId", topicId);
            if (messageSeq != 0 && messageSeq <= Integer.MAX_VALUE) {
                intent.putExtra("message_id", (int) messageSeq);
            }
            intent.putExtra("currentAccount", account);
            int requestCode = (int) ((acctTag + ":" + topicId)
                        .hashCode() & 0x7fffffff);
            PendingIntent content = PendingIntent.getActivity(context,
                    requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);

            NotificationCompat.Builder builder = new NotificationCompat.Builder(
                    context, isCall ? CHANNEL_CALLS : CHANNEL_MESSAGES)
                    .setSmallIcon(R.drawable.notification)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setContentIntent(content)
                    .setAutoCancel(!isCall)
                    .setCategory(isCall ? NotificationCompat.CATEGORY_CALL
                            : NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(Notification.DEFAULT_SOUND
                            | Notification.DEFAULT_VIBRATE)
                    .setGroup((isCall ? "flash_calls_" : "flash_messages_") + account)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true);
            if (isCall) {
                builder.setFullScreenIntent(content, true)
                        .setOngoing(true)
                        .setTimeoutAfter(45000);
            } else {
                // MessagingStyle grouping per chat, like the original:
                // last messages of this chat stack in one notification.
                Person sender = new Person.Builder()
                        .setName(senderName).build();
                NotificationCompat.MessagingStyle style =
                        new NotificationCompat.MessagingStyle(sender);
                if (isGroup) {
                    style.setConversationTitle(title);
                    style.setGroupConversation(true);
                }
                long now = System.currentTimeMillis();
                for (String[] past : historyOf(acctTag)) {
                    style.addMessage(past[1],
                            parseLong(past[0]),
                            new Person.Builder().setName(past[2]).build());
                }
                style.addMessage(body, now, sender);
                builder.setStyle(style);
                rememberHistory(acctTag, now, body, senderName);
                if (!chatUuid.isEmpty() && !messageId.isEmpty()) {
                    displayedByChat.put(acctTag, messageId);
                }
                // Reply (original WearReplyReceiver) + Mark as read +
                // Mute. Channels cannot be replied to as a member.
                boolean canReply = dialogId != 0 && messageSeq > 0
                        && !"channel".equals(chatType);
                if (canReply) {
                    Intent replyIntent = new Intent(context,
                            org.telegram.messenger.WearReplyReceiver.class);
                    replyIntent.putExtra("dialog_id", dialogId);
                    replyIntent.putExtra("max_id", (int) messageSeq);
                    replyIntent.putExtra("topic_id", topicId);
                    replyIntent.putExtra("currentAccount", account);
                    PendingIntent replyPending = PendingIntent.getBroadcast(
                            context, requestCode, replyIntent,
                            PendingIntent.FLAG_MUTABLE
                                    | PendingIntent.FLAG_UPDATE_CURRENT);
                    RemoteInput remoteInput = new RemoteInput.Builder(
                            org.telegram.messenger.NotificationsController
                                    .EXTRA_VOICE_REPLY)
                            .setLabel(org.telegram.messenger.LocaleController
                                    .getString(R.string.Reply))
                            .build();
                    builder.addAction(new NotificationCompat.Action.Builder(
                            R.drawable.ic_reply_icon,
                            org.telegram.messenger.LocaleController
                                    .getString(R.string.Reply),
                            replyPending)
                            .setSemanticAction(NotificationCompat.Action
                                    .SEMANTIC_ACTION_REPLY)
                            .addRemoteInput(remoteInput)
                            .setShowsUserInterface(false)
                            .build());
                }
                if (!chatUuid.isEmpty() && messageSeq > 0) {
                    builder.addAction(actionIntent(context, requestCode + 1,
                            FlashNotificationReceiver.ACTION_MARK_READ,
                            chatUuid, dialogId, messageSeq, account,
                            R.string.MarkAsRead));
                    builder.addAction(actionIntent(context, requestCode + 2,
                            FlashNotificationReceiver.ACTION_MUTE,
                            chatUuid, dialogId, messageSeq, account,
                            R.string.Mute));
                }
            }
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                manager.notify(chatUuid.isEmpty() ? "flash_" + account
                                : acctTag + ":" + topicId,
                        isCall ? 2001 : 1001, builder.build());
                if (!isCall) {
                    // Group summary so multiple chats bundle like the
                    // original instead of flooding the shade.
                    Notification summary = new NotificationCompat.Builder(
                            context, CHANNEL_MESSAGES)
                            .setSmallIcon(R.drawable.notification)
                            .setGroup("flash_messages_" + account)
                            .setGroupSummary(true)
                            .setAutoCancel(true)
                            .build();
                    manager.notify("flash_summary_" + account, 1000,
                            summary);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static NotificationCompat.Action actionIntent(
            Context context, int requestCode, String action,
            String chatUuid, long dialogId, long messageSeq, int account, int labelRes) {
        Intent intent = new Intent(context, FlashNotificationReceiver.class);
        intent.setAction(action);
        intent.putExtra("chat_id", chatUuid);
        intent.putExtra("dialog_id", dialogId);
        intent.putExtra("message_seq", messageSeq);
        intent.putExtra("currentAccount", account);
        PendingIntent pending = PendingIntent.getBroadcast(context,
                requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Action.Builder(
                R.drawable.notification,
                org.telegram.messenger.LocaleController.getString(labelRes),
                pending)
                .setShowsUserInterface(false)
                .build();
    }

    // Last push bodies per chat (capped), for MessagingStyle stacking
    // across process restarts. Cleared when the chat is read.
    private static java.util.List<String[]> historyOf(String chatUuid) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        if (chatUuid == null || chatUuid.isEmpty()) return out;
        try {
            String raw = prefs().getString("hist_" + chatUuid, "");
            if (raw == null || raw.isEmpty()) return out;
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject row = array.optJSONObject(i);
                if (row != null) {
                    out.add(new String[]{
                            String.valueOf(row.optLong("at", 0)),
                            row.optString("body", ""),
                            row.optString("sender", "")});
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private static void rememberHistory(String chatUuid, long at,
                                        String body, String sender) {
        if (chatUuid == null || chatUuid.isEmpty()) return;
        try {
            JSONArray array = new JSONArray();
            for (String[] past : historyOf(chatUuid)) {
                array.put(new JSONObject()
                        .put("at", parseLong(past[0]))
                        .put("body", past[1])
                        .put("sender", past[2]));
            }
            array.put(new JSONObject().put("at", at)
                    .put("body", body).put("sender", sender));
            while (array.length() > 5) array.remove(0);
            prefs().edit().putString("hist_" + chatUuid,
                    array.toString()).apply();
        } catch (Exception ignored) {}
    }

    private static void ensureChannels(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager)
                context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        if (manager.getNotificationChannel(CHANNEL_MESSAGES) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_MESSAGES, "Messages",
                    NotificationManager.IMPORTANCE_HIGH);
            channel.enableVibration(true);
            manager.createNotificationChannel(channel);
        }
        if (manager.getNotificationChannel(CHANNEL_CALLS) == null) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_CALLS, "Calls",
                    NotificationManager.IMPORTANCE_HIGH);
            channel.enableVibration(true);
            channel.setSound(android.provider.Settings.System.DEFAULT_RINGTONE_URI,
                    Notification.AUDIO_ATTRIBUTES_DEFAULT);
            manager.createNotificationChannel(channel);
        }
    }

    /** Slot whose signed-in user is recipientId; selected slot only
     *  when the server did not stamp one (older push-send). A stamp
     *  for an account not signed in here returns -1 so the push is
     *  dropped instead of opening in the wrong account. */
    static int accountForRecipient(String recipientId) {
        try {
            if (recipientId != null && !recipientId.isEmpty()) {
                for (int a = 0; a < FlashSupabaseClient.MAX_ACCOUNTS; a++) {
                    FlashSupabaseClient client = FlashSupabaseClient.get(
                            ApplicationLoader.applicationContext, a);
                    // Partial store read at cold start must not make
                    // a signed-in account look absent (push dropped
                    // or painted into the selected account).
                    client.reloadStoredSessionIfNeeded();
                    if (recipientId.equals(client.getUserId())) return a;
                }
                return -1;
            }
        } catch (Exception ignored) {}
        return org.telegram.messenger.UserConfig.selectedAccount;
    }

    /** Logout/delete-from-device: remove only this slot's push
     *  notifications, summaries and stored chat history. */
    public static void clearAccountNotifications(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        try {
            displayedByChat.keySet().removeIf(
                    k -> k.startsWith(slot + ":"));
            realtimeNoted.keySet().removeIf(
                    k -> k.startsWith(slot + ":"));
            android.content.SharedPreferences.Editor editor =
                    prefs().edit();
            for (String key : prefs().getAll().keySet()) {
                if (key.startsWith("hist_" + slot + ":")) {
                    editor.remove(key);
                }
            }
            editor.apply();
            Context context = ApplicationLoader.applicationContext;
            NotificationManager manager = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            for (android.service.notification.StatusBarNotification sbn
                    : manager.getActiveNotifications()) {
                String tag = sbn.getTag();
                Notification n = sbn.getNotification();
                String group = n == null ? null : n.getGroup();
                if ((tag != null && (tag.startsWith(slot + ":")
                                || tag.equals("flash_" + slot)
                                || tag.equals("flash_summary_" + slot)))
                        || ("flash_messages_" + slot).equals(group)
                        || ("flash_calls_" + slot).equals(group)) {
                    manager.cancel(tag, sbn.getId());
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static long parseLong(String value) {
        try {
            return value == null ? 0 : Long.parseLong(value);
        } catch (Exception e) {
            return 0;
        }
    }
}




