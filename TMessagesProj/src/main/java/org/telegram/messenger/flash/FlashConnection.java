package org.telegram.messenger.flash;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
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
    // Per account: A's HTTP evidence / transport failure must never
    // paint B's header (and vice versa).
    private static final long[] lastHttpReachedAt = new long[4];
    private static final long[] lastTransportFailureAt = new long[4];
    // One socket per account: B's socket closing must not mark A
    // disconnected (and vice versa).
    private static final boolean[] realtimeOpen = new boolean[4];
    private static final int[] publishedState = {-1, -1, -1, -1};
    // Android-validated internet (NetworkCapabilities), not the
    // deprecated NetworkInfo probe: a network that is up but not yet
    // validated reads Connecting, never a false WaitingForNetwork
    // after the user turns data/Wi-Fi back on.
    private static volatile boolean networkHasInternet;
    private static volatile boolean networkValidated;
    private static volatile boolean networkCapsKnown;
    private static volatile boolean timerStarted;
    private static volatile boolean networkCallbackRegistered;

    private FlashConnection() {}

    /** A Supabase HTTP response arrived (any status code): server reached. */
    static void onHttpReached(int account) {
        lastHttpReachedAt[FlashSupabaseClient.clampAccount(account)] =
                System.currentTimeMillis();
        publish();
    }

    /** Transport-level failure (DNS/connect/timeout/reset, or 502/503/504). */
    static void onTransportFailure(int account) {
        lastTransportFailureAt[FlashSupabaseClient.clampAccount(account)] =
                System.currentTimeMillis();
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

    /** Refresh cached capabilities from the active network. */
    private static void refreshCaps() {
        try {
            Context context = ApplicationLoader.applicationContext;
            if (context == null) return;
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            Network network = cm.getActiveNetwork();
            NetworkCapabilities caps = network == null ? null
                    : cm.getNetworkCapabilities(network);
            applyCaps(caps);
        } catch (Throwable ignored) {
            // Probe unavailable very early: keep last known caps.
        }
    }

    private static void applyCaps(NetworkCapabilities caps) {
        networkCapsKnown = true;
        networkHasInternet = caps != null && caps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_INTERNET);
        networkValidated = networkHasInternet && caps.hasCapability(
                NetworkCapabilities.NET_CAPABILITY_VALIDATED);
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
        return state(UserConfig.selectedAccount);
    }

    public static int state(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        refreshCaps();
        if (networkCapsKnown && !networkHasInternet) {
            return ConnectionsManager.ConnectionStateWaitingForNetwork;
        }
        long now = System.currentTimeMillis();
        if (realtimeOpen[slot]) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        if (lastHttpReachedAt[slot] > 0
                && now - lastHttpReachedAt[slot] <= HTTP_FRESH_MS
                && lastTransportFailureAt[slot]
                        <= lastHttpReachedAt[slot]) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        // Android-validated internet is itself truthful evidence for
        // an on-demand HTTP backend: there is no persistent MTProto
        // socket to wait for, so demanding fresh HTTP/Realtime
        // evidence flipped the header to a false "Connecting…"
        // after 90 s idle (or right after opening the app / coming
        // back from background) even with perfect internet
        // (2026-12-26). Only a transport failure in the last 20 s
        // that is newer than the last success reads Connecting, and
        // the timer probe below re-checks the server meanwhile.
        boolean recentFailure = lastTransportFailureAt[slot] > 0
                && now - lastTransportFailureAt[slot] <= 20_000
                && lastTransportFailureAt[slot] > lastHttpReachedAt[slot];
        if (networkValidated && !recentFailure) {
            return ConnectionsManager.ConnectionStateConnected;
        }
        if (networkHasInternet) {
            maybeProbe();
        }
        return ConnectionsManager.ConnectionStateConnecting;
    }

    private static volatile long lastProbeAt;
    private static volatile boolean probeInFlight;

    /**
     * Lightweight server reachability probe while the header would
     * read Connecting on a present network (validating, or a recent
     * transport failure): one tiny auth-health request, throttled,
     * whose result is truthful evidence for every signed-in account
     * instead of waiting for the next user action or the 15 s timer.
     */
    private static void maybeProbe() {
        long now = System.currentTimeMillis();
        synchronized (FlashConnection.class) {
            if (probeInFlight || now - lastProbeAt < 8_000) return;
            probeInFlight = true;
            lastProbeAt = now;
        }
        new Thread(() -> {
            boolean reached = false;
            try {
                java.net.HttpURLConnection conn =
                        (java.net.HttpURLConnection) new java.net.URL(
                                FlashServerConfig.AUTH_URL + "/health")
                                .openConnection();
                conn.setConnectTimeout(3000);
                conn.setReadTimeout(3000);
                conn.setRequestProperty("apikey",
                        FlashServerConfig.SUPABASE_PUBLISHABLE_KEY);
                int code = conn.getResponseCode();
                reached = code > 0 && code < 502;
                conn.disconnect();
            } catch (Throwable ignored) {
            }
            synchronized (FlashConnection.class) {
                probeInFlight = false;
            }
            try {
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (!UserConfig.getInstance(a).isClientActivated()) {
                        continue;
                    }
                    if (reached) {
                        lastHttpReachedAt[a] = System.currentTimeMillis();
                    } else {
                        lastTransportFailureAt[a] =
                                System.currentTimeMillis();
                    }
                }
            } catch (Throwable ignored) {}
            publish();
        }, "flash-connection-probe").start();
    }

    /** Logout/account removal: this slot's evidence must not paint
     *  the next account signed into the same slot. */
    public static void clearAccount(int account) {
        int slot = FlashSupabaseClient.clampAccount(account);
        lastHttpReachedAt[slot] = 0;
        lastTransportFailureAt[slot] = 0;
        realtimeOpen[slot] = false;
        publishedState[slot] = -1;
    }

    private static void publish() {
        try {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (!UserConfig.getInstance(a).isClientActivated()) {
                    continue;
                }
                int state = state(a);
                if (state == publishedState[a]) continue;
                publishedState[a] = state;
                ConnectionsManager.onConnectionStateChanged(state, a);
            }
        } catch (Throwable ignored) {
            // Header refresh must never break a request path.
        }
    }

    /**
     * Internet (re)appeared and Android validated it (or it just
     * became available): every signed-in account reconnects realtime,
     * renews its session, flushes unsent messages immediately and
     * refreshes dialogs + wallet. Previously onCapabilitiesChanged
     * only repainted the header and the 15 s startupSync branch
     * skipped the unsent flush, so a reply could sit for an hour
     * after connectivity returned.
     */
    private static void onNetworkRestored() {
        publish();
        try {
            for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                if (UserConfig.getInstance(a).isClientActivated()) {
                    final int slot = a;
                    FlashSupabaseClient.withAccount(slot,
                            FlashBridge::onNetworkRestored);
                }
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError) {
                throw (VirtualMachineError) e;
            }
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
                            try {
                                applyCaps(cm.getNetworkCapabilities(network));
                            } catch (Throwable ignored) {}
                            // Available even before validation: kick
                            // the resync now; validated transition
                            // below kicks again (coalesced there).
                            onNetworkRestored();
                        }
                        @Override public void onLost(Network network) {
                            refreshCaps();
                            publish();
                        }
                        @Override public void onCapabilitiesChanged(
                                Network network,
                                NetworkCapabilities caps) {
                            boolean wasValidated = networkValidated;
                            applyCaps(caps);
                            if (networkValidated && !wasValidated) {
                                onNetworkRestored();
                            } else {
                                publish();
                            }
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
                handler.postDelayed(this, 5_000);
            }
        }, 15_000);
    }
}



