package org.telegram.messenger.flash;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;

/**
 * Truthful connection state for the ORIGINAL header/subtitle behaviour.
 *
 * The native MTProto stack has no datacenters in this fork (our server
 * replaces it), so its state sits at "Connecting" forever and the original
 * header showed a false "Connecting…" even with full internet and every
 * request succeeding. The state the original screens read
 * (ConnectionsManager.getConnectionState) is therefore derived here from
 * OUR server instead:
 *
 *   - no network                       -> WaitingForNetwork
 *   - Realtime socket open, or a Supabase HTTP response (any status: the
 *     server was reached) in the last 90 s with no later transport
 *     failure                          -> Connected
 *   - online but nothing reached yet, or the last transport attempt
 *     failed / Realtime dropped and no recent HTTP success
 *                                      -> Connecting (reconnecting)
 *
 * No new UI: LaunchActivity / ChatAvatarContainer / DialogsActivity keep
 * rendering exactly the original strings for these states, and the
 * didUpdateConnectionState notification is posted through the original
 * ConnectionsManager.onConnectionStateChanged path.
 */
public final class FlashConnection {

    private static final long HTTP_FRESH_MS = 90_000;
    private static volatile long lastHttpReachedAt;
    private static volatile long lastTransportFailureAt;
    // One socket per account: B's socket closing must not mark A
    // disconnected (and vice versa).
    private static final boolean[] realtimeOpen = new boolean[4];
    private static volatile int publishedState = -1;
    private static volatile boolean timerStarted;
    private static volatile boolean networkCallbackRegistered;

    private FlashConnection() {}

    /** A Supabase HTTP response arrived (any status code): server reached. */
    static void onHttpReached() {
        lastHttpReachedAt = System.currentTimeMillis();
        publish();
    }

    /** Transport-level failure (DNS/connect/timeout/reset, or 502/503/504). */
    static void onTransportFailure() {
        lastTransportFailureAt = System.currentTimeMillis();
        publish();
    }

    static void onRealtimeOpen(int account) {
        realtimeOpen[FlashSupabaseClient.clampAccount(account)] = true;
        publish();
    }

    static void onRealtimeClosed(int account) {
        realtimeOpen[FlashSupabaseClient.clampAccount(account)] = false;
        publish();
    }

    private static boolean anyRealtimeOpen() {
        for (boolean open : realtimeOpen) if (open) return true;
        return false;
    }

    /** Re-evaluate (network may have changed); called on every TL request. */
    public static void refresh() {
        try {
            ensureTimer();
            ensureNetworkCallback();
            publish();
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) throw (VirtualMachineError) e;
            // Header state must never crash a request/cold-start path.
        }
    }

    public static int state() {
        try {
            if (!ApplicationLoader.isNetworkOnline()) {
                return ConnectionsManager.ConnectionStateWaitingForNetwork;
            }
        } catch (Throwable ignored) {
            // Network probe unavailable very early: fall through to the
            // server-reachability evidence below instead of guessing.
        }
        long now = System.currentTimeMillis();
        if (anyRealtimeOpen()) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        if (lastHttpReachedAt > 0
                && now - lastHttpReachedAt <= HTTP_FRESH_MS
                && lastTransportFailureAt <= lastHttpReachedAt) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        return ConnectionsManager.ConnectionStateConnecting;
    }

    private static void publish() {
        int state = state();
        if (state == publishedState) return;
        publishedState = state;
        try {
            // Server reachability is shared; publish to every
            // signed-in account so a background account's header
            // never sits on a stale Connecting after a switch.
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    ConnectionsManager.onConnectionStateChanged(state, a);
                }
            }
        } catch (Throwable ignored) {
            // Header refresh must never break a request path.
        }
    }

    // React the moment Android says a network appeared/disappeared:
    // publish the truthful header immediately and, on return, kick
    // the throttled foreground resync (realtime reconnect + dialogs)
    // instead of waiting for the 15 s timer or a manual re-entry
    // ("مش راضي يتعرف ان في نت", 2026-12-24).
    private static void ensureNetworkCallback() {
        if (networkCallbackRegistered) return;
        networkCallbackRegistered = true;
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) {
                networkCallbackRegistered = false;
                return;
            }
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                networkCallbackRegistered = false;
                return;
            }
            cm.registerDefaultNetworkCallback(
                    new ConnectivityManager.NetworkCallback() {
                        @Override public void onAvailable(Network network) {
                            publish();
                            try {
                                // Every signed-in account resyncs,
                                // not only the selected one.
                                for (int a = 0;
                                        a < UserConfig.MAX_ACCOUNT_COUNT;
                                        a++) {
                                    if (UserConfig.getInstance(a)
                                            .isClientActivated()) {
                                        final int slot = a;
                                        FlashSupabaseClient.withAccount(
                                                slot,
                                                FlashBridge::startupSync);
                                    }
                                }
                            } catch (Throwable e) {
                                if (e instanceof VirtualMachineError) {
                                    throw (VirtualMachineError) e;
                                }
                            }
                        }
                        @Override public void onLost(Network network) {
                            publish();
                        }
                        @Override public void onCapabilitiesChanged(
                                Network network,
                                android.net.NetworkCapabilities caps) {
                            publish();
                        }
                    });
        } catch (Throwable e) {
            networkCallbackRegistered = false;
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
        }
    }

    // Staleness (Connected -> Connecting when Realtime is down and HTTP
    // goes quiet, WaitingForNetwork on network loss) needs a clock, not
    // just request events: re-evaluate every 15 s. publish() is a no-op
    // unless the state actually changed.
    private static void ensureTimer() {
        if (timerStarted) return;
        timerStarted = true;
        Handler handler = new Handler(Looper.getMainLooper());
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                publish();
                handler.postDelayed(this, 15_000);
            }
        }, 15_000);
    }
}


