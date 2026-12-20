/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.text.format.DateFormat;
import android.util.Log;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Keeps every SIM's band lock applied: the modem forgets it at reboot, and Auto picks bands
 * from the operator, the goal and (later) what was measured here.
 * - Manual locks are applied at once; Auto locks while the screen is off, so a call or a page
 *   load is never cut by the switch.
 * - Safety net: 30 s after a lock, a SIM without service gets its lock removed (Auto also
 *   remembers that set as bad for this area).
 * - Learning: per area, signal per band (at most every 30 s) and, on the data SIM, speed while
 *   data is busy; Auto drops bands that are weak here or slow at this hour (BandPlan.refine).
 * - Optional: lock only in known areas; the SIM not used for data gets Coverage bands.
 */
public class BandAuto extends Service {

    private static final String TAG = "BandAuto";
    private static final long SAFETY_MS = 30_000;
    private static final long SAMPLE_MS = 30_000;
    private static final long SAVE_MS = 10 * 60_000;
    private static final long BUSY_KBPS = 200;   // below: data idle, no speed sample

    public static final String KEY_KNOWN_ONLY = "known_only_";   // + subId
    public static final String KEY_STANDBY_COVERAGE = "standby_coverage";

    /** Per subscription, why Auto chose what it did; read by the page. */
    private static final Map<Integer, String> sExplain = new java.util.concurrent.ConcurrentHashMap<>();
    private static final int LOG_SIZE = 10;

    private static final List<String> sLog = new ArrayList<>();
    private static final CopyOnWriteArraySet<Runnable> sListeners = new CopyOnWriteArraySet<>();

    /** Per subscription: what is applied and the area it is in. */
    private static final class Sub {
        final int id, slot;
        final TelephonyManager tm;
        TelephonyCallback callback;
        Set<String> applied;          // null = nothing applied by us yet
        ServiceState state;
        String area;                  // "mccmnc:tac", null while unknown
        Runnable safety;
        boolean held;
        List<android.telephony.PhysicalChannelConfig> channels = new ArrayList<>();
        long lastSample, lastBytes;                 // safety net fired: no lock until the settings change

        Sub(int id, int slot, TelephonyManager tm) {
            this.id = id;
            this.slot = slot;
            this.tm = tm;
        }
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Map<Integer, Sub> mSubs = new HashMap<>();
    private SubscriptionManager.OnSubscriptionsChangedListener mSubListener;
    private DisplayManager.DisplayListener mDisplayListener;
    private boolean mInteractive = true;
    private BandStats mStats;
    private final Runnable mSave = new Runnable() {
        @Override
        public void run() {
            mStats.save();
            mHandler.postDelayed(this, SAVE_MS);
        }
    };

    /** Starts the service, or makes it re-read the settings. */
    public static void sync(Context context) {
        context.startService(new Intent(context, BandAuto.class));
    }

    public static List<String> log() {
        synchronized (sLog) {
            return new ArrayList<>(sLog);
        }
    }

    /** Auto's last reasoning for a SIM, or null. */
    public static String explain(int subId) {
        return sExplain.get(subId);
    }

    public static void addListener(Runnable r) {
        sListeners.add(r);
    }

    public static void removeListener(Runnable r) {
        sListeners.remove(r);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mStats = new BandStats(this);
        mHandler.postDelayed(mSave, SAVE_MS);
        PowerManager pm = getSystemService(PowerManager.class);
        mInteractive = pm.isInteractive();
        mDisplayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayChanged(int displayId) {
                boolean on = pm.isInteractive();
                if (on != mInteractive) {
                    mInteractive = on;
                    if (!on) {
                        updateAll();   // pending Auto changes go in now
                    }
                }
            }

            @Override
            public void onDisplayAdded(int displayId) {
            }

            @Override
            public void onDisplayRemoved(int displayId) {
            }
        };
        getSystemService(DisplayManager.class).registerDisplayListener(mDisplayListener,
                mHandler);
        mSubListener = new SubscriptionManager.OnSubscriptionsChangedListener() {
            @Override
            public void onSubscriptionsChanged() {
                refreshSubs();
            }
        };
        getSystemService(SubscriptionManager.class)
                .addOnSubscriptionsChangedListener(getMainExecutor(), mSubListener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        refreshSubs();
        // A settings change from the page: Manual goes in at once, Auto too (the user is
        // looking at the page and expects it).
        for (Sub s : mSubs.values()) {
            s.held = false;
            BandPlan.applyRadioSettings(this, s.id, s.slot);
            update(s, true);
        }
        return START_STICKY;
    }

    private void refreshSubs() {
        List<SubscriptionInfo> infos = getSystemService(SubscriptionManager.class)
                .getActiveSubscriptionInfoList();
        Set<Integer> live = new TreeSet<>();
        if (infos != null) {
            for (SubscriptionInfo info : infos) {
                live.add(info.getSubscriptionId());
                if (!mSubs.containsKey(info.getSubscriptionId())) {
                    addSub(info);
                }
            }
        }
        for (Integer id : new ArrayList<>(mSubs.keySet())) {
            if (!live.contains(id)) {
                dropSub(mSubs.remove(id));
            }
        }
    }

    private void addSub(SubscriptionInfo info) {
        TelephonyManager tm = getSystemService(TelephonyManager.class)
                .createForSubscriptionId(info.getSubscriptionId());
        Sub s = new Sub(info.getSubscriptionId(), info.getSimSlotIndex(), tm);
        s.callback = new SubCallback(s);
        try {
            tm.registerTelephonyCallback(getMainExecutor(), s.callback);
        } catch (RuntimeException e) {
            Log.w(TAG, "callback for sub " + s.id, e);
        }
        mSubs.put(s.id, s);
        // New SIM (boot or swap): its saved settings go in now.
        BandPlan.applyRadioSettings(this, s.id, s.slot);
        update(s, true);
    }

    private void dropSub(Sub s) {
        if (s == null) {
            return;
        }
        s.tm.unregisterTelephonyCallback(s.callback);
        if (s.safety != null) {
            mHandler.removeCallbacks(s.safety);
        }
    }

    private class SubCallback extends TelephonyCallback
            implements TelephonyCallback.ServiceStateListener,
            TelephonyCallback.PhysicalChannelConfigListener,
            TelephonyCallback.SignalStrengthsListener,
            TelephonyCallback.ActiveDataSubscriptionIdListener {
        private final Sub mSub;

        SubCallback(Sub sub) {
            mSub = sub;
        }

        @Override
        public void onServiceStateChanged(ServiceState state) {
            mSub.state = state;
            String area = area(mSub);
            if (area != null && !area.equals(mSub.area)) {
                mSub.area = area;
                update(mSub, false);
            }
        }

        @Override
        public void onPhysicalChannelConfigChanged(
                List<android.telephony.PhysicalChannelConfig> configs) {
            mSub.channels = configs;
        }

        @Override
        public void onSignalStrengthsChanged(android.telephony.SignalStrength signal) {
            sample(mSub, signal);
        }

        @Override
        public void onActiveDataSubscriptionIdChanged(int subId) {
            updateAll();   // the standby SIM may have changed
        }
    }

    /** Records signal (and speed on the data SIM) for the primary band in this area. */
    private void sample(Sub s, android.telephony.SignalStrength signal) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (s.area == null || now - s.lastSample < SAMPLE_MS) {
            return;
        }
        String band = null;
        boolean nr = false;
        for (android.telephony.PhysicalChannelConfig c : s.channels) {
            if (c.getConnectionStatus()
                    == android.telephony.PhysicalChannelConfig.CONNECTION_PRIMARY_SERVING
                    && c.getBand() > 0) {
                nr = c.getNetworkType() == TelephonyManager.NETWORK_TYPE_NR;
                band = (nr ? BandPlan.NR : BandPlan.LTE) + ":" + c.getBand();
            }
        }
        long bytes = android.net.TrafficStats.getMobileRxBytes()
                + android.net.TrafficStats.getMobileTxBytes();
        long dt = now - s.lastSample;
        // over a long gap the average says nothing about the band's speed
        long kbps = s.lastSample == 0 || dt > 3 * SAMPLE_MS ? 0 : (bytes - s.lastBytes) * 8 / dt;
        s.lastSample = now;
        s.lastBytes = bytes;
        if (band == null) {
            return;
        }
        int rsrp = Integer.MAX_VALUE;
        for (android.telephony.CellSignalStrength c : signal.getCellSignalStrengths()) {
            if (nr && c instanceof android.telephony.CellSignalStrengthNr) {
                rsrp = ((android.telephony.CellSignalStrengthNr) c).getSsRsrp();
            } else if (!nr && c instanceof android.telephony.CellSignalStrengthLte) {
                rsrp = ((android.telephony.CellSignalStrengthLte) c).getRsrp();
            }
        }
        if (rsrp != Integer.MAX_VALUE && rsrp != android.telephony.CellInfo.UNAVAILABLE) {
            mStats.addSignal(s.area, band, rsrp);
        }
        if (s.id == android.telephony.SubscriptionManager.getActiveDataSubscriptionId()
                && kbps >= BUSY_KBPS) {
            mStats.addSpeed(s.area, band, kbps,
                    java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY));
        }
    }

    /** "mccmnc:tac" of the serving cell, or null. */
    private static String area(Sub s) {
        ServiceState st = s.state;
        if (st == null || st.getOperatorNumeric() == null) {
            return null;
        }
        for (android.telephony.NetworkRegistrationInfo nri : st.getNetworkRegistrationInfoList()) {
            android.telephony.CellIdentity ci = nri.getCellIdentity();
            int tac = ci instanceof android.telephony.CellIdentityNr
                    ? ((android.telephony.CellIdentityNr) ci).getTac()
                    : ci instanceof android.telephony.CellIdentityLte
                            ? ((android.telephony.CellIdentityLte) ci).getTac() : -1;
            if (tac > 0 && tac != Integer.MAX_VALUE) {
                return st.getOperatorNumeric() + ":" + tac;
            }
        }
        return null;
    }

    private void updateAll() {
        for (Sub s : mSubs.values()) {
            update(s, false);
        }
    }

    /** Bands this SIM should be locked to now; empty = no lock. */
    Set<String> desired(Sub s) {
        String mode = BandPlan.mode(this, s.id);
        if (BandPlan.MODE_MANUAL.equals(mode)) {
            return BandPlan.manualBands(this, s.id);
        }
        if (!BandPlan.MODE_AUTO.equals(mode)) {
            return new TreeSet<>();
        }
        android.content.SharedPreferences p = BandPlan.prefs(this);
        String goal = BandPlan.goal(this, s.id);
        boolean standby = s.id != android.telephony.SubscriptionManager.getActiveDataSubscriptionId()
                && p.getBoolean(KEY_STANDBY_COVERAGE, true);
        if (standby) {
            goal = BandPlan.GOAL_COVERAGE;
        }
        BandPlan.Operator op = BandPlan.operator(s.tm.getSimOperator());
        Set<String> bands = BandPlan.seed(op, goal);
        List<String> why = new ArrayList<>();
        if (standby) {
            why.add(getString(org.lineageos.device.DeviceSettings.R.string.band_why_standby));
        }
        boolean known = s.area != null && mStats.samples(s.area) >= BandStats.KNOWN_SAMPLES;
        if (p.getBoolean(KEY_KNOWN_ONLY + s.id, false) && !known) {
            bands = new TreeSet<>();
            why.add(getString(org.lineageos.device.DeviceSettings.R.string.band_why_unknown_area));
        } else if (known && !bands.isEmpty()) {
            bands = BandPlan.refine(bands, mStats.area(s.area),
                    java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY), why);
        }
        if (s.area != null && bands.equals(p.getStringSet("bad_" + s.area, null))) {
            bands = new TreeSet<>();   // this set lost service here before
            why.add(getString(org.lineageos.device.DeviceSettings.R.string.band_why_bad));
        }
        sExplain.put(s.id, android.text.TextUtils.join("\n", why));
        return bands;
    }

    /** Applies the wanted set when it changed; Auto waits for the screen to be off. */
    private void update(Sub s, boolean now) {
        Set<String> want = s.held ? new TreeSet<>() : desired(s);
        if (want.equals(s.applied)) {
            return;
        }
        if (s.applied == null && want.isEmpty()) {
            s.applied = want;   // never locked by us: nothing to undo, stay quiet
            return;
        }
        boolean auto = BandPlan.MODE_AUTO.equals(BandPlan.mode(this, s.id));
        if (auto && !now && mInteractive) {
            return;   // next screen-off
        }
        s.applied = want;
        BandPlan.apply(this, s.id, want, getMainExecutor(), ok -> {
            if (!ok) {
                addLog(getString(org.lineageos.device.DeviceSettings.R.string.band_log_rejected,
                        s.slot + 1));
                return;
            }
            addLog(want.isEmpty()
                    ? getString(org.lineageos.device.DeviceSettings.R.string.band_log_unlocked,
                            s.slot + 1)
                    : getString(org.lineageos.device.DeviceSettings.R.string.band_log_locked,
                            s.slot + 1, label(want)));
            if (!want.isEmpty()) {
                armSafety(s, want, auto);
            }
        });
    }

    private void armSafety(Sub s, Set<String> bands, boolean auto) {
        if (s.safety != null) {
            mHandler.removeCallbacks(s.safety);
        }
        s.safety = () -> {
            s.safety = null;
            ServiceState st = s.tm.getServiceState();
            android.telephony.NetworkRegistrationInfo ps = st == null ? null
                    : st.getNetworkRegistrationInfo(
                            android.telephony.NetworkRegistrationInfo.DOMAIN_PS,
                            android.telephony.AccessNetworkConstants.TRANSPORT_TYPE_WWAN);
            boolean ok = st != null && (st.getState() == ServiceState.STATE_IN_SERVICE
                    || (ps != null && ps.isRegistered()));
            if (ok || !bands.equals(s.applied)) {
                return;
            }
            Log.w(TAG, "sub " + s.id + " no service on " + bands + ", unlocking");
            if (auto && s.area != null) {
                BandPlan.prefs(this).edit().putStringSet("bad_" + s.area, bands).apply();
            }
            s.held = true;
            s.applied = new TreeSet<>();
            BandPlan.apply(this, s.id, s.applied, getMainExecutor(), null);
            addLog(getString(org.lineageos.device.DeviceSettings.R.string.band_log_safety,
                    s.slot + 1));
        };
        mHandler.postDelayed(s.safety, SAFETY_MS);
    }

    /** "n78, B3, B40". */
    static String label(Set<String> bands) {
        StringBuilder b = new StringBuilder();
        for (String k : bands) {
            String[] p = k.split(":");
            if (b.length() > 0) {
                b.append(", ");
            }
            b.append(Integer.parseInt(p[0]) == BandPlan.NR ? "n" : "B").append(p[1]);
        }
        return b.toString();
    }

    private void addLog(String s) {
        Log.i(TAG, s);
        synchronized (sLog) {
            sLog.add(0, DateFormat.getTimeFormat(this).format(new Date()) + "  " + s);
            while (sLog.size() > LOG_SIZE) {
                sLog.remove(sLog.size() - 1);
            }
        }
        for (Runnable r : sListeners) {
            r.run();
        }
    }

    @Override
    public void onDestroy() {
        mHandler.removeCallbacks(mSave);
        mStats.save();
        for (Sub s : mSubs.values()) {
            dropSub(s);
        }
        mSubs.clear();
        getSystemService(SubscriptionManager.class).removeOnSubscriptionsChangedListener(
                mSubListener);
        getSystemService(DisplayManager.class).unregisterDisplayListener(mDisplayListener);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
