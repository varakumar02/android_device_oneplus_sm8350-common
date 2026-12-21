/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.telephony.AccessNetworkConstants.AccessNetworkType;
import android.telephony.CellIdentity;
import android.telephony.CellIdentityLte;
import android.telephony.CellIdentityNr;
import android.telephony.NetworkRegistrationInfo;
import android.telephony.ServiceState;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

/**
 * Keeps every SIM's band lock applied: the modem forgets it at reboot, and Auto picks bands from
 * the operator and from what was measured in this area.
 * - Changes made on the page go in at once; Auto's own later changes wait for the screen to be
 *   off, so a call or a page load is never cut by the switch.
 * - Safety net: a SIM left without 4G/5G service by a lock gets the lock removed (Auto also leaves that
 *   set out in this area for a day).
 * - Learning: per area, signal per band (at most every 30 s) and, on the data SIM, speed while
 *   data is busy. It runs in every mode, so Auto knows the area when it is turned on.
 */
public class BandAuto extends Service {

    private static final String TAG = "BandAuto";
    private static final long SAFETY_MS = 30_000;
    private static final long SAMPLE_MS = 30_000;
    private static final long SAVE_MS = 10 * 60_000;
    private static final long BUSY_KBPS = 200;   // below: data idle, no speed sample
    private static final long BAD_MS = 24 * 3600_000L;

    private static BandAuto sInstance;   // main thread only

    /** Per subscription, the bands Auto is using; read by the page. */
    private static final Map<Integer, Set<String>> sAuto =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Per subscription, the lock the modem has now. */
    private static final Map<Integer, Set<String>> sLocked =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Waiting for the modem's answer to a change made on the page. */
    private static final Map<Integer, Consumer<Boolean>> sPending =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Per subscription: what is applied and the area it is in. */
    private static final class Sub {
        final int id, slot;
        final TelephonyManager tm;
        TelephonyCallback callback;
        Set<String> applied;          // null = nothing applied by us yet
        ServiceState state;
        String area;                  // "mccmnc:tac", null while unknown
        Runnable safety;
        long lastSample, lastBytes;
        long changedAt;               // wall clock of the last change the modem took

        Sub(int id, int slot, TelephonyManager tm) {
            this.id = id;
            this.slot = slot;
            this.tm = tm;
        }
    }

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Map<Integer, Sub> mSubs = new HashMap<>();
    private SubscriptionManager.OnSubscriptionsChangedListener mSubListener;
    private ScreenListener mScreen;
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

    /** Applies a change made on the page; {@code done} gets whether the modem took it. */
    static void sync(Context context, int subId, Consumer<Boolean> done) {
        sPending.put(subId, done);
        sync(context);
    }

    static boolean lockedWithoutNr(Context context, int subId) {
        Set<String> bands = sLocked.get(subId);
        if (bands == null && BandPlan.MODE_MANUAL.equals(BandPlan.mode(context, subId))) {
            bands = BandPlan.manualBands(context, subId);   // just started, about to be applied
        }
        return bands != null && !bands.isEmpty() && !BandPlan.hasRat(bands, BandPlan.NR);
    }

    private void setLocked(Sub s, Set<String> bands) {
        sLocked.put(s.id, bands);
        Smart5gService.refresh(this);
    }

    /** Auto's bands for a SIM: what it uses now, else what it would start with. */
    static Set<String> autoBands(Context context, int subId) {
        Set<String> now = sAuto.get(subId);
        return now != null ? now : BandPlan.seed(BandPlan.operator(
                context.getSystemService(TelephonyManager.class)
                        .createForSubscriptionId(subId).getSimOperator()));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mStats = new BandStats(this);
        sInstance = this;
        mHandler.postDelayed(mSave, SAVE_MS);
        mScreen = new ScreenListener(this, mHandler, on -> {
            if (on != mInteractive) {
                mInteractive = on;
                if (!on) {
                    updateAll();   // pending Auto changes go in now
                }
            }
        });
        mInteractive = mScreen.isOn();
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
        // A change from the page goes in at once, also in Auto.
        for (Sub s : mSubs.values()) {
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
        Smart5gService.refresh(this);   // no pause left over from before
        // New SIM (boot or swap): its saved settings go in now.
        BandPlan.applyNrMode(this, s.id, s.slot);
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
            TelephonyCallback.SignalStrengthsListener {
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
        public void onSignalStrengthsChanged(android.telephony.SignalStrength signal) {
            sample(mSub, signal);
        }
    }

    /** Records signal (and speed on the data SIM) for the primary band in this area. */
    private void sample(Sub s, android.telephony.SignalStrength signal) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (s.area == null || now - s.lastSample < SAMPLE_MS) {
            return;
        }
        // The serving cell, not PhysicalChannelConfig: this modem leaves the band out there.
        CellIdentity cell = servingCell(s.state);
        boolean nr = cell instanceof CellIdentityNr;
        String band = nr ? nrBand(s, (CellIdentityNr) cell)
                : cell instanceof CellIdentityLte ? lteBand((CellIdentityLte) cell) : null;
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

    /** The 4G/5G cell the SIM is registered on, or null. */
    static CellIdentity servingCell(ServiceState state) {
        if (state == null) {
            return null;
        }
        for (NetworkRegistrationInfo nri : state.getNetworkRegistrationInfoList()) {
            CellIdentity ci = nri.getCellIdentity();
            if (nri.getDomain() == NetworkRegistrationInfo.DOMAIN_PS
                    && (ci instanceof CellIdentityNr || ci instanceof CellIdentityLte)) {
                return ci;
            }
        }
        return null;
    }

    private static String nrBand(Sub s, CellIdentityNr cell) {
        int band = BandPlan.nrBand(cell, BandPlan.operator(s.tm.getSimOperator()));
        return band > 0 ? BandPlan.NR + ":" + band : null;
    }

    private static String lteBand(CellIdentityLte cell) {
        int band = BandCatalog.lteBand(cell.getEarfcn());
        return band > 0 ? BandPlan.LTE + ":" + band : null;
    }

    /** "mccmnc:tac" of the serving cell, or null. */
    private static String area(Sub s) {
        CellIdentity ci = servingCell(s.state);
        int tac = ci instanceof CellIdentityNr ? ((CellIdentityNr) ci).getTac()
                : ci instanceof CellIdentityLte ? ((CellIdentityLte) ci).getTac() : -1;
        return tac > 0 && tac != Integer.MAX_VALUE && !TextUtils.isEmpty(s.state.getOperatorNumeric())
                ? s.state.getOperatorNumeric() + ":" + tac : null;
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
        Set<String> bands = pick(s, new TreeMap<>());
        if (lostServiceHere(s, bands)) {
            bands = new TreeSet<>();
        }
        sAuto.put(s.id, bands);
        return bands;
    }

    /** What Auto would use here, and why per band. */
    private Set<String> pick(Sub s, Map<String, BandPlan.Why> why) {
        Set<String> bands = BandPlan.seed(BandPlan.operator(s.tm.getSimOperator()));
        // An operator that is not in the table: leave the choice to the modem.
        if (!bands.isEmpty() && s.area != null
                && mStats.samples(s.area) >= BandStats.KNOWN_SAMPLES) {
            return BandPlan.refine(bands, mStats.area(s.area), hour(), why);
        }
        for (String k : bands) {
            why.put(k, BandPlan.Why.OPERATOR);
        }
        return bands;
    }

    private static int hour() {
        return java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
    }

    /** Whether this set left the SIM without service here in the last day. */
    private boolean lostServiceHere(Sub s, Set<String> bands) {
        android.content.SharedPreferences p = BandPlan.prefs(this);
        return bands.equals(p.getStringSet("bad_" + s.area, null))
                && System.currentTimeMillis() - p.getLong("bad_at_" + s.area, 0) < BAD_MS;
    }

    /** What Auto uses for a SIM and why, for the page; null while the service is not up. */
    static String report(int subId) {
        BandAuto a = sInstance;
        Sub s = a == null ? null : a.mSubs.get(subId);
        return s == null ? null : a.report(s);
    }

    private String report(Sub s) {
        StringBuilder out = new StringBuilder();
        CellIdentity cell = servingCell(s.state);
        String now = cell instanceof CellIdentityNr ? nrBand(s, (CellIdentityNr) cell)
                : cell instanceof CellIdentityLte ? lteBand((CellIdentityLte) cell) : null;
        out.append(getString(R.string.band_auto_now, now == null ? "--" : label(Set.of(now))));

        BandPlan.Operator op = BandPlan.operator(s.tm.getSimOperator());
        if (op == null) {
            return out.append('\n').append(getString(R.string.band_auto_unknown_operator))
                    .toString();
        }
        int samples = s.area == null ? 0 : mStats.samples(s.area);
        out.append('\n').append(samples >= BandStats.KNOWN_SAMPLES
                ? getString(R.string.band_auto_known, samples)
                : getString(R.string.band_auto_learning, samples, BandStats.KNOWN_SAMPLES,
                        op.name));

        Map<String, BandPlan.Why> why = new TreeMap<>(java.util.Comparator.reverseOrder());
        Set<String> bands = pick(s, why);
        boolean lost = lostServiceHere(s, bands);
        if (lost) {
            out.append('\n').append(getString(R.string.band_auto_lost_service));
        }
        Map<String, BandStats.Band> stats = s.area == null ? new HashMap<>()
                : mStats.area(s.area);
        out.append('\n');
        for (Map.Entry<String, BandPlan.Why> e : why.entrySet()) {
            String k = e.getKey();
            out.append('\n').append(!lost && bands.contains(k) ? "\u2713 " : "\u2717 ")
                    .append(label(Set.of(k))).append(": ").append(getString(whyText(e.getValue())));
            BandStats.Band b = stats.get(k);
            if (b == null || b.n == 0) {
                out.append(", ").append(getString(R.string.band_auto_not_measured));
                continue;
            }
            out.append(", ").append(b.rsrp()).append(" dBm");
            long kbps = b.hourAvg(hour());
            if (kbps >= 0) {
                out.append(", ").append(getString(R.string.band_auto_speed, kbps / 1000f));
            }
        }
        if (BandPlan.MODE_AUTO.equals(BandPlan.mode(this, s.id))) {
            if (s.changedAt != 0) {
                out.append("\n\n").append(getString(R.string.band_auto_changed,
                        android.text.format.DateFormat.getTimeFormat(this)
                                .format(new java.util.Date(s.changedAt))));
            }
            if (s.applied != null && !s.applied.equals(lost ? new TreeSet<String>() : bands)) {
                out.append('\n').append(getString(R.string.band_auto_waiting));
            }
        }
        return out.toString();
    }

    private static int whyText(BandPlan.Why why) {
        switch (why) {
            case SEEN_HERE: return R.string.band_auto_why_seen;
            case FOR_CALLS: return R.string.band_auto_why_calls;
            case WEAK: return R.string.band_auto_why_weak;
            case SLOW: return R.string.band_auto_why_slow;
            default: return R.string.band_auto_why_operator;
        }
    }

    /** Applies the wanted set when it changed; Auto waits for the screen to be off. */
    private void update(Sub s, boolean now) {
        Consumer<Boolean> done = now ? sPending.remove(s.id) : null;
        Set<String> want = desired(s);
        if (done == null) {
            if (want.equals(s.applied)) {
                return;
            }
            if (s.applied == null && want.isEmpty()) {
                s.applied = want;   // never locked by us: nothing to undo
                return;
            }
        }
        boolean auto = BandPlan.MODE_AUTO.equals(BandPlan.mode(this, s.id));
        if (auto && !now && mInteractive) {
            return;   // next screen-off
        }
        Set<String> before = s.applied;
        s.applied = want;
        BandPlan.apply(this, s.id, want, getMainExecutor(), ok -> {
            Log.i(TAG, "sub " + s.id + (ok ? " locked to " : " modem refused ") + label(want));
            if (ok) {
                setLocked(s, want);
                s.changedAt = System.currentTimeMillis();
            } else {
                s.applied = before;
            }
            if (done != null) {
                done.accept(ok);
            }
            if (ok && !want.isEmpty()) {
                armSafety(s, want, auto);
            }
        });
    }

    private void armSafety(Sub s, Set<String> bands, boolean auto) {
        if (s.safety != null) {
            mHandler.removeCallbacks(s.safety);
        }
        s.safety = () -> {
            ServiceState st = s.tm.getServiceState();
            if (st != null && st.getState() == ServiceState.STATE_POWER_OFF) {
                mHandler.postDelayed(s.safety, SAFETY_MS);   // airplane mode: judge it later
                return;
            }
            s.safety = null;
            // Falling back to 2G or 3G is no success either, unless those bands are in the lock.
            boolean ok = servingCell(st) != null || (st != null
                    && st.getState() == ServiceState.STATE_IN_SERVICE
                    && (BandPlan.hasRat(bands, AccessNetworkType.UTRAN)
                    || BandPlan.hasRat(bands, AccessNetworkType.GERAN)));
            if (ok || !bands.equals(s.applied)) {
                return;
            }
            Log.w(TAG, "sub " + s.id + " no service on " + bands + ", unlocking");
            if (auto) {   // left out in this area for a day
                BandPlan.prefs(this).edit().putStringSet("bad_" + s.area, bands)
                        .putLong("bad_at_" + s.area, System.currentTimeMillis()).apply();
            } else {
                BandPlan.setMode(this, s.id, BandPlan.MODE_OFF);
            }
            Toast.makeText(this, R.string.network_bands_lock_removed, Toast.LENGTH_LONG).show();
            s.applied = new TreeSet<>();
            BandPlan.apply(this, s.id, s.applied, getMainExecutor(), done -> {
                setLocked(s, s.applied);
                // without a restart the modem stays on 2G
                if (s.tm.getCallState() == TelephonyManager.CALL_STATE_IDLE) {
                    s.tm.setRadioPower(false);
                    mHandler.postDelayed(() -> s.tm.setRadioPower(true), 1500);
                }
            });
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

    @Override
    public void onDestroy() {
        sInstance = null;
        mHandler.removeCallbacks(mSave);
        mStats.save();
        for (Sub s : mSubs.values()) {
            dropSub(s);
        }
        mSubs.clear();
        getSystemService(SubscriptionManager.class).removeOnSubscriptionsChangedListener(
                mSubListener);
        mScreen.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
