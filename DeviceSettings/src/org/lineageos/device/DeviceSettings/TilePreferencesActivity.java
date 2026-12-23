/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;

import org.lineageos.device.DeviceSettings.audioshare.AudioShareActivity;
import org.lineageos.device.DeviceSettings.audioshare.AudioShareTileService;
import org.lineageos.device.DeviceSettings.network.DualWifiActivity;
import org.lineageos.device.DeviceSettings.network.DualWifiTileService;

/**
 * Long press on any of this app's Quick Settings tiles: opens the screen of
 * the tile that was pressed (SystemUI names it in EXTRA_COMPONENT_NAME).
 */
public class TilePreferencesActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ComponentName tile = getIntent().getParcelableExtra(Intent.EXTRA_COMPONENT_NAME,
                ComponentName.class);
        String name = tile != null ? tile.getClassName() : "";
        Class<?> target = DeviceSettingsActivity.class; // MEMC and anything else
        if (name.equals(DualWifiTileService.class.getName())) {
            target = DualWifiActivity.class;
        } else if (name.equals(AudioShareTileService.class.getName())) {
            target = AudioShareActivity.class;
        }
        startActivity(new Intent(this, target));
        finish();
    }
}
