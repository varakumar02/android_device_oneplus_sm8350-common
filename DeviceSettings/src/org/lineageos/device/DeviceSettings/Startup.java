/*
 * Copyright (C) 2018-2022 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.lineageos.device.DeviceSettings;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.ContentResolver;
import android.content.Intent;
import android.provider.Settings;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Startup extends BroadcastReceiver {

    private static final String TAG = "DeviceSettingsStartup";

    private static final String ACTION_INITIALIZE =
            "lineageos.intent.action.INITIALIZE_LINEAGE_HARDWARE";

    private static final ExecutorService sExecutor = Executors.newSingleThreadExecutor();

    // OplusCamera's COUI widgets draw their blur and stroke effects only when
    // these two system settings are 1; nothing else on this ROM creates them.
    private static final String[] MATERIAL_EFFECT_SETTINGS = {
            "system_material_blur_enable",
            "system_material_stroke_enable",
    };

    private static void initMaterialEffectSettings(Context context) {
        final ContentResolver resolver = context.getContentResolver();
        for (String key : MATERIAL_EFFECT_SETTINGS) {
            if (Settings.System.getString(resolver, key) == null) {
                Settings.System.putInt(resolver, key, 1);
            }
        }
    }

    /** Starts every service whose setting is on; one that runs already just re-reads it. */
    static void startServices(Context context) {
        org.lineageos.device.DeviceSettings.iris.IrisMemcService.sync(context);
        org.lineageos.device.DeviceSettings.display.LtpoService.sync(context);
        org.lineageos.device.DeviceSettings.network.Smart5gService.sync(context);
        org.lineageos.device.DeviceSettings.bluetooth.CodecLockService.sync(context);
        org.lineageos.device.DeviceSettings.network.BandAuto.sync(context);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        final String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            // The dock needs an unlocked user; hardware settings were restored by
            // INITIALIZE_LINEAGE_HARDWARE already.
            org.lineageos.device.DeviceSettings.dock.SmartDockService.restoreState(context);
            return;
        }
        if (!ACTION_INITIALIZE.equals(action)) {
            return;
        }

        Log.i(TAG, "Startup broadcast received: " + action);
        final PendingResult pendingResult = goAsync();

        sExecutor.execute(() -> {
            try {
                DeviceSettings.restoreFastChargeSetting(context);
                DeviceSettings.restoreVibStrengthSetting(context);
                DeviceSettings.restoreVideoEnhance(context);
                startServices(context);
                org.lineageos.device.DeviceSettings.network.DualWifi.apply(context);
                // "Apps on mobile data" is gone: give apps it moved back to the default network.
                if (!android.net.ConnectivitySettingsManager.getMobileDataPreferredUids(context).isEmpty()) {
                    android.net.ConnectivitySettingsManager.setMobileDataPreferredUids(context,
                            java.util.Collections.emptySet());
                }
                initMaterialEffectSettings(context);
                org.lineageos.device.DeviceSettings.audioshare.SeparateAppSoundManager.getInstance(context).updateRouting();

                android.os.UserManager userManager = context.getSystemService(android.os.UserManager.class);
                if (userManager == null || userManager.isUserUnlocked()) {
                    org.lineageos.device.DeviceSettings.dock.SmartDockService.restoreState(context);
                }
            } catch (Exception e) {
                Log.e(TAG, "Failed to restore hardware settings during startup", e);
            } finally {
                pendingResult.finish();
            }
        });
    }
}
