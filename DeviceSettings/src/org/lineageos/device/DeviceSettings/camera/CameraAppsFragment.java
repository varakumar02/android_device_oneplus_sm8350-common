/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.camera;

import android.Manifest;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.SystemProperties;

import androidx.preference.Preference;
import androidx.preference.PreferenceScreen;
import androidx.preference.SwitchPreferenceCompat;

import com.android.settingslib.widget.SettingsBasePreferenceFragment;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Picks the user apps that get the logical multi-camera (all rear lenses in
 * one) as camera 0. System apps are not listed: they pick the lenses themselves.
 */
public class CameraAppsFragment extends SettingsBasePreferenceFragment {

    public static final String PROP_ENABLED = "persist.sys.camera_logical_remap";
    private static final String PROP_APP = "persist.sys.camera_remap.";
    private static final String PROP_DEFAULTS = "ro.camera.logical_remap.packages";

    /** Same rule as cameraserver: the app's own choice, else the default list. */
    static boolean isPicked(String packageName) {
        String choice = SystemProperties.get(PROP_APP + packageName);
        if (!choice.isEmpty()) {
            return choice.equals("1");
        }
        return Arrays.asList(SystemProperties.get(PROP_DEFAULTS).split(",")).contains(packageName);
    }

    /**
     * Apps read the camera list once, so a running app would keep the old camera 0
     * and zoom range: stop it, it comes back with the new one at its next start.
     */
    static void restart(Context context, String packageName) {
        context.getSystemService(ActivityManager.class).forceStopPackage(packageName);
    }

    /** After the switch changes: restart every picked app. */
    public static void restartPickedApps(Context context) {
        for (ApplicationInfo app : cameraApps(context.getPackageManager())) {
            if (isPicked(app.packageName)) {
                restart(context, app.packageName);
            }
        }
    }

    /** Installed user apps that ask for the camera. */
    private static List<ApplicationInfo> cameraApps(PackageManager pm) {
        List<ApplicationInfo> apps = new ArrayList<>();
        for (PackageInfo info : pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
            ApplicationInfo app = info.applicationInfo;
            if (app == null || (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    || info.requestedPermissions == null
                    || !Arrays.asList(info.requestedPermissions).contains(Manifest.permission.CAMERA)) {
                continue;
            }
            apps.add(app);
        }
        return apps;
    }

    // ponytail: labels and icons load on the main thread; move to a
    // background load if a long app list makes the page slow to open.
    @Override
    public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
        Context context = getPreferenceManager().getContext();
        PreferenceScreen screen = getPreferenceManager().createPreferenceScreen(context);
        setPreferenceScreen(screen);

        Preference hint = new Preference(context);
        hint.setSummary(R.string.camera_apps_hint);
        hint.setSelectable(false);
        screen.addPreference(hint);

        PackageManager pm = context.getPackageManager();
        List<ApplicationInfo> apps = cameraApps(pm);
        // Picked apps first, then by name.
        apps.sort((a, b) -> {
            boolean aOn = isPicked(a.packageName);
            boolean bOn = isPicked(b.packageName);
            return aOn != bOn ? (aOn ? -1 : 1)
                    : a.loadLabel(pm).toString().compareToIgnoreCase(b.loadLabel(pm).toString());
        });

        for (ApplicationInfo app : apps) {
            SwitchPreferenceCompat pref = new SwitchPreferenceCompat(context);
            pref.setPersistent(false);
            pref.setTitle(app.loadLabel(pm));
            pref.setSummary(app.packageName);
            pref.setIcon(app.loadIcon(pm));
            pref.setChecked(isPicked(app.packageName));
            pref.setOnPreferenceChangeListener((p, value) -> {
                SystemProperties.set(PROP_APP + app.packageName, (Boolean) value ? "1" : "0");
                restart(context, app.packageName);
                return true;
            });
            screen.addPreference(pref);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (getActivity() != null) {
            getActivity().setTitle(R.string.camera_apps_title);
        }
    }
}
