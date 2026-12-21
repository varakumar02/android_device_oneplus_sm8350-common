/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.PowerManager;

import java.util.function.Consumer;

/**
 * Tells whether the phone is awake, whenever the display changes. SCREEN_ON/OFF broadcasts to this
 * process are deferred once the screen is off, so a DisplayListener is used; it has to ask for
 * display state events, a plain listener can miss the screen turning on.
 */
final class ScreenListener implements DisplayManager.DisplayListener {

    private final DisplayManager mDisplays;
    private final PowerManager mPower;
    private final Consumer<Boolean> mOnChange;

    /** {@code onChange} gets the state on every event, also when it did not change. */
    ScreenListener(Context context, Handler handler, Consumer<Boolean> onChange) {
        mDisplays = context.getSystemService(DisplayManager.class);
        mPower = context.getSystemService(PowerManager.class);
        mOnChange = onChange;
        mDisplays.registerDisplayListener(this, handler,
                DisplayManager.EVENT_TYPE_DISPLAY_CHANGED
                        | DisplayManager.EVENT_TYPE_DISPLAY_STATE);
    }

    boolean isOn() {
        return mPower.isInteractive();
    }

    void stop() {
        mDisplays.unregisterDisplayListener(this);
    }

    @Override
    public void onDisplayChanged(int displayId) {
        mOnChange.accept(isOn());
    }

    @Override
    public void onDisplayAdded(int displayId) {
    }

    @Override
    public void onDisplayRemoved(int displayId) {
    }
}
