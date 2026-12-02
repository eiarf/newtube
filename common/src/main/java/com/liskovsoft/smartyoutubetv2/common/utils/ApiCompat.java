package com.liskovsoft.smartyoutubetv2.common.utils;

import android.content.res.Configuration;
import android.net.ConnectivityManager;
import android.net.ConnectivityManager.NetworkCallback;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * ANDROID6: back-ports of the handful of API 24+ framework calls NewTube uses, so the app runs on
 * Android 6.0 (API 23). On API 24+ every method delegates straight to the platform call, so
 * behavior on newer devices is unchanged.
 */
public final class ApiCompat {
    private static final boolean N = Build.VERSION.SDK_INT >= 24;
    /** Original callback -> the API 23 emulation wrapper that is actually registered. */
    private static final Map<NetworkCallback, NetworkCallback> sDefaultWrappers = new IdentityHashMap<>();
    private static long sStartElapsed = -1;

    private ApiCompat() {
    }

    // ---------------------------------------------------------------- default network callback

    /**
     * {@link ConnectivityManager#registerDefaultNetworkCallback} (API 24). On API 23 a callback
     * for every INTERNET network is registered and only the events of the system default network
     * ({@link ConnectivityManager#getActiveNetwork}, API 23) are forwarded, replaying
     * onAvailable + onCapabilitiesChanged when the default switches - the API 24+ contract.
     */
    public static void registerDefaultNetworkCallback(@NonNull ConnectivityManager cm, @NonNull NetworkCallback callback) {
        if (N) {
            cm.registerDefaultNetworkCallback(callback);
            return;
        }
        DefaultNetworkEmulator wrapper = new DefaultNetworkEmulator(cm, callback);
        synchronized (sDefaultWrappers) {
            sDefaultWrappers.put(callback, wrapper);
        }
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(), wrapper);
        } catch (RuntimeException e) {
            synchronized (sDefaultWrappers) {
                sDefaultWrappers.remove(callback);
            }
            throw e;
        }
    }

    /** Unregisters a callback registered either directly or via {@link #registerDefaultNetworkCallback}. */
    public static void unregisterNetworkCallback(@NonNull ConnectivityManager cm, @NonNull NetworkCallback callback) {
        NetworkCallback wrapper;
        synchronized (sDefaultWrappers) {
            wrapper = sDefaultWrappers.remove(callback);
        }
        if (wrapper instanceof DefaultNetworkEmulator) {
            ((DefaultNetworkEmulator) wrapper).cancel();
        }
        cm.unregisterNetworkCallback(wrapper != null ? wrapper : callback);
    }

    private static final class DefaultNetworkEmulator extends NetworkCallback {
        private final ConnectivityManager mCm;
        private final NetworkCallback mTarget;
        @Nullable private Network mDefault;
        private boolean mCancelled;

        DefaultNetworkEmulator(ConnectivityManager cm, NetworkCallback target) {
            mCm = cm;
            mTarget = target;
        }

        synchronized void cancel() {
            mCancelled = true;
        }

        @Nullable
        private Network active() {
            try {
                return com.liskovsoft.sharedutils.helpers.NetworkCompat.getActiveNetwork(mCm);
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** Makes {@code network} the reported default: onAvailable then its capabilities. */
        private void promote(Network network) {
            mDefault = network;
            mTarget.onAvailable(network);
            NetworkCapabilities caps = null;
            LinkProperties props = null;
            try {
                caps = mCm.getNetworkCapabilities(network);
                props = mCm.getLinkProperties(network);
            } catch (RuntimeException ignored) {
            }
            if (caps != null) {
                mTarget.onCapabilitiesChanged(network, caps);
            }
            if (props != null) {
                mTarget.onLinkPropertiesChanged(network, props);
            }
        }

        @Override
        public synchronized void onAvailable(@NonNull Network network) {
            if (mCancelled) {
                return;
            }
            if (network.equals(active()) && !network.equals(mDefault)) {
                promote(network);
            }
        }

        @Override
        public synchronized void onCapabilitiesChanged(@NonNull Network network, @NonNull NetworkCapabilities caps) {
            if (mCancelled) {
                return;
            }
            if (network.equals(mDefault)) {
                mTarget.onCapabilitiesChanged(network, caps);
            } else if (network.equals(active())) {
                promote(network);
            }
        }

        @Override
        public synchronized void onLinkPropertiesChanged(@NonNull Network network, @NonNull LinkProperties props) {
            if (mCancelled) {
                return;
            }
            if (network.equals(mDefault)) {
                mTarget.onLinkPropertiesChanged(network, props);
            } else if (network.equals(active())) {
                promote(network);
            }
        }

        @Override
        public synchronized void onLosing(@NonNull Network network, int maxMsToLive) {
            if (!mCancelled && network.equals(mDefault)) {
                mTarget.onLosing(network, maxMsToLive);
            }
        }

        @Override
        public synchronized void onLost(@NonNull Network network) {
            if (mCancelled) {
                return;
            }
            if (network.equals(mDefault)) {
                mDefault = null;
                mTarget.onLost(network);
                Network next = active();
                if (next != null && !next.equals(network)) {
                    promote(next);
                }
            }
        }
    }

    // ---------------------------------------------------------------- locale

    /** {@code configuration.getLocales().get(0)} (API 24). */
    @SuppressWarnings("deprecation")
    public static Locale primaryLocale(@NonNull Configuration configuration) {
        if (N) {
            return configuration.getLocales().get(0);
        }
        return configuration.locale != null ? configuration.locale : Locale.getDefault();
    }

    // ---------------------------------------------------------------- process start

    /** {@link android.os.Process#getStartElapsedRealtime()} (API 24); /proc/self/stat on API 23. */
    public static long processStartElapsedRealtime() {
        if (N) {
            return android.os.Process.getStartElapsedRealtime();
        }
        synchronized (ApiCompat.class) {
            if (sStartElapsed < 0) {
                sStartElapsed = readProcStartElapsed();
            }
            return sStartElapsed;
        }
    }

    /** {@link android.os.Process#getStartUptimeMillis()} (API 24). */
    public static long processStartUptimeMillis() {
        if (N) {
            return android.os.Process.getStartUptimeMillis();
        }
        // Deep sleep since process start is not counted by uptime; the gap is the same offset.
        long sleep = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
        return Math.max(0, processStartElapsedRealtime() - sleep);
    }

    private static long readProcStartElapsed() {
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/self/stat"))) {
            String line = reader.readLine();
            // Fields after the parenthesized command name; starttime is field 22 overall.
            String rest = line.substring(line.lastIndexOf(')') + 2);
            String[] fields = rest.split(" ");
            long ticks = Long.parseLong(fields[19]);
            return ticks * 1000L / 100L; // USER_HZ is 100 on Android
        } catch (Throwable e) {
            return SystemClock.elapsedRealtime();
        }
    }
}
