/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.AccessNetworkConstants.AccessNetworkType;
import android.telephony.CellSignalStrength;
import android.telephony.CellSignalStrengthLte;
import android.telephony.CellSignalStrengthNr;
import android.telephony.PhysicalChannelConfig;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.preference.CheckBoxPreference;
import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.PreferenceCategory;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.PreferenceScreen;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Band lock page, per SIM: mode (off / auto / manual), the Auto goal and plan, manual bands,
 * network type, 5G mode, what the modem uses now, and recent activity. Settings are saved in
 * BandPlan's prefs; BandAuto applies them (now and after every reboot).
 */
public class BandLockFragment extends PreferenceFragmentCompat {

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private List<SubscriptionInfo> mSubs = new ArrayList<>();
    private int mSubId = SubscriptionManager.INVALID_SUBSCRIPTION_ID;
    private int mSlot;

    private ListPreference mSim, mMode, mGoal, mType, mNr;
    private Preference mPlan, mApply, mNow, mLog;
    private PreferenceCategory mAutoCat, mManualCat;
    private androidx.preference.SwitchPreferenceCompat mKnownOnly, mStandby;
    private final List<CheckBoxPreference> mBandBoxes = new ArrayList<>();

    private TelephonyManager mTm;
    private NowCallback mNowCallback;
    private List<PhysicalChannelConfig> mChannels = new ArrayList<>();
    private SignalStrength mSignal;
    private final Runnable mLogRefresh = () -> mHandler.post(() -> {
        refreshLog();
        refreshPlan();
    });

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context c = getPreferenceManager().getContext();
        // Everything here is saved per SIM by hand, not under the preference keys.
        getPreferenceManager().setSharedPreferencesName(BandPlan.PREFS + "_ui");
        PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(c);
        setPreferenceScreen(screen);

        List<SubscriptionInfo> subs = c.getSystemService(SubscriptionManager.class)
                .getActiveSubscriptionInfoList();
        if (subs != null) {
            mSubs = subs;
        }
        if (mSubs.isEmpty()) {
            Preference none = new Preference(c);
            none.setSummary(R.string.band_no_sim);
            none.setSelectable(false);
            screen.addPreference(none);
            return;
        }

        mSim = list(c, R.string.band_sim, null, null);
        String[] simNames = new String[mSubs.size()];
        String[] simIds = new String[mSubs.size()];
        for (int i = 0; i < mSubs.size(); i++) {
            SubscriptionInfo info = mSubs.get(i);
            simNames[i] = getString(R.string.band_sim_entry, info.getSimSlotIndex() + 1,
                    info.getDisplayName());
            simIds[i] = String.valueOf(info.getSubscriptionId());
        }
        mSim.setEntries(simNames);
        mSim.setEntryValues(simIds);
        mSim.setVisible(mSubs.size() > 1);
        mSim.setOnPreferenceChangeListener((p, v) -> {
            selectSub(Integer.parseInt((String) v));
            return true;
        });
        screen.addPreference(mSim);

        PreferenceCategory lock = category(c, R.string.band_lock_category);
        screen.addPreference(lock);
        mMode = list(c, R.string.band_mode, new int[] { R.string.band_mode_off,
                R.string.band_mode_auto, R.string.band_mode_manual },
                new String[] { BandPlan.MODE_OFF, BandPlan.MODE_AUTO, BandPlan.MODE_MANUAL });
        mMode.setOnPreferenceChangeListener((p, v) -> {
            String mode = (String) v;
            if (BandPlan.MODE_MANUAL.equals(mode) && checkedBands().isEmpty()) {
                // nothing chosen yet: show the list, lock only on Apply
                showMode(mode);
                return true;
            }
            save("mode_", mode);
            showMode(mode);
            return true;
        });
        lock.addPreference(mMode);

        mAutoCat = category(c, R.string.band_auto_category);
        screen.addPreference(mAutoCat);
        mGoal = list(c, R.string.band_goal, new int[] { R.string.band_goal_speed,
                R.string.band_goal_balanced, R.string.band_goal_coverage,
                R.string.band_goal_battery },
                new String[] { BandPlan.GOAL_SPEED, BandPlan.GOAL_BALANCED,
                        BandPlan.GOAL_COVERAGE, BandPlan.GOAL_BATTERY });
        mGoal.setOnPreferenceChangeListener((p, v) -> {
            save("goal_", (String) v);
            mHandler.post(this::refreshPlan);
            return true;
        });
        mAutoCat.addPreference(mGoal);
        mPlan = info(c);
        mAutoCat.addPreference(mPlan);
        mKnownOnly = new androidx.preference.SwitchPreferenceCompat(c);
        mKnownOnly.setPersistent(false);
        mKnownOnly.setTitle(R.string.band_known_only);
        mKnownOnly.setSummary(R.string.band_known_only_summary);
        mKnownOnly.setOnPreferenceChangeListener((p, v) -> {
            BandPlan.prefs(requireContext()).edit()
                    .putBoolean(BandAuto.KEY_KNOWN_ONLY + mSubId, (Boolean) v).apply();
            BandAuto.sync(requireContext());
            return true;
        });
        mAutoCat.addPreference(mKnownOnly);
        mStandby = new androidx.preference.SwitchPreferenceCompat(c);
        mStandby.setPersistent(false);
        mStandby.setTitle(R.string.band_standby);
        mStandby.setSummary(R.string.band_standby_summary);
        mStandby.setVisible(mSubs.size() > 1);
        mStandby.setOnPreferenceChangeListener((p, v) -> {
            BandPlan.prefs(requireContext()).edit()
                    .putBoolean(BandAuto.KEY_STANDBY_COVERAGE, (Boolean) v).apply();
            BandAuto.sync(requireContext());
            return true;
        });
        mAutoCat.addPreference(mStandby);

        mManualCat = category(c, R.string.band_manual_category);
        screen.addPreference(mManualCat);
        mApply = new Preference(c);
        mApply.setTitle(R.string.band_apply);
        mApply.setSummary(R.string.band_apply_summary);
        mApply.setOnPreferenceClickListener(p -> {
            applyManual(false);
            return true;
        });
        mManualCat.addPreference(mApply);
        PreferenceCategory group = null;
        for (BandEntry e : BandCatalog.buildAll()) {
            if (e.isHeader) {
                group = category(c, 0);
                group.setTitle(e.label.replace("▼", "").trim());
                screen.addPreference(group);
                continue;
            }
            CheckBoxPreference box = new CheckBoxPreference(c);
            box.setKey(e.rat + ":" + e.bandNum);
            box.setPersistent(false);
            box.setTitle(e.label);
            box.setSummary(e.freqHint);
            group.addPreference(box);
            mBandBoxes.add(box);
        }

        PreferenceCategory radio = category(c, R.string.band_network_category);
        screen.addPreference(radio);
        mType = list(c, R.string.band_type, new int[] { R.string.band_type_all,
                R.string.band_type_nr_lte, R.string.band_type_lte },
                BandPlan.TYPES.toArray(new String[0]));
        mType.setOnPreferenceChangeListener((p, v) -> {
            save("type_", (String) v);
            return true;
        });
        radio.addPreference(mType);
        mNr = list(c, R.string.band_nr, new int[] { R.string.band_nr_auto, R.string.band_nr_nsa,
                R.string.band_nr_sa },
                new String[] { String.valueOf(QtiNr.COMBINED), String.valueOf(QtiNr.NSA),
                        String.valueOf(QtiNr.SA) });
        mNr.setOnPreferenceChangeListener((p, v) -> {
            BandPlan.prefs(requireContext()).edit()
                    .putInt("nr_" + mSubId, Integer.parseInt((String) v)).apply();
            BandAuto.sync(requireContext());
            return true;
        });
        radio.addPreference(mNr);

        PreferenceCategory now = category(c, R.string.band_now_category);
        screen.addPreference(now);
        mNow = info(c);
        now.addPreference(mNow);
        PreferenceCategory activity = category(c, R.string.dual_wifi_activity);
        screen.addPreference(activity);
        mLog = info(c);
        activity.addPreference(mLog);

        int dataSub = SubscriptionManager.getDefaultDataSubscriptionId();
        int first = mSubs.get(0).getSubscriptionId();
        for (SubscriptionInfo info : mSubs) {
            if (info.getSubscriptionId() == dataSub) {
                first = dataSub;
            }
        }
        selectSub(first);
    }

    private ListPreference list(Context c, int title, int[] entries, String[] values) {
        ListPreference p = new ListPreference(c);
        p.setPersistent(false);
        p.setTitle(title);
        p.setDialogTitle(title);
        p.setSummaryProvider(ListPreference.SimpleSummaryProvider.getInstance());
        if (entries != null) {
            CharSequence[] e = new CharSequence[entries.length];
            for (int i = 0; i < entries.length; i++) {
                e[i] = getString(entries[i]);
            }
            p.setEntries(e);
            p.setEntryValues(values);
        }
        return p;
    }

    private static PreferenceCategory category(Context c, int title) {
        PreferenceCategory p = new PreferenceCategory(c);
        if (title != 0) {
            p.setTitle(title);
        }
        return p;
    }

    private static Preference info(Context c) {
        Preference p = new Preference(c);
        p.setSelectable(false);
        p.setPersistent(false);
        return p;
    }

    private void save(String prefix, String value) {
        BandPlan.prefs(requireContext()).edit().putString(prefix + mSubId, value).apply();
        BandAuto.sync(requireContext());
    }

    private void selectSub(int subId) {
        Context c = requireContext();
        mSubId = subId;
        for (SubscriptionInfo info : mSubs) {
            if (info.getSubscriptionId() == subId) {
                mSlot = info.getSimSlotIndex();
            }
        }
        mSim.setValue(String.valueOf(subId));
        mMode.setValue(BandPlan.mode(c, subId));
        mGoal.setValue(BandPlan.goal(c, subId));
        mType.setValue(BandPlan.networkType(c, subId));
        mNr.setValue(String.valueOf(BandPlan.nrMode(c, subId)));
        mKnownOnly.setChecked(BandPlan.prefs(c).getBoolean(BandAuto.KEY_KNOWN_ONLY + subId, false));
        mStandby.setChecked(BandPlan.prefs(c).getBoolean(BandAuto.KEY_STANDBY_COVERAGE, true));
        Set<String> manual = BandPlan.manualBands(c, subId);
        for (CheckBoxPreference box : mBandBoxes) {
            box.setChecked(manual.contains(box.getKey()));
        }
        showMode(BandPlan.mode(c, subId));
        refreshPlan();
        listenNow();
    }

    private void showMode(String mode) {
        boolean manual = BandPlan.MODE_MANUAL.equals(mode);
        mAutoCat.setVisible(BandPlan.MODE_AUTO.equals(mode));
        mManualCat.setVisible(manual);
        for (CheckBoxPreference box : mBandBoxes) {
            box.getParent().setVisible(manual);
        }
    }

    private Set<String> checkedBands() {
        Set<String> out = new TreeSet<>();
        for (CheckBoxPreference box : mBandBoxes) {
            if (box.isChecked()) {
                out.add(box.getKey());
            }
        }
        return out;
    }

    private void refreshPlan() {
        String mccMnc = mTmFor(mSubId).getSimOperator();
        BandPlan.Operator op = BandPlan.operator(mccMnc);
        if (op == null) {
            mPlan.setSummary(getString(R.string.band_plan_unknown, mccMnc));
            return;
        }
        Set<String> bands = BandPlan.seed(op, BandPlan.goal(requireContext(), mSubId));
        String why = BandAuto.explain(mSubId);
        mPlan.setSummary(getString(R.string.band_plan, op.name, BandAuto.label(bands))
                + (TextUtils.isEmpty(why) ? "" : "\n" + why));
    }

    private TelephonyManager mTmFor(int subId) {
        return requireContext().getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
    }

    /** Apply in Manual mode: save, lock, and restart the radio so the modem moves now. */
    private void applyManual(boolean voiceConfirmed) {
        Set<String> bands = checkedBands();
        if (bands.isEmpty()) {
            mApply.setSummary(R.string.band_apply_none);
            return;
        }
        boolean voice = false;
        for (String k : bands) {
            voice |= !k.startsWith(AccessNetworkType.NGRAN + ":");
        }
        if (!voice && !voiceConfirmed) {
            new AlertDialog.Builder(requireContext())
                    .setTitle(R.string.band_voice_title)
                    .setMessage(R.string.band_voice_message)
                    .setPositiveButton(R.string.band_voice_apply, (d, w) -> applyManual(true))
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
            return;
        }
        BandPlan.prefs(requireContext()).edit()
                .putStringSet("bands_" + mSubId, bands)
                .putString("mode_" + mSubId, BandPlan.MODE_MANUAL)
                .apply();
        BandAuto.sync(requireContext());
        TelephonyManager tm = mTmFor(mSubId);
        tm.setRadioPower(false);
        mHandler.postDelayed(() -> tm.setRadioPower(true), 1500);
        mApply.setSummary(getString(R.string.band_apply_done, BandAuto.label(bands)));
    }

    // ---- what the modem uses now

    private class NowCallback extends TelephonyCallback implements
            TelephonyCallback.PhysicalChannelConfigListener,
            TelephonyCallback.SignalStrengthsListener {
        @Override
        public void onPhysicalChannelConfigChanged(@NonNull List<PhysicalChannelConfig> configs) {
            mChannels = configs;
            refreshNow();
        }

        @Override
        public void onSignalStrengthsChanged(@NonNull SignalStrength signal) {
            mSignal = signal;
            refreshNow();
        }
    }

    private void listenNow() {
        stopNow();
        if (!isResumed()) {
            return;
        }
        mTm = mTmFor(mSubId);
        mNowCallback = new NowCallback();
        mChannels = new ArrayList<>();
        mSignal = null;
        mTm.registerTelephonyCallback(requireContext().getMainExecutor(), mNowCallback);
        refreshNow();
    }

    private void stopNow() {
        if (mTm != null && mNowCallback != null) {
            mTm.unregisterTelephonyCallback(mNowCallback);
        }
        mNowCallback = null;
    }

    private void refreshNow() {
        List<String> parts = new ArrayList<>();
        for (PhysicalChannelConfig cfg : mChannels) {
            int band = cfg.getBand();
            if (band <= 0) {
                continue;
            }
            boolean nr = cfg.getNetworkType() == TelephonyManager.NETWORK_TYPE_NR;
            boolean primary = cfg.getConnectionStatus()
                    == PhysicalChannelConfig.CONNECTION_PRIMARY_SERVING;
            parts.add((nr ? "n" : "B") + band + (primary ? " ●" : ""));
        }
        String bands = parts.isEmpty() ? getString(R.string.band_now_idle)
                : TextUtils.join(", ", parts);
        String signal = "";
        if (mSignal != null) {
            for (CellSignalStrength s : mSignal.getCellSignalStrengths()) {
                if (s instanceof CellSignalStrengthNr) {
                    signal += " · 5G " + ((CellSignalStrengthNr) s).getSsRsrp() + " dBm";
                } else if (s instanceof CellSignalStrengthLte) {
                    signal += " · 4G " + ((CellSignalStrengthLte) s).getRsrp() + " dBm";
                }
            }
        }
        mNow.setSummary(bands + signal);
    }

    private void refreshLog() {
        List<String> log = BandAuto.log();
        mLog.setSummary(log.isEmpty() ? getString(R.string.dual_wifi_activity_empty)
                : TextUtils.join("\n", log));
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mSubs.isEmpty()) {
            return;
        }
        BandAuto.addListener(mLogRefresh);
        refreshLog();
        listenNow();
    }

    @Override
    public void onPause() {
        BandAuto.removeListener(mLogRefresh);
        stopNow();
        super.onPause();
    }
}
