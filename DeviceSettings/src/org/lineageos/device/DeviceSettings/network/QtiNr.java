/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.os.HwBinder;
import android.os.HwParcel;
import android.os.IHwBinder;
import android.util.Log;

/**
 * 5G SA/NSA through the QTI radio HAL: IQtiRadio@2.5::setNrConfig(serial, NrConfig), oneway.
 * The OP9 has no OPLUS radio HAL for this and its RIL (IRadio 1.5) has no AOSP SA switch.
 * No Java stubs ship for this HAL, so the call is written by hand: transaction 20 and the
 * argument layout come from BpHwQtiRadio::_hidl_setNrConfig in the vendor library.
 */
public final class QtiNr {

    private static final String TAG = "QtiNr";
    private static final String IFACE = "vendor.qti.hardware.radio.qtiradio@2.5::IQtiRadio";
    private static final int TX_SET_NR_CONFIG = 20;
    private static final int FLAG_ONEWAY = 1;  // IHwBinder.FLAG_ONEWAY, hidden

    /** NrConfig values. */
    public static final int COMBINED = 0;  // SA where available, NSA otherwise
    public static final int NSA = 1;
    public static final int SA = 2;

    private QtiNr() {
    }

    /** @param slotIndex 0-based SIM slot; the HAL instances are slot1, slot2. */
    public static boolean set(int slotIndex, int config) {
        try {
            IHwBinder binder = HwBinder.getService(IFACE, "slot" + (slotIndex + 1));
            HwParcel request = new HwParcel();
            request.writeInterfaceToken(IFACE);
            request.writeInt32(0);       // serial: no response callback is registered
            request.writeInt32(config);
            binder.transact(TX_SET_NR_CONFIG, request, new HwParcel(), FLAG_ONEWAY);
            request.releaseTemporaryStorage();
            Log.i(TAG, "slot " + slotIndex + " NR config " + config);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "setNrConfig failed on slot " + slotIndex, e);
            return false;
        }
    }
}
