/*
 * Copyright (C) 2025 Lunaris Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.telephony.AccessNetworkConstants;

import java.util.ArrayList;
import java.util.List;

/**
 * RF band catalog for OnePlus 9 (SM8350 / X60 modem).
 */
public final class BandCatalog {

    public static final int SECTION_HEADER = -1;

    public static List<BandEntry> buildAll() {
        List<BandEntry> list = new ArrayList<>();

        // 5G NR
        list.add(section("▼ 5G NR Bands"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_1,   "n1",   "2100 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_2,   "n2",   "1900 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_3,   "n3",   "1800 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_5,   "n5",   "850 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_7,   "n7",   "2600 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_8,   "n8",   "900 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_20,  "n20",  "800 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_25,  "n25",  "1900 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_28,  "n28",  "700 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_38,  "n38",  "2600 MHz TDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_40,  "n40",  "2300 MHz TDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_41,  "n41",  "2500 MHz TDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_48,  "n48",  "3550 MHz TDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_66,  "n66",  "1700 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_71,  "n71",  "600 MHz FDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_77,  "n77",  "3700 MHz TDD"));
        list.add(nr(AccessNetworkConstants.NgranBands.BAND_78,  "n78",  "3500 MHz TDD"));

        // LTE 4G
        list.add(section("▼ 4G LTE Bands"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_1,  "B1",  "2100 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_2,  "B2",  "1900 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_3,  "B3",  "1800 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_4,  "B4",  "1700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_5,  "B5",  "850 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_7,  "B7",  "2600 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_8,  "B8",  "900 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_12, "B12", "700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_13, "B13", "700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_17, "B17", "700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_18, "B18", "850 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_19, "B19", "850 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_20, "B20", "800 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_25, "B25", "1900 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_26, "B26", "850 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_28, "B28", "700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_30, "B30", "2300 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_34, "B34", "2010 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_38, "B38", "2600 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_39, "B39", "1900 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_40, "B40", "2300 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_41, "B41", "2500 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_46, "B46", "5150 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_48, "B48", "3550 MHz TDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_66, "B66", "1700 MHz FDD"));
        list.add(lte(AccessNetworkConstants.EutranBand.BAND_71, "B71", "600 MHz FDD"));

        // WCDMA 3G
        list.add(section("▼ 3G WCDMA Bands"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_1,  "B1",  "2100 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_2,  "B2",  "1900 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_4,  "B4",  "1700 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_5,  "B5",  "850 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_8,  "B8",  "900 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_9,  "B9",  "1700 MHz"));
        list.add(wcdma(AccessNetworkConstants.UtranBand.BAND_19, "B19", "850 MHz"));

        // GSM 2G
        list.add(section("▼ 2G GSM Bands"));
        list.add(gsm(AccessNetworkConstants.GeranBand.BAND_PCS1900,"B2 / 1900", "1900 MHz"));
        list.add(gsm(AccessNetworkConstants.GeranBand.BAND_DCS1800,"B3 / 1800", "1800 MHz"));
        list.add(gsm(AccessNetworkConstants.GeranBand.BAND_850,    "B5 / 850",  "850 MHz"));
        list.add(gsm(AccessNetworkConstants.GeranBand.BAND_E900,   "B8 / 900",  "900 MHz"));

        return list;
    }

    /** LTE band of a downlink EARFCN, 0 when unknown. */
    static int lteBand(int earfcn) {
        if (earfcn >= 0 && earfcn <= 599) return 1;
        if (earfcn >= 600 && earfcn <= 1199) return 2;
        if (earfcn >= 1200 && earfcn <= 1949) return 3;
        if (earfcn >= 1950 && earfcn <= 2399) return 4;
        if (earfcn >= 2400 && earfcn <= 2649) return 5;
        if (earfcn >= 2750 && earfcn <= 3449) return 7;
        if (earfcn >= 3450 && earfcn <= 3799) return 8;
        if (earfcn >= 5010 && earfcn <= 5179) return 12;
        if (earfcn >= 5180 && earfcn <= 5279) return 13;
        if (earfcn >= 5730 && earfcn <= 5849) return 17;
        if (earfcn >= 5850 && earfcn <= 5999) return 18;
        if (earfcn >= 6000 && earfcn <= 6149) return 19;
        if (earfcn >= 6150 && earfcn <= 6449) return 20;
        if (earfcn >= 8040 && earfcn <= 8689) return 25;
        if (earfcn >= 8690 && earfcn <= 9039) return 26;
        if (earfcn >= 9210 && earfcn <= 9659) return 28;
        if (earfcn >= 9770 && earfcn <= 9869) return 30;
        if (earfcn >= 36200 && earfcn <= 36349) return 34;
        if (earfcn >= 37750 && earfcn <= 38249) return 38;
        if (earfcn >= 38250 && earfcn <= 38649) return 39;
        if (earfcn >= 38650 && earfcn <= 39649) return 40;
        if (earfcn >= 39650 && earfcn <= 41589) return 41;
        if (earfcn >= 46790 && earfcn <= 54539) return 46;
        if (earfcn >= 55240 && earfcn <= 56739) return 48;
        if (earfcn >= 66436 && earfcn <= 67335) return 66;
        if (earfcn >= 68586 && earfcn <= 68935) return 71;
        return 0;
    }

    /** NR bands a downlink NR-ARFCN fits; several bands share spectrum (n77/n78). */
    static List<Integer> nrBands(int arfcn) {
        List<Integer> bands = new ArrayList<>();
        if (arfcn >= 422000 && arfcn <= 434000) bands.add(1);
        if (arfcn >= 386000 && arfcn <= 398000) bands.add(2);
        if (arfcn >= 361000 && arfcn <= 376000) bands.add(3);
        if (arfcn >= 173800 && arfcn <= 178800) bands.add(5);
        if (arfcn >= 524000 && arfcn <= 538000) bands.add(7);
        if (arfcn >= 185000 && arfcn <= 192000) bands.add(8);
        if (arfcn >= 158200 && arfcn <= 164200) bands.add(20);
        if (arfcn >= 386000 && arfcn <= 399000) bands.add(25);
        if (arfcn >= 151600 && arfcn <= 160600) bands.add(28);
        if (arfcn >= 514000 && arfcn <= 524000) bands.add(38);
        if (arfcn >= 460000 && arfcn <= 480000) bands.add(40);
        if (arfcn >= 499200 && arfcn <= 537999) bands.add(41);
        if (arfcn >= 636667 && arfcn <= 646666) bands.add(48);
        if (arfcn >= 422000 && arfcn <= 440000) bands.add(66);
        if (arfcn >= 123400 && arfcn <= 130400) bands.add(71);
        if (arfcn >= 620000 && arfcn <= 680000) bands.add(77);
        if (arfcn >= 620000 && arfcn <= 653333) bands.add(78);
        return bands;
    }

    private static BandEntry section(String title) {
        return new BandEntry(SECTION_HEADER, SECTION_HEADER, title, "", true);
    }
    private static BandEntry nr(int band, String label, String freq) {
        return new BandEntry(AccessNetworkConstants.AccessNetworkType.NGRAN, band, "5G " + label, freq);
    }
    private static BandEntry lte(int band, String label, String freq) {
        return new BandEntry(AccessNetworkConstants.AccessNetworkType.EUTRAN, band, "4G " + label, freq);
    }
    private static BandEntry wcdma(int band, String label, String freq) {
        return new BandEntry(AccessNetworkConstants.AccessNetworkType.UTRAN, band, "3G " + label, freq);
    }
    private static BandEntry gsm(int band, String label, String freq) {
        return new BandEntry(AccessNetworkConstants.AccessNetworkType.GERAN, band, "2G " + label, freq);
    }
    private BandCatalog() {}
}
