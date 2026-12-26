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
 *
 * wallet_accounts is NOT in the supabase_realtime publication
 * (verified server-side 2026-12-26, RLS on), so balance freshness is
 * invalidate-on-open / on-network-return / after-transfer plus a
 * short safe poll after a grant/transfer, never a fake realtime sub
 * that would channel-error the whole socket.
 */
public final class FlashWallet {
    private FlashWallet() {}

    // Per-account cache: balance unknown (never arrived) is NOT 0.
    private static final boolean[] balanceKnown = new boolean[4];
    private static final long[] balances = new long[4];
    private static final boolean[] frozen = new boolean[4];
    private static final boolean[] configKnown = new boolean[4];
    private static final long[] feeBps = new long[4];
    private static final long[] feeMinNano = new long[4];
    private static final long[] minTransferNano = new long[4];
    private static final long[] lastRefreshAt = new long[4];
    // Manual-retry idempotency: after a deadline/transport failure the
    // transfer may already have landed server-side. The same
    // recipient+amount+comment retry reuses the SAME idempotency key
    // (server replays the original result, never double-debits)
    // until a success clears it.
    private static final String[] pendingSignature = new String[4];
    private static final String[] pendingKey = new String[4];

    private static int slot(int account) {
        return FlashSupabaseClient.clampAccount(account);
    }

    public static boolean isInternalAddress(String address) {
        if (address == null || !address.startsWith("flash:")) return false;
        String uuid = address.substring("flash:".length());
        return uuid.matches(
                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-"
                        + "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }

    public static String uuidOfAddress(String address) {
        return isInternalAddress(address)
                ? address.substring("flash:".length()) : null;
    }

    public static boolean isBalanceKnown(int account) {
        return balanceKnown[slot(account)];
    }

    public static boolean isFrozen(int account) {
        return frozen[slot(account)];
    }

    /** Server fee for an amount, or -1 while wallet config is unknown. */
    public static long feeForAmount(int account, long amountNano) {
        int s = slot(account);
        if (!configKnown[s] || amountNano <= 0) return -1;
        long bpsFee = amountNano / 10_000 * feeBps[s]
                + (amountNano % 10_000) * feeBps[s] / 10_000;
        return Math.max(feeMinNano[s], bpsFee);
    }

    public static long minTransferNano(int account) {
        int s = slot(account);
        return configKnown[s] ? minTransferNano[s] : -1;
    }

    private static void rememberMe(int account, JSONObject me) {
        if (me == null) return;
        int s = slot(account);
        if (me.has("balance")) {
            balances[s] = me.optLong("balance", 0);
            balanceKnown[s] = true;
        }
        frozen[s] = me.optBoolean("frozen", false);
        JSONObject config = me.optJSONObject("config");
        if (config != null) {
            feeBps[s] = config.optLong("fee_bps", 0);
            feeMinNano[s] = config.optLong("fee_min_nano", 0);
            minTransferNano[s] = config.optLong("min_transfer_nano", 0);
            configKnown[s] = true;
        }
        lastRefreshAt[s] = System.currentTimeMillis();
    }

    public interface FeeCallback {
        void onFee(long feeNano);
    }

    /**
     * Internal loadFee: fee comes from wallet config (fee_bps /
     * fee_min_nano in wallet_me), never from the native TON engine,
     * which rejects flash:<uuid> recipients outright. Also refreshes
     * the cached balance/config for the amount screen.
     */
    public static void loadFee(int account, long amountNano,
                               FeeCallback callback) {
        int s = slot(account);
        long cached = feeForAmount(s, Math.max(amountNano, 1));
        if (cached >= 0 && balanceKnown[s]
                && System.currentTimeMillis() - lastRefreshAt[s] < 15_000) {
            callback.onFee(amountNano <= 0 ? feeForAmount(s, 1) : cached);
            return;
        }
        refresh(s, () -> {
            long fee = feeForAmount(s, Math.max(amountNano, 1));
            callback.onFee(fee);
        });
    }

    /** wallet_me refresh (retryable + deadline in the client). */
    public static void refresh(int account, Runnable done) {
        int s = slot(account);
        try {
            FlashSupabaseClient.withAccount(s, () ->
                    FlashBridge.clientFor(s).rpc("wallet_me",
                            new JSONObject(),
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    JSONObject me = rows != null
                                            && rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    // wallet_me returns a jsonb object;
                                    // PostgREST wraps it in an array,
                                    // and the client wraps scalars once.
                                    if (me == null && rows != null
                                            && rows.length() > 0) {
                                        try {
                                            me = new JSONObject(
                                                    rows.optString(0));
                                        } catch (Exception ignored) {}
                                    }
                                    rememberMe(s, me);
                                    FileLog.d("FlashWallet wallet_me ok"
                                            + " account=" + s
                                            + " balanceKnown="
                                            + balanceKnown[s]
                                            + " configKnown="
                                            + configKnown[s]);
                                    if (done != null) done.run();
                                }
                                @Override public void onError(int code,
                                                              String msg) {
                                    FileLog.e("FlashWallet wallet_me"
                                            + " failed account=" + s
                                            + " http=" + code);
                                    if (done != null) done.run();
                                }
                            }));
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
            FileLog.e(e);
            if (done != null) done.run();
        }
    }

    private static byte[] publicKeyFor(String address) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(address.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new byte[32];
        }
    }

    private static TL_wallet.TL_walletState stateOf(int account,
                                                    JSONObject me) {
        rememberMe(account, me);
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
        return handle(object, cb, FlashBridge.currentAccount());
    }

    public static boolean handle(TLObject object, RequestDelegate cb,
                                 int account) {
        final int s = slot(account);
        if (object instanceof TL_wallet.getState
                || object instanceof TL_wallet.replaceWallet) {
            FlashBridge.clientFor(s).rpc("wallet_me", new JSONObject(),
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            JSONObject me = rows.length() > 0
                                    ? rows.optJSONObject(0) : null;
                            if (me == null) {
                                FlashBridge.errSilent(cb, "WALLET_EMPTY");
                                return;
                            }
                            FlashBridge.ok(cb, stateOf(s, me));
                        }
                        @Override public void onError(int code, String msg) {
                            FlashBridge.errSilent(cb,
                                    "WALLET_STATE_FAILED");
                        }
                    });
            return true;
        }
        if (object instanceof TL_wallet.getTransactions
                || object instanceof TL_wallet.getTransactionsByIDs
                || object instanceof TL_wallet.getTransactionsByMsgHash) {
            history(s, cb);
            return true;
        }
        if (object instanceof TL_wallet.getUserAddresses) {
            TL_wallet.getUserAddresses req = (TL_wallet.getUserAddresses) object;
            userAddresses(s, req, cb);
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

    private static void history(int account, RequestDelegate cb) {
        final int s = slot(account);
        try {
            JSONObject args = new JSONObject().put("p_limit", 100);
            FlashBridge.clientFor(s).rpc("wallet_history", args,
                    new FlashSupabaseClient.Callback<JSONArray>() {
                        @Override public void onSuccess(JSONArray rows) {
                            TL_wallet.walletTransactions res =
                                    new TL_wallet.walletTransactions();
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
                            FlashBridge.clientFor(s).rpc("wallet_me",
                                    new JSONObject(),
                                    new FlashSupabaseClient.Callback<JSONArray>() {
                                        @Override public void onSuccess(JSONArray r2) {
                                            JSONObject me = r2.length() > 0
                                                    ? r2.optJSONObject(0) : null;
                                            rememberMe(s, me);
                                            res.balance = me == null
                                                    ? balances[s]
                                                    : me.optLong("balance", 0);
                                            FlashBridge.ok(cb, res);
                                        }
                                        @Override public void onError(int c, String m) {
                                            res.balance = balances[s];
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

    private static void userAddresses(int account,
                                      TL_wallet.getUserAddresses req,
                                      RequestDelegate cb) {
        final int s = slot(account);
        TL_wallet.userAddresses res = new TL_wallet.userAddresses();
        // Direct flash:<uuid> address resolution (Send Money by
        // address / QR): answer from the address itself, no native
        // TON public-key lookup that can never succeed for it.
        if (req.addresses != null) {
            for (String address : req.addresses) {
                String uuid = uuidOfAddress(address);
                if (uuid == null) continue;
                TL_wallet.walletUserAddress a =
                        new TL_wallet.walletUserAddress();
                a.user_id = FlashBridge.longId(uuid);
                a.address = address;
                a.public_key = publicKeyFor(address);
                res.addresses.add(a);
            }
            if (!res.addresses.isEmpty()) {
                FlashBridge.ok(cb, res);
                return;
            }
        }
        if (req.id == null || req.id.isEmpty()) {
            FlashBridge.ok(cb, res);
            return;
        }
        // Privacy is server-side (wallet_peer); the address itself is the
        // internal flash:<uuid> handle, balance only when owner allows it.
        // Exactly-once answer even if a wallet_peer call is lost: the
        // client deadline guarantees every callback, and the counter
        // is atomic across the parallel answers.
        final java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(req.id.size());
        final java.util.concurrent.atomic.AtomicBoolean answered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Runnable finishOne = () -> {
            if (remaining.decrementAndGet() == 0
                    && answered.compareAndSet(false, true)) {
                FlashBridge.ok(cb, res);
            }
        };
        for (TLRPC.InputUser input : req.id) {
            long numeric = input == null ? 0 : input.user_id;
            String uuid = FlashBridge.uuidForLong(numeric);
            if (uuid == null) {
                finishOne.run();
                continue;
            }
            try {
                FlashBridge.clientFor(s).rpc("wallet_peer",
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
                                finishOne.run();
                            }
                            @Override public void onError(int c, String m) {
                                FileLog.e("FlashWallet wallet_peer failed"
                                        + " account=" + s + " http=" + c);
                                finishOne.run();
                            }
                        });
            } catch (Exception e) {
                finishOne.run();
            }
        }
    }

    public interface TransferCallback {
        void onDone(String error);
    }

    /**
     * Instant in-chat transfer on our server, bound to the GramWallet
     * account slot (never whichever account happens to be selected).
     * Idempotent per random_id, and a manual retry of the same
     * recipient+amount+comment after an unknown outcome reuses the
     * same key. The callback fires exactly once (client deadline).
     */
    public static void transfer(int account, long recipientNumericId,
                                String recipientAddress, long amountNano,
                                String comment, long randomId,
                                TransferCallback callback) {
        final int s = slot(account);
        String uuid = uuidOfAddress(recipientAddress);
        if (uuid == null && recipientNumericId != 0) {
            uuid = FlashBridge.uuidForLong(recipientNumericId);
        }
        if (uuid == null) {
            callback.onDone("WALLET_RECIPIENT_UNKNOWN");
            return;
        }
        String signature = uuid + "|" + amountNano + "|"
                + (comment == null ? "" : comment);
        final String idempotencyKey;
        synchronized (FlashWallet.class) {
            if (signature.equals(pendingSignature[s])
                    && pendingKey[s] != null) {
                idempotencyKey = pendingKey[s];
                FileLog.d("FlashWallet transfer manual retry reuses"
                        + " idempotency key account=" + s);
            } else {
                idempotencyKey = "chat:" + randomId;
                pendingSignature[s] = signature;
                pendingKey[s] = idempotencyKey;
            }
        }
        try {
            JSONObject args = new JSONObject()
                    .put("p_to", uuid)
                    .put("p_amount", amountNano)
                    .put("p_idempotency", idempotencyKey)
                    .put("p_comment", comment == null
                            ? JSONObject.NULL : comment)
                    .put("p_chat", JSONObject.NULL);
            FileLog.d("FlashWallet wallet_transfer start account=" + s
                    + " amountNano=" + amountNano);
            FlashSupabaseClient.withAccount(s, () ->
                    FlashBridge.clientFor(s).rpc("wallet_transfer", args,
                            new FlashSupabaseClient.Callback<JSONArray>() {
                                @Override public void onSuccess(JSONArray rows) {
                                    synchronized (FlashWallet.class) {
                                        if (idempotencyKey.equals(
                                                pendingKey[s])) {
                                            pendingSignature[s] = null;
                                            pendingKey[s] = null;
                                        }
                                    }
                                    JSONObject result = rows != null
                                            && rows.length() > 0
                                            ? rows.optJSONObject(0) : null;
                                    if (result != null
                                            && result.has("balance")) {
                                        balances[s] = result.optLong(
                                                "balance", balances[s]);
                                        balanceKnown[s] = true;
                                        lastRefreshAt[s] =
                                                System.currentTimeMillis();
                                    }
                                    FileLog.d("FlashWallet wallet_transfer"
                                            + " ok account=" + s);
                                    callback.onDone(null);
                                }
                                @Override public void onError(int code,
                                                              String msg) {
                                    // Definitive server refusals clear
                                    // the pending key; unknown outcomes
                                    // (deadline/transport) keep it so a
                                    // manual retry cannot double-debit.
                                    String error = walletError(msg);
                                    if (code > 0) {
                                        synchronized (FlashWallet.class) {
                                            if (idempotencyKey.equals(
                                                    pendingKey[s])) {
                                                pendingSignature[s] = null;
                                                pendingKey[s] = null;
                                            }
                                        }
                                    }
                                    FileLog.e("FlashWallet wallet_transfer"
                                            + " failed account=" + s
                                            + " http=" + code
                                            + " error=" + error);
                                    callback.onDone(error);
                                }
                            }));
        } catch (Exception e) {
            FileLog.e(e);
            callback.onDone("WALLET_TRANSFER_FAILED");
        }
    }

    private static String walletError(String msg) {
        if (msg == null) return "WALLET_TRANSFER_FAILED";
        if (msg.contains("FLASH_DEADLINE_EXCEEDED")) {
            return "WALLET_TRANSFER_TIMEOUT";
        }
        String[] known = {"insufficient_balance", "daily_limit_exceeded",
                "wallet_frozen", "recipient_wallet_frozen", "premium_only",
                "wallet_disabled", "amount_too_small", "account_restricted",
                "bad_recipient", "recipient_not_found", "not_authenticated"};
        for (String k : known) {
            if (msg.contains(k)) return k.toUpperCase();
        }
        return "WALLET_TRANSFER_FAILED";
    }
}
