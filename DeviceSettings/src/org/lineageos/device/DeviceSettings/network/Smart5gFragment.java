/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;

import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import org.lineageos.device.DeviceSettings.R;

import java.util.List;

/** Smart 5G page: switch, why 5G is on or paused right now, the rules, recent switches. */
public class Smart5gFragment extends PreferenceFragmentCompat {

    private static final String[] KEYS = { Smart5gService.KEY, Smart5gService.KEY_WIFI,
            Smart5gService.KEY_SCREEN, Smart5gService.KEY_SAVER };

    private Preference mStatus, mLog;
    private final Runnable mRefresh = () -> {
        if (getActivity() != null) {
            getActivity().runOnUiThread(this::refresh);
        }
    };

    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        addPreferencesFromResource(R.xml.smart_5g_preferences);
        mStatus = findPreference("smart_5g_status");
        mLog = findPreference("smart_5g_log");
        Context app = requireContext().getApplicationContext();
        for (String key : KEYS) {
            findPreference(key).setOnPreferenceChangeListener((pref, value) -> {
                // after the new value is saved
                getListView().post(() -> Smart5gService.sync(app));
                return true;
            });
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        requireActivity().setTitle(R.string.smart_5g_title);
        Smart5gService.addListener(mRefresh);
        refresh();
    }

    @Override
    public void onPause() {
        Smart5gService.removeListener(mRefresh);
        super.onPause();
    }

    private void refresh() {
        String reason = Smart5gService.reason();
        String band = Smart5gService.connectedBand(requireContext());
        if (BandPlan.tileBlocksNr(requireContext())) {
            mStatus.setSummary(R.string.smart_5g_status_tile);
        } else if (reason != null) {
            mStatus.setSummary(getString(R.string.smart_5g_status_paused, reason));
        } else if (band != null) {
            mStatus.setSummary(getString(R.string.smart_5g_status_connected, band));
        } else {
            mStatus.setSummary(R.string.smart_5g_status_allowed);
        }
        List<String> log = Smart5gService.log();
        mLog.setSummary(log.isEmpty() ? getString(R.string.dual_wifi_activity_empty)
                : TextUtils.join("\n", log));
    }
}
