/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.TrafficStats;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.util.Log;

import androidx.preference.PreferenceManager;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Smart 5G: pauses 5G NR (allowed network types, POWER reason) while one of the user's rules
 * holds, and allows it again as soon as none does. Band lock uses the USER reason; telephony ANDs
 * the reasons, so the two never overwrite each other.
 *
 * Rules, each its own switch on the page:
 * - on Wi-Fi: the default network is validated Wi-Fi.
 * - battery saver is on.
 * - screen off and mobile data idle: screen off for a minute with little mobile traffic. A real
 *   download while the screen is off brings 5G back; background pings do not.
 *
 * Telephony saves the pause, so it outlives this service: every start sends the current answer
 * again, also for a SIM that loads later (after a reboot).
 *
 * The screen state comes from a DisplayListener: SCREEN_ON/OFF broadcasts to this process are
 * deferred once the screen is off, which kept 5G paused for a while after unlocking.
 */
public class Smart5gService extends Service {

    private static final String TAG = "Smart5g";
    public static final String KEY = "smart_5g";
    public static final String KEY_WIFI = "smart_5g_wifi";
    public static final String KEY_SAVER = "smart_5g_saver";
    public static final String KEY_SCREEN = "smart_5g_screen";

    private static final long SAMPLE_MS = 30_000;
    private static final long SCREEN_IDLE_MS = 60_000;
    // ponytail: fixed thresholds over a 30 s sample; tune here if downloads still stay on LTE.
    private static final long IDLE_BYTES = 256 * 1024;      // below: idle
    private static final long BUSY_BYTES = 2 * 1024 * 1024; // above: a real download
    private static final int LOG_SIZE = 8;

    /** Why 5G is paused, or null while it is allowed. Read by the page. */
    private static volatile String sReason;
    private static volatile boolean sRunning;
    private static final List<String> sLog = new ArrayList<>();
    private static final CopyOnWriteArraySet<Runnable> sListeners = new CopyOnWriteArraySet<>();

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private DisplayManager.DisplayListener mDisplayListener;
    private ConnectivityManager.NetworkCallback mDefaultCallback;
    private SubscriptionManager.OnSubscriptionsChangedListener mSubListener;
    private boolean mOnWifi;
    private long mScreenOffAt;
    private boolean mDataBusy;
    private long mLastBytes;
    private Boolean mApplied;

    private final BroadcastReceiver mSaverReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            evaluate();
        }
    };

    private final Runnable mSample = new Runnable() {
        @Override
        public void run() {
            long bytes = mobileBytes();
            long used = bytes - mLastBytes;
            mLastBytes = bytes;
            // Hysteresis: in between the two thresholds keeps the last state.
            if (used > BUSY_BYTES) {
                mDataBusy = true;
            } else if (used < IDLE_BYTES) {
                mDataBusy = false;
            }
            evaluate();
            if (mScreenOffAt != 0) {
                mHandler.postDelayed(this, SAMPLE_MS);
            }
        }
    };

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY, false);
    }

    /** Null while 5G is allowed, else the reason it is paused. */
    public static String reason() {
        return sReason;
    }

    public static boolean running() {
        return sRunning;
    }

    /** Recent switches, newest first. */
    public static List<String> log() {
        synchronized (sLog) {
            return new ArrayList<>(sLog);
        }
    }

    public static void addListener(Runnable r) {
        sListeners.add(r);
    }

    public static void removeListener(Runnable r) {
        sListeners.remove(r);
    }

    /** Starts the service, makes it re-read the rules, or stops it, to match the settings. */
    public static void sync(Context context) {
        Intent intent = new Intent(context, Smart5gService.class);
        if (isEnabled(context)) {
            context.startService(intent);
        } else {
            context.stopService(intent);
            setNrAllowed(context, true);
        }
    }

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    private static long mobileBytes() {
        return TrafficStats.getMobileRxBytes() + TrafficStats.getMobileTxBytes();
    }

    /** Sends the current answer again, after a band lock changed. */
    static void refresh(Context context) {
        setNrAllowed(context, sReason == null);
    }

    static void setNrAllowed(Context context, boolean allowed) {
        SubscriptionManager sm = context.getSystemService(SubscriptionManager.class);
        TelephonyManager tm = context.getSystemService(TelephonyManager.class);
        List<SubscriptionInfo> subs = sm != null ? sm.getActiveSubscriptionInfoList() : null;
        if (subs == null || tm == null) {
            return;
        }
        for (SubscriptionInfo info : subs) {
            TelephonyManager sub = tm.createForSubscriptionId(info.getSubscriptionId());
            long mask = sub.getAllowedNetworkTypesForReason(
                    TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER);
            // The modem leaves network types that a band lock does not name alone: a lock without
            // 5G bands has to turn 5G off here.
            boolean nr = allowed
                    && !BandAuto.lockedWithoutNr(context, info.getSubscriptionId());
            long wanted = nr ? mask | TelephonyManager.NETWORK_TYPE_BITMASK_NR
                    : mask & ~TelephonyManager.NETWORK_TYPE_BITMASK_NR;
            if (wanted != mask) {
                sub.setAllowedNetworkTypesForReason(
                        TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_POWER, wanted);
                Log.i(TAG, "sub " + info.getSubscriptionId() + " NR " + (nr ? "on" : "off"));
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
        PowerManager pm = getSystemService(PowerManager.class);

        mDisplayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayChanged(int displayId) {
                onScreen(pm.isInteractive());
            }

            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }
        };
        getSystemService(DisplayManager.class).registerDisplayListener(mDisplayListener, mHandler);
        onScreen(pm.isInteractive());

        mDefaultCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                mOnWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                evaluate();
            }

            @Override
            public void onLost(Network network) {
                mOnWifi = false;
                evaluate();
            }
        };
        getSystemService(ConnectivityManager.class)
                .registerDefaultNetworkCallback(mDefaultCallback, mHandler);
        // the callback comes later; know it now, so 5G is not turned on for a moment
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        mOnWifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        registerReceiver(mSaverReceiver,
                new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), null, mHandler,
                Context.RECEIVER_NOT_EXPORTED);
        mSubListener = new SubscriptionManager.OnSubscriptionsChangedListener() {
            @Override
            public void onSubscriptionsChanged() {
                if (sRunning && mApplied != null) {
                    setNrAllowed(Smart5gService.this, mApplied);   // no-op when already so
                }
            }
        };
        getSystemService(SubscriptionManager.class)
                .addOnSubscriptionsChangedListener(getMainExecutor(), mSubListener);
    }

    private void onScreen(boolean on) {
        if (on) {
            if (mScreenOffAt == 0) {
                return;
            }
            mScreenOffAt = 0;
            mHandler.removeCallbacks(mSample);
        } else {
            if (mScreenOffAt != 0) {
                return;
            }
            mScreenOffAt = SystemClock.elapsedRealtime();
            mDataBusy = false;
            mLastBytes = mobileBytes();
            mHandler.postDelayed(mSample, SCREEN_IDLE_MS);
        }
        evaluate();
    }

    /** Decides from the current inputs; changes the modem only when the answer changes. */
    private void evaluate() {
        if (!sRunning) {
            return;   // a callback that was already queued when the service stopped
        }
        SharedPreferences p = prefs(this);
        String reason = null;
        if (mOnWifi && p.getBoolean(KEY_WIFI, true)) {
            reason = getString(R.string.smart_5g_reason_wifi);
        } else if (p.getBoolean(KEY_SAVER, true)
                && getSystemService(PowerManager.class).isPowerSaveMode()) {
            reason = getString(R.string.smart_5g_reason_saver);
        } else if (p.getBoolean(KEY_SCREEN, true) && mScreenOffAt != 0 && !mDataBusy
                && SystemClock.elapsedRealtime() - mScreenOffAt >= SCREEN_IDLE_MS) {
            reason = getString(R.string.smart_5g_reason_screen);
        }
        boolean allowed = reason == null;
        if (mApplied == null || mApplied != allowed) {
            // the first "5G on" at start is not a switch, keep it out of the log
            if (mApplied != null || !allowed) {
                addLog(allowed ? getString(R.string.smart_5g_log_on)
                        : getString(R.string.smart_5g_log_off, reason));
            }
            mApplied = allowed;
            setNrAllowed(this, allowed);
        }
        if (!Objects.equals(sReason, reason)) {
            sReason = reason;
            notifyListeners();
        }
    }

    private void addLog(String s) {
        Log.i(TAG, s);
        synchronized (sLog) {
            sLog.add(0, DateFormat.getTimeFormat(this).format(new Date()) + "  " + s);
            while (sLog.size() > LOG_SIZE) {
                sLog.remove(sLog.size() - 1);
            }
        }
        notifyListeners();
    }

    private static void notifyListeners() {
        for (Runnable r : sListeners) {
            r.run();
        }
    }

    @Override
    public void onDestroy() {
        mHandler.removeCallbacks(mSample);
        getSystemService(DisplayManager.class).unregisterDisplayListener(mDisplayListener);
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(mDefaultCallback);
        getSystemService(SubscriptionManager.class)
                .removeOnSubscriptionsChangedListener(mSubListener);
        unregisterReceiver(mSaverReceiver);
        sRunning = false;
        sReason = null;
        refresh(this);
        notifyListeners();
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        evaluate();   // the rules may have changed
        notifyListeners();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
