package org.telegram.messenger.flash;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;
import org.telegram.tgnet.RequestDelegate;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.tgnet.tl.TL_wallet;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;

/**
 * Internal wallet on Naruto's server, rendered by the ORIGINAL Wallet
 * screens (WalletActivity / GramWallet / Settings row). This is a server
 * ledger only: NOT TON, NOT blockchain, no external address, no
 * deposit/withdraw. Balance/history/transfers go through wallet_* RPCs
 * (fee, daily limit, freeze, privacy and idempotency enforced server-side).
 */
public final class FlashWallet {
    private FlashWallet() {}

    public static boolean isInternalAddress(String address) {
        return address != null && address.startsWith("flash:");
    }

    private static byte[] publicKeyFor(String address) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(address.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new byte[32];
        }
    }

    private static TL_wallet.TL_walletState stateOf(JSONObject me) {
        TL_wallet.TL_walletState state = new TL_wallet.TL_walletState();
        state.address = me.optString("address", "");
        state.public_key = publicKeyFor(state.address);
        state.balance = me.optLong("balance", 0);
        // Internal account: no secret phrase exists; backup flags keep the
        // original screen in its ready state without inventing a phrase.
        state.backup_enabled = true;
        state.can_export_phrase = false;
        state.can_enable_backup = false;
        return state;
    }

    public static boolean handle(TLObject object, RequestDelegate cb) {
        if (object instanceof TL_wallet.getState
                || object instanceof TL_wallet.replaceWallet) {
            FlashBridge.client().rpc("wallet_me", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject me = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (me == null) {
                                FlashBridge.errSilent(cb, "WALLET_EMPTY");
                                return;
                            }
                            FlashBridge.ok(cb, stateOf(me));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "WALLET_STATE_FAILED");
                        }
                    });
            return true;
        }
        if (object instanceof TL_wallet.getTransactions
                || object instanceof TL_wallet.getTransactionsByIDs
                || object instanceof TL_wallet.getTransactionsByMsgHash) {
            history(cb);
            return true;
        }
        if (object instanceof TL_wallet.getUserAddresses) {
            TL_wallet.getUserAddresses req = (TL_wallet.getUserAddresses) object;
            userAddresses(req, cb);
            return true;
        }
        if (object instanceof TL_wallet.getCurrencyRates) {
            // No external price feed: honest empty rates, balance stays in
            // internal units on the original card.
            FlashBridge.ok(cb, new TL_wallet.currencyRates());
            return true;
        }
        if (object instanceof TL_wallet.getExistingWaltBalance) {
            TL_wallet.existingBalance res = new TL_wallet.existingBalance();
            res.has_balance = false;
            FlashBridge.ok(cb, res);
            return true;
        }
        if (object instanceof TL_wallet.getGaslessInfo) {
            TLRPC.TL_updates updates = new TLRPC.TL_updates();
            TL_update.TL_updateWalletGaslessInfo info =
                    new TL_update.TL_updateWalletGaslessInfo();
            info.available = false;
            info.left = 0;
            updates.updates.add(info);
            FlashBridge.ok(cb, updates);
            return true;
        }
        if (object instanceof TL_wallet.sendTransfer) {
            // Signed on-chain payloads never leave this app; internal sends
            // go through transfer() from GramWallet's original send flow.
            FlashBridge.err(cb, 400, "WALLET_INTERNAL_ONLY");
            return true;
        }
        return false;
    }

    private static void history(RequestDelegate cb) {
        try {
            JSONObject args = new JSONObject().put("p_limit", 100);
            FlashBridge.client().rpc("wallet_history", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TL_wallet.walletTransactions res =
                                    new TL_wallet.walletTransactions();
                            // wallet_history returns a jsonb array; PostgREST
                            // wraps non-arrays only, arrays arrive as-is, but
                            // a jsonb array scalar arrives wrapped once.
                            JSONArray list = rows;
                            if (rows.length() == 1
                                    && rows.optJSONArray(0) != null) {
                                list = rows.optJSONArray(0);
                            }
                            for (int i = 0; i < list.length(); i++) {
                                JSONObject row = list.optJSONObject(i);
                                if (row == null) continue;
                                TL_wallet.walletTransaction t =
                                        new TL_wallet.walletTransaction();
                                long delta = row.optLong("delta", 0);
                                t.incoming = delta > 0;
                                t.id = row.optString("id", "");
                                t.amount = Math.abs(delta);
                                t.fee = row.optLong("fee", 0);
                                t.comment = row.isNull("comment")
                                        ? null : row.optString("comment");
                                try {
                                    t.date = (int) Instant.parse(
                                            row.optString("created_at"))
                                            .getEpochSecond();
                                } catch (Exception ignored) {}
                                String peerUuid = row.isNull("counterparty_id")
                                        ? null
                                        : row.optString("counterparty_id");
                                TL_wallet.walletTransactionPeerUser peer =
                                        new TL_wallet.walletTransactionPeerUser();
                                peer.user_id = peerUuid == null ? 0
                                        : FlashBridge.longId(peerUuid);
                                peer.address = peerUuid == null ? ""
                                        : "flash:" + peerUuid;
                                t.peer = peer;
                                res.transactions.add(t);
                            }
                            FlashBridge.client().rpc("wallet_me",
                                    new JSONObject(),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r2) {
                                            JSONObject me = r2.length() > 0
                                                    ? r2.optJSONObject(0) : null;
                                            res.balance = me == null ? 0
                                                    : me.optLong("balance", 0);
                                            FlashBridge.ok(cb, res);
                                        }
                                        @Override public void onError(int c, String m) {
                                            FlashBridge.ok(cb, res);
                                        }
                                    });
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb, "WALLET_HISTORY_FAILED");
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            FlashBridge.errSilent(cb, "WALLET_HISTORY_FAILED");
        }
    }

    private static void userAddresses(TL_wallet.getUserAddresses req,
                                      RequestDelegate cb) {
        TL_wallet.userAddresses res = new TL_wallet.userAddresses();
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        // Privacy is server-side (wallet_peer); the address itself is the
        // internal flash:<uuid> handle, balance only when owner allows it.
        final int[] remaining = {req.id.size()};
        for (TLRPC.InputUser input : req.id) {
            long numeric = input == null ? 0 : input.user_id;
            String uuid = FlashBridge.uuidForLong(numeric);
            if (uuid == null) {
                if (--remaining[0] == 0) FlashBridge.ok(cb, res);
                continue;
            }
            try {
                FlashBridge.client().rpc("wallet_peer",
                        new JSONObject().put("p_user", uuid),
                        new FlashSupabaseClient.Callback<JSONArray>() {
                            @Override public void onSuccess(JSONArray rows) {
                                JSONObject peer = rows.length() > 0
                                        ? rows.optJSONObject(0) : null;
                                if (peer != null) {
                                    TL_wallet.walletUserAddress a =
                                            new TL_wallet.walletUserAddress();
                                    a.user_id = numeric;
                                    a.address = peer.optString("address",
                                            "flash:" + uuid);
                                    a.public_key = publicKeyFor(a.address);
                                    synchronized (res) {
                                        res.addresses.add(a);
                                    }
                                }
                                if (--remaining[0] == 0) {
                                    FlashBridge.ok(cb, res);
                                }
                            }
                            @Override public void onError(int c, String m) {
                                if (--remaining[0] == 0) {
                                    FlashBridge.ok(cb, res);
                                }
                            }
                        });
            } catch (Exception e) {
                if (--remaining[0] == 0) FlashBridge.ok(cb, res);
            }
        }
    }

    public interface TransferCallback {
        void onDone(String error);
    }

    /** Instant in-chat transfer on our server; idempotent per random_id. */
    public static void transfer(long recipientNumericId, long amountNano,
                                String comment, long randomId,
                                TransferCallback callback) {
        String uuid = FlashBridge.uuidForLong(recipientNumericId);
        if (uuid == null) {
            callback.onDone("WALLET_RECIPIENT_UNKNOWN");
            return;
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_to", uuid)
                    .put("p_amount", amountNano)
                    .put("p_idempotency", "chat:" + randomId)
                    .put("p_comment", comment == null
                            ? JSONObject.NULL : comment)
                    .put("p_chat", JSONObject.NULL);
            FlashBridge.client().rpc("wallet_transfer", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            callback.onDone(null);
                        }
                        @Override public void onError(int code, String msg) {
                            callback.onDone(walletError(msg));
                        }
                    });
        } catch (Exception e) {
            FileLog.e(e);
            callback.onDone("WALLET_TRANSFER_FAILED");
        }
    }

    private static String walletError(String msg) {
        if (msg == null) return "WALLET_TRANSFER_FAILED";
        String[] known = {"insufficient_balance", "daily_limit_exceeded",
                "wallet_frozen", "recipient_wallet_frozen", "premium_only",
                "wallet_disabled", "amount_too_small", "account_restricted"};
        for (String k : known) {
            if (msg.contains(k)) return k.toUpperCase();
        }
        return "WALLET_TRANSFER_FAILED";
    }
}
