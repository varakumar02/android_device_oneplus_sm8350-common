/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.display;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.NativeHandle;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import androidx.preference.PreferenceManager;

import org.lineageos.device.DeviceSettings.R;

import java.util.ArrayList;

import vendor.display.config.V2_0.IDisplayConfig;
import vendor.display.config.V2_0.IDisplayConfigCallback;

/**
 * LTPO (adaptive refresh) on panels with OPLUS ADFR: puts the panel in auto mode, where it
 * lowers its own refresh rate down to a minimum while no new frames arrive and goes back up on
 * the next frame.
 *
 * The OPLUS display composer takes the request through DisplayConfig setQsyncMode with the
 * mode 0x5C000000 | value, and hands value to the kernel (oplus_adfr_handle_auto_mode). The
 * kernel resets auto mode on every panel power-on and mode switch, so it is sent again after
 * each display change. Auto mode is only requested at 120 Hz, the one rate where the kernel
 * accepts the whole extended-frame range, so the minimum refresh rate is held at 120 Hz
 * meanwhile: the idle switch to 60 Hz would end auto mode on still content.
 */
public class LtpoService extends Service {

    private static final String TAG = "LtpoService";

    public static final String KEY_LTPO = "ltpo";
    public static final String KEY_MIN_RATE = "ltpo_min_rate";
    private static final String DEFAULT_MIN_RATE = "10";
    // The user's own min_refresh_rate while it is held at 120 Hz.
    private static final String KEY_SAVED_MIN = "ltpo_saved_min_refresh_rate";

    // DisplayConfig opcode kSetQsyncMode (opcode_types.h).
    private static final int OP_SET_QSYNC_MODE = 36;
    private static final int OPLUS_ADFR = 0x5C000000;
    // Kernel oplus_adfr.c magics.
    private static final int AUTO_MAGIC = 0x00800000;
    private static final int AUTO_MODE_MAGIC = 0x00400000;
    private static final int MIN_FPS_MAGIC = 0x00000080;
    private static final int AUTO_ON = 1;
    private static final int PANEL_RATE = 120;

    private HandlerThread mThread;
    private Handler mHandler;
    private IDisplayConfig mConfig;
    private long mClient;

    public static boolean isSupported(Context context) {
        return context.getResources().getBoolean(R.bool.config_ltpoSupported);
    }

    public static boolean isEnabled(Context context) {
        return isSupported(context) && PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean(KEY_LTPO, false);
    }

    /** Starts or stops the service to match the user's setting. */
    public static void sync(Context context) {
        Intent intent = new Intent(context, LtpoService.class);
        if (isEnabled(context)) {
            context.startService(intent);
        } else if (isSupported(context)) {
            // Turn auto mode off once, then stop.
            context.startService(intent.setAction(ACTION_OFF));
        }
    }

    private static final String ACTION_OFF = "off";

    private final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        apply();
                        mHandler.removeCallbacks(mRepeat);
                        mHandler.postDelayed(mRepeat, REPEAT_DELAY_MS);
                    }
                }
            };

    // A request sent while the refresh rate is still being switched is refused or skipped, so
    // it is repeated once the switch has settled.
    private static final long REPEAT_DELAY_MS = 1000;
    private final Runnable mRepeat = this::apply;

    // With the minimum held, a lower maximum picked by the user changes nothing on the display,
    // so the setting itself is watched.
    private ContentObserver mPeakObserver;

    // The composer keeps the callback; nothing is expected on it.
    private final IDisplayConfigCallback.Stub mCallback = new IDisplayConfigCallback.Stub() {
        @Override
        public void perform(int opCode, ArrayList<Byte> params, ArrayList<NativeHandle> handles) {
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mThread = new HandlerThread(TAG);
        mThread.start();
        mHandler = new Handler(mThread.getLooper());
        getSystemService(DisplayManager.class).registerDisplayListener(mDisplayListener, mHandler);
        mPeakObserver = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                apply();
            }
        };
        getContentResolver().registerContentObserver(
                Settings.System.getUriFor(Settings.System.PEAK_REFRESH_RATE), false, mPeakObserver);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_OFF.equals(intent.getAction())) {
            mHandler.post(() -> {
                send(0);
                holdRate(false);
                stopSelf();
            });
            return START_NOT_STICKY;
        }
        mHandler.post(this::apply);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        getContentResolver().unregisterContentObserver(mPeakObserver);
        getSystemService(DisplayManager.class).unregisterDisplayListener(mDisplayListener);
        mThread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void apply() {
        if (!isEnabled(this)) {
            return;
        }
        holdRate(Settings.System.getFloat(getContentResolver(),
                Settings.System.PEAK_REFRESH_RATE, PANEL_RATE) >= PANEL_RATE);
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        boolean on = display != null && display.getState() == Display.STATE_ON
                && Math.round(display.getRefreshRate()) == PANEL_RATE;
        send(on ? extendedFrames() : 0);
    }

    /** Holds the minimum refresh rate at 120 Hz, or gives the user's own value back. */
    private void holdRate(boolean hold) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        float min = Settings.System.getFloat(getContentResolver(),
                Settings.System.MIN_REFRESH_RATE, 0f);
        if (hold && min < PANEL_RATE) {
            prefs.edit().putFloat(KEY_SAVED_MIN, min).commit();
            Settings.System.putFloat(getContentResolver(),
                    Settings.System.MIN_REFRESH_RATE, PANEL_RATE);
        } else if (!hold && prefs.contains(KEY_SAVED_MIN)) {
            if (min >= PANEL_RATE) {
                Settings.System.putFloat(getContentResolver(),
                        Settings.System.MIN_REFRESH_RATE, prefs.getFloat(KEY_SAVED_MIN, 0f));
            }
            prefs.edit().remove(KEY_SAVED_MIN).commit();
        }
    }

    /** Frames the panel may repeat at 120 Hz: 119 gives 1 Hz, 11 gives 10 Hz. */
    private int extendedFrames() {
        int rate = Integer.parseInt(PreferenceManager.getDefaultSharedPreferences(this)
                .getString(KEY_MIN_RATE, DEFAULT_MIN_RATE));
        return Math.max(0, Math.min(119, PANEL_RATE / rate - 1));
    }

    /** Auto mode on with the given extended frames, or off for 0. */
    private void send(int frames) {
        int value = AUTO_MAGIC | AUTO_MODE_MAGIC | MIN_FPS_MAGIC | (frames & 0x7f)
                | ((frames > 0 ? AUTO_ON : 0) << 16);
        int mode = OPLUS_ADFR | value;
        try {
            if (mConfig == null) {
                mConfig = IDisplayConfig.getService(true);
                mConfig.registerClient(TAG, mCallback, (error, handle) -> {
                    if (error != 0) {
                        Log.e(TAG, "registerClient failed: " + error);
                    }
                    mClient = handle;
                });
            }
            // struct QsyncModeParams { uint32_t disp_id; uint32_t mode; }, little endian.
            ArrayList<Byte> input = new ArrayList<>();
            for (int v : new int[] {0, mode}) {
                for (int i = 0; i < 4; i++) {
                    input.add((byte) (v >> (8 * i)));
                }
            }
            mConfig.perform(mClient, OP_SET_QSYNC_MODE, input, new ArrayList<>(),
                    (error, out, outHandles) -> Log.i(TAG, String.format(
                            "setQsyncMode(0x%08X) frames %d: %d", mode, frames, error)));
        } catch (Exception e) {
            Log.e(TAG, "setQsyncMode failed", e);
            mConfig = null;
        }
    }
}
