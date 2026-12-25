package org.telegram.messenger.flash;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

/**
 * Notification actions for killed-app push (Mark as read / Mute),
 * wired to Naruto's server. Reply reuses the original
 * WearReplyReceiver. No new screens: actions run in background and
 * the original chat list/chat repaint from the server markers.
 */
public class FlashNotificationReceiver extends BroadcastReceiver {

    public static final String ACTION_MARK_READ =
            "org.flash.messenger.NOTIFICATION_MARK_READ";
    public static final String ACTION_MUTE =
            "org.flash.messenger.NOTIFICATION_MUTE";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        try {
            ApplicationLoader.postInitApplication();
            int account = intent.getIntExtra("currentAccount",
                    org.telegram.messenger.UserConfig.selectedAccount);
            String chatUuid = intent.getStringExtra("chat_id");
            long dialogId = intent.getLongExtra("dialog_id", 0);
            long messageSeq = intent.getLongExtra("message_seq", 0);
            // Act as the account the notification belongs to, not
            // whichever account is selected now.
            FlashSupabaseClient.withAccount(account, () -> {
                if (chatUuid != null && !chatUuid.isEmpty()) {
                    FlashPush.clearChatNotification(chatUuid);
                }
                if (ACTION_MARK_READ.equals(intent.getAction())) {
                    markRead(chatUuid, messageSeq);
                } else if (ACTION_MUTE.equals(intent.getAction())) {
                    mute(chatUuid);
                }
            });
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            FileLog.e(e);
        }
    }

    private void markRead(String chatUuid, long messageSeq) {
        if (chatUuid == null || chatUuid.isEmpty() || messageSeq <= 0) return;
        FlashSupabaseClient client = FlashBridge.client();
        try {
            // Monotonic server cursor directly by chat uuid: no peer
            // resolution / id-map dependency after a killed app.
            client.rpc("mark_read_seq", new JSONObject()
                            .put("p_chat", chatUuid)
                            .put("p_seq", messageSeq),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.d("FlashNotification markRead: " + c);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void mute(String chatUuid) {
        if (chatUuid == null || chatUuid.isEmpty()) return;
        FlashSupabaseClient client = FlashBridge.client();
        String me = client.getUserId();
        if (me == null) return;
        try {
            client.update("chat_members",
                    "chat_id=eq." + chatUuid + "&user_id=eq." + me,
                    new JSONObject().put("is_muted", true),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            FlashBridge.loadDialogs(null);
                        }
                        @Override public void onError(int c, String m) {
                            FileLog.d("FlashNotification mute: " + c);
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
