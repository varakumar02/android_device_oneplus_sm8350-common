/*
 * SPDX-FileCopyrightText: 2025 The Nameless-CLO Project
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.iris;

import android.app.ActivityTaskManager;
import android.app.Service;
import android.app.TaskStackListener;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.ArraySet;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;

import androidx.preference.PreferenceManager;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;
import java.util.Set;

import vendor.pixelworks.hardware.display.V1_0.IIris;
import vendor.pixelworks.hardware.display.V1_0.IIrisCallback;

/**
 * Motion smoothing (MEMC) on the Pixelworks Iris5 chip.
 *
 * The chip sits in analog bypass until it is told otherwise. While one of the
 * apps or screens picked in IrisAppsFragment (R.array.iris_memc_activities
 * until the user changes the list) is on
 * top, this service takes it out of bypass and selects the MEMC mode through the Iris
 * HAL; when the activity leaves, the screen turns off or battery saver comes
 * on, it puts the chip back in bypass.
 */
public class IrisMemcService extends Service {

    private static final String TAG = "IrisMemcService";

    public static final String KEY_MEMC = "iris_memc";

    // Identifies this client to the HAL, same value as the Nameless client.
    private static final long CALLBACK_ID = -2138930830L;

    // irisConfigureSet() types and values, see
    // hardware/pixelworks/interfaces (VendorConfig, HdrFormalType) and the
    // kernel's dsi_iris5_def.h (IRIS_ANALOG_BYPASS_MODE).
    private static final int TYPE_ANALOG_BYPASS = 56;
    private static final int TYPE_HDR_FORMAL = 258;
    private static final int HDR_FORMAL_NONE = 0;
    private static final int HDR_FORMAL_MEMC = 10;
    // MEMC for Netflix: the HAL enters MEMC itself once playback has started.
    private static final int HDR_FORMAL_NETFLIX = 74;
    // MEMC policy of the Iris service (IrisMemc::setMemcEnable). By default it
    // leaves MEMC whenever something is drawn over the video or a system bar
    // is showing; 99 switches those checks off. The frame rate limits
    // (15, 24, 25 or 30 fps input only) are a separate test and stay.
    private static final int TYPE_MEMC_POLICY = 13;
    private static final int MEMC_POLICY_NO_CHECKS = 99;
    private static final int MEMC_POLICY_DEFAULT = 100;

    private static final String PACKAGE_NETFLIX = "com.netflix.mediaclient";

    // Wait for the activity transition to end before switching the chip.
    private static final long ENTER_DELAY_MS = 600;

    private final Set<String> mActivities = new ArraySet<>();
    private HandlerThread mThread;
    private Handler mHandler;
    private IIris mIris;
    // The HDR formal type the chip was last set to, HDR_FORMAL_NONE in bypass.
    private int mFormal = HDR_FORMAL_NONE;
    private String mLastTop;
    // Refresh rate of the built-in display when MEMC was last requested, and whether it has
    // been different since (it may be back at the same rate when the switch has settled).
    private float mRequestedRate;
    private boolean mRateChanged;

    // A refresh rate switch (120 -> 60 -> 120 when a video starts) puts the Iris service back
    // in passthrough mode, so the request is sent again once the switch has settled.
    private final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY && mFormal != HDR_FORMAL_NONE) {
                        if (refreshRate() != mRequestedRate) {
                            mRateChanged = true;
                        }
                        mHandler.removeCallbacks(mResend);
                        mHandler.postDelayed(mResend, ENTER_DELAY_MS);
                    }
                }

                @Override
                public void onDisplayAdded(int displayId) {}

                @Override
                public void onDisplayRemoved(int displayId) {}
            };

    private final Runnable mResend = () -> {
        if (mFormal == HDR_FORMAL_NONE || !mRateChanged) {
            return;
        }
        Log.i(TAG, "refresh rate changed to " + refreshRate() + ", asking for MEMC again");
        int formal = mFormal;
        mFormal = HDR_FORMAL_NONE;
        setMemc(formal);
    };
    // The HAL repeats its callback for every frame while it enters MEMC, and
    // again each time it re-enters; the toast is shown once per request.
    private boolean mToastShown;

    // The HAL calls this when it starts MEMC on a video, which is some
    // seconds after it was asked to and only if it accepts the video.
    private final IIrisCallback mCallback = new IIrisCallback.Stub() {
        @Override
        public void onFeatureChanged(int type, ArrayList<Integer> values) {
            Log.d(TAG, "onFeatureChanged(" + type + ", " + values + ")");
            mHandler.post(() -> showToast());
        }
    };

    public static boolean isSupported(Context context) {
        return context.getResources().getBoolean(R.bool.config_irisMemcSupported);
    }

    public static boolean isEnabled(Context context) {
        return isSupported(context) && PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(KEY_MEMC, false);
    }

    /** Starts or stops the service to match the user's setting. */
    public static void sync(Context context) {
        Intent intent = new Intent(context, IrisMemcService.class);
        if (isEnabled(context)) {
            context.startService(intent);
        } else {
            context.stopService(intent);
        }
    }

    private final TaskStackListener mTaskListener = new TaskStackListener() {
        @Override
        public void onTaskStackChanged() {
            scheduleUpdate(ENTER_DELAY_MS);
        }
    };

    // Kept in a field: the preferences only hold a weak reference to it.
    private final SharedPreferences.OnSharedPreferenceChangeListener mEntriesListener =
            (prefs, key) -> {
                if (IrisApps.KEY_ENTRIES.equals(key)) {
                    mHandler.post(() -> {
                        loadEntries();
                        scheduleUpdate(0);
                    });
                }
            };

    private final BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            scheduleUpdate(0);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mThread = new HandlerThread(TAG);
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        mHandler.post(this::loadEntries);
        PreferenceManager.getDefaultSharedPreferences(this)
                .registerOnSharedPreferenceChangeListener(mEntriesListener);

        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        registerReceiver(mReceiver, filter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
        getSystemService(DisplayManager.class).registerDisplayListener(mDisplayListener, mHandler);

        try {
            ActivityTaskManager.getService().registerTaskStackListener(mTaskListener);
        } catch (Exception e) {
            Log.e(TAG, "Failed to register task stack listener", e);
        }
        scheduleUpdate(0);
    }

    @Override
    public void onDestroy() {
        try {
            ActivityTaskManager.getService().unregisterTaskStackListener(mTaskListener);
        } catch (Exception e) {
            Log.e(TAG, "Failed to unregister task stack listener", e);
        }
        unregisterReceiver(mReceiver);
        getSystemService(DisplayManager.class).unregisterDisplayListener(mDisplayListener);
        PreferenceManager.getDefaultSharedPreferences(this)
                .unregisterOnSharedPreferenceChangeListener(mEntriesListener);
        mHandler.removeCallbacksAndMessages(null);
        mHandler.post(() -> setMemc(HDR_FORMAL_NONE));
        mThread.quitSafely();
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /** Only the class name of an activity entry is compared. */
    private void loadEntries() {
        mActivities.clear();
        for (String entry : IrisApps.getEntries(this)) {
            mActivities.add(entry.substring(entry.indexOf('/') + 1));
        }
    }

    private void scheduleUpdate(long delayMs) {
        mHandler.removeCallbacks(mUpdate);
        mHandler.postDelayed(mUpdate, delayMs);
    }

    private final Runnable mUpdate = () -> setMemc(wantedFormal());

    /** The HDR formal type the top activity should get. */
    private int wantedFormal() {
        PowerManager pm = getSystemService(PowerManager.class);
        if (!pm.isInteractive() || pm.isPowerSaveMode()) {
            return HDR_FORMAL_NONE;
        }
        try {
            ActivityTaskManager.RootTaskInfo info =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            ComponentName top = info != null ? info.topActivity : null;
            int formal = HDR_FORMAL_NONE;
            if (top != null && (mActivities.contains(top.getClassName())
                    || mActivities.contains(top.getPackageName()))) {
                formal = PACKAGE_NETFLIX.equals(top.getPackageName())
                        ? HDR_FORMAL_NETFLIX : HDR_FORMAL_MEMC;
            }
            String name = top != null ? top.flattenToShortString() : "none";
            if (!name.equals(mLastTop)) {
                Log.d(TAG, "top activity " + name + ", HDR formal " + formal);
                mLastTop = name;
                if (top != null) {
                    IrisApps.addRecent(this, top);
                }
            }
            return formal;
        } catch (Exception e) {
            Log.e(TAG, "Failed to get the top activity", e);
            return HDR_FORMAL_NONE;
        }
    }

    private void setMemc(int formal) {
        if (formal == mFormal) {
            return;
        }
        boolean ok;
        if (formal != HDR_FORMAL_NONE) {
            ok = configure(TYPE_ANALOG_BYPASS, 0)
                    && configure(TYPE_HDR_FORMAL, formal, 0, 0);
            if (!ok) {
                // Do not leave the chip out of bypass with no mode selected.
                configure(TYPE_ANALOG_BYPASS, 1);
            } else {
                configure(TYPE_MEMC_POLICY, MEMC_POLICY_NO_CHECKS);
            }
        } else {
            // A policy value also enables MEMC, so restore it before the off.
            configure(TYPE_MEMC_POLICY, MEMC_POLICY_DEFAULT);
            ok = configure(TYPE_HDR_FORMAL, HDR_FORMAL_NONE)
                    && configure(TYPE_ANALOG_BYPASS, 1);
        }
        Log.i(TAG, "MEMC " + (formal != HDR_FORMAL_NONE ? "on" : "off")
                + (ok ? "" : " failed"));
        if (ok) {
            mFormal = formal;
            mToastShown = false;
            mRequestedRate = refreshRate();
            mRateChanged = false;
        }
    }

    private float refreshRate() {
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        return display != null ? display.getRefreshRate() : 0f;
    }

    /** Tells the user that MEMC has started. */
    private void showToast() {
        if (mToastShown || mFormal == HDR_FORMAL_NONE) {
            return;
        }
        mToastShown = true;
        getMainExecutor().execute(() ->
                Toast.makeText(this, R.string.iris_memc_started, Toast.LENGTH_SHORT).show());
    }

    private boolean configure(int type, int... values) {
        ArrayList<Integer> list = new ArrayList<>(values.length);
        for (int value : values) {
            list.add(value);
        }
        try {
            if (mIris == null) {
                mIris = IIris.getService(true);
                mIris.registerCallback2(CALLBACK_ID, mCallback);
            }
            int status = mIris.irisConfigureSet(type, list);
            Log.d(TAG, "irisConfigureSet(" + type + ", " + list + ") = " + status);
            return status >= 0;
        } catch (Exception e) {
            Log.e(TAG, "irisConfigureSet(" + type + ") failed", e);
            mIris = null;
            return false;
        }
    }
}
