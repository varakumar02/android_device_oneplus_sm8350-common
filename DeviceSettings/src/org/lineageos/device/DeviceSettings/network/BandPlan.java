/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.telephony.AccessNetworkConstants.AccessNetworkType;
import android.telephony.CellIdentityNr;
import android.telephony.RadioAccessSpecifier;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Band lock settings and plans, per subscription. A band is written "rat:band" (rat = an
 * AccessNetworkType: NGRAN 6, EUTRAN 3, UTRAN 2, GERAN 1).
 *
 * Auto mode starts from the operator's known bands (found by MCC-MNC, not by the network name),
 * adds the ones this phone saw in the area and drops the weak and slow ones (refine).
 */
public final class BandPlan {

    private static final String TAG = "BandPlan";
    static final String PREFS = "band_lock_prefs";
    static final String KEY_BANDS = "selected_bands_";  // + subId
    static final String KEY_NR_MODE = "nr_mode_sub_";   // + subId, slider position
    private static final String KEY_MODE = "mode_";     // + subId

    public static final String MODE_OFF = "off";
    public static final String MODE_MANUAL = "manual";
    public static final String MODE_AUTO = "auto";

    static final int NR = AccessNetworkType.NGRAN;
    static final int LTE = AccessNetworkType.EUTRAN;

    /** An operator: name and its known 5G / 4G bands. */
    public static final class Operator {
        public final String name;
        final int[] nr, lte;

        Operator(String name, int[] nr, int[] lte) {
            this.name = name;
            this.nr = nr;
            this.lte = lte;
        }
    }

    // ponytail: per operator, not per circle; circle-only bands (Vi B41) are left to the
    // safety net and the learned results. Add circles here if that falls short.
    private static final Operator JIO = new Operator("Jio",
            new int[] { 28, 78 }, new int[] { 3, 5, 40 });
    private static final Operator AIRTEL = new Operator("Airtel",
            new int[] { 78 }, new int[] { 1, 3, 8, 40 });
    private static final Operator VI = new Operator("Vi",
            new int[] { 78 }, new int[] { 1, 3, 8, 40, 41 });
    private static final Operator BSNL = new Operator("BSNL",
            new int[] { 78 }, new int[] { 1, 28, 41 });

    private BandPlan() {
    }

    /** The operator of an MCC-MNC ("40449"), or null when it is not in the table. */
    public static Operator operator(String mccMnc) {
        if (mccMnc == null || mccMnc.length() < 5) {
            return null;
        }
        String mcc = mccMnc.substring(0, 3);
        int mnc;
        try {
            mnc = Integer.parseInt(mccMnc.substring(3));
        } catch (NumberFormatException e) {
            return null;
        }
        if (mcc.equals("405") && (mnc == 840 || (mnc >= 854 && mnc <= 874))) {
            return JIO;
        }
        if (mcc.equals("404") && in(mnc, 2, 3, 10, 16, 31, 40, 45, 49, 70, 90, 92, 93, 94, 95,
                96, 97, 98)) {
            return AIRTEL;
        }
        if (mcc.equals("405") && mnc >= 51 && mnc <= 56) {
            return AIRTEL;
        }
        if (mcc.equals("404") && in(mnc, 1, 5, 11, 12, 13, 14, 15, 20, 22, 24, 27, 30, 43, 44,
                46, 56, 60, 78, 82, 84, 86, 87, 88)) {
            return VI;
        }
        if (mcc.equals("405") && (in(mnc, 66, 67, 799, 845, 846, 848, 849, 850, 852, 853)
                || (mnc >= 750 && mnc <= 756))) {
            return VI;
        }
        if (mcc.equals("404") && in(mnc, 34, 38, 51, 53, 54, 55, 57, 58, 59, 62, 64, 66, 71,
                72, 73, 74, 75, 76, 77, 79, 80, 81)) {
            return BSNL;
        }
        return null;
    }

    private static boolean in(int v, int... set) {
        for (int s : set) {
            if (s == v) {
                return true;
            }
        }
        return false;
    }

    /** The operator's bands. Empty when the operator is unknown. */
    public static Set<String> seed(Operator op) {
        Set<String> out = new TreeSet<>();
        if (op != null) {
            for (int b : op.nr) {
                out.add(NR + ":" + b);
            }
            for (int b : op.lte) {
                out.add(LTE + ":" + b);
            }
        }
        return out;
    }

    /**
     * The band of an NR cell: what the modem says, else from the channel. Bands share spectrum
     * (n78 lies inside n77), so there the operator's own band wins. 0 when unknown.
     */
    static int nrBand(CellIdentityNr cell, Operator op) {
        int[] reported = cell.getBands();
        return reported.length > 0 ? reported[0] : nrBand(cell.getNrarfcn(), op);
    }

    static int nrBand(int arfcn, Operator op) {
        List<Integer> fits = BandCatalog.nrBands(arfcn);
        if (op != null) {
            for (int b : op.nr) {
                if (fits.contains(b)) {
                    return b;
                }
            }
        }
        return fits.contains(78) ? 78 : fits.isEmpty() ? 0 : fits.get(0);
    }

    private static final int WEAK_LTE = -115;  // dBm RSRP
    private static final int WEAK_NR = -112;   // dBm SS-RSRP
    private static final int MIN_SIGNAL = 5;
    private static final int MIN_HOUR = 3;
    private static final double SLOW = 0.4;    // below 40 % of the best band at this hour

    /** Why Auto uses a band or leaves it out. */
    enum Why { OPERATOR, SEEN_HERE, FOR_CALLS, WEAK, SLOW }

    /**
     * Fits a seed to what was measured in this area: adds 4G/5G bands seen here that the table
     * lacks, drops bands with weak signal here and bands that are slow at this hour while another
     * one is much faster. At least one 4G band always stays, for calls. {@code why} gets the
     * reason for every band looked at.
     */
    static Set<String> refine(Set<String> table, Map<String, BandStats.Band> stats, int hour,
            Map<String, Why> why) {
        Set<String> seed = new TreeSet<>(table);
        for (Map.Entry<String, BandStats.Band> e : stats.entrySet()) {
            if (e.getValue().n >= MIN_SIGNAL) {
                seed.add(e.getKey());
            }
        }
        Set<String> out = new TreeSet<>(seed);
        long best = -1;
        for (String k : seed) {
            why.put(k, table.contains(k) ? Why.OPERATOR : Why.SEEN_HERE);
            BandStats.Band b = stats.get(k);
            if (b != null && b.hourN[hour] >= MIN_HOUR) {
                best = Math.max(best, b.hourAvg(hour));
            }
        }
        for (String k : seed) {
            BandStats.Band b = stats.get(k);
            if (b == null) {
                continue;
            }
            boolean nr = k.startsWith(NR + ":");
            if (b.n >= MIN_SIGNAL && b.rsrp() < (nr ? WEAK_NR : WEAK_LTE)) {
                out.remove(k);
                why.put(k, Why.WEAK);
            } else if (best > 0 && b.hourN[hour] >= MIN_HOUR && b.hourAvg(hour) < best * SLOW) {
                out.remove(k);
                why.put(k, Why.SLOW);
            }
        }
        if (!hasRat(out, LTE)) {
            // keep the 4G band with the best signal (or the first) for calls
            String keep = null;
            int keepRsrp = Integer.MIN_VALUE;
            for (String k : seed) {
                if (!k.startsWith(LTE + ":")) {
                    continue;
                }
                BandStats.Band b = stats.get(k);
                int r = b == null ? Integer.MIN_VALUE + 1 : b.rsrp();
                if (keep == null || r > keepRsrp) {
                    keep = k;
                    keepRsrp = r;
                }
            }
            if (keep != null) {
                out.add(keep);
                why.put(keep, Why.FOR_CALLS);
            }
        }
        return out;
    }

    static boolean hasRat(Set<String> bands, int rat) {
        for (String k : bands) {
            if (k.startsWith(rat + ":")) {
                return true;
            }
        }
        return false;
    }

    /** Bands per network type in one lock: the radio HAL refuses more. */
    static final int MAX_BANDS = 8;

    // Bands in use in most of the world / in North America, most used first.
    private static final int[] WORLD_NR = { 78, 28, 1, 3, 8, 41, 5, 40 };
    private static final int[] WORLD_LTE = { 3, 1, 40, 8, 5, 20, 28, 7 };
    private static final int[] AMERICA_NR = { 41, 77, 71, 66, 25, 5, 2, 78 };
    private static final int[] AMERICA_LTE = { 2, 66, 12, 71, 13, 5, 41, 4 };

    /**
     * What to send for "no lock". The modem takes an empty list but keeps the old lock, across a
     * radio restart too; only naming other bands (or a reboot) frees it. So: the operator's bands,
     * filled up with the common ones.
     */
    // ponytail: at most 8 bands per type until the next reboot; the reset dialog says so
    static Set<String> unlocked(String mccMnc) {
        boolean america = mccMnc != null && mccMnc.matches("(302|31[0-6]|334).*");
        Operator op = operator(mccMnc);
        Set<String> out = seed(op);
        fill(out, NR, america ? AMERICA_NR : WORLD_NR, op == null ? 0 : op.nr.length);
        fill(out, LTE, america ? AMERICA_LTE : WORLD_LTE, op == null ? 0 : op.lte.length);
        return out;
    }

    private static void fill(Set<String> out, int rat, int[] bands, int have) {
        for (int b : bands) {
            if (have < MAX_BANDS && out.add(rat + ":" + b)) {
                have++;
            }
        }
    }

    /** One RadioAccessSpecifier per network type: with two, the modem only keeps the last. */
    public static List<RadioAccessSpecifier> specifiers(Set<String> bands) {
        Map<Integer, List<Integer>> byRat = new java.util.TreeMap<>();
        for (String k : bands) {
            String[] p = k.split(":");
            byRat.computeIfAbsent(Integer.parseInt(p[0]), r -> new ArrayList<>())
                    .add(Integer.parseInt(p[1]));
        }
        List<RadioAccessSpecifier> out = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : byRat.entrySet()) {
            out.add(new RadioAccessSpecifier(e.getKey(), e.getValue().stream()
                    .mapToInt(Integer::intValue).limit(MAX_BANDS).toArray(), null));
        }
        return out;
    }

    /**
     * Applies a band set to a subscription; empty removes the lock. {@code done} gets whether the
     * modem accepted it (may be null).
     */
    public static void apply(Context context, int subId, Set<String> bands, Executor executor,
            Consumer<Boolean> done) {
        TelephonyManager tm = context.getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
        Set<String> send = bands.isEmpty() ? unlocked(tm.getSimOperator()) : bands;
        Log.i(TAG, "sub " + subId + (bands.isEmpty() ? " no lock, bands " : " bands ") + send);
        try {
            tm.setSystemSelectionChannels(specifiers(send), executor, ok -> {
                if (!Boolean.TRUE.equals(ok)) {
                    Log.w(TAG, "modem rejected the band selection for sub " + subId);
                }
                if (done != null) {
                    done.accept(Boolean.TRUE.equals(ok));
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "setSystemSelectionChannels failed", e);
            if (done != null) {
                done.accept(false);
            }
        }
    }

    // ---- saved settings, per subscription

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String mode(Context c, int subId) {
        return prefs(c).getString(KEY_MODE + subId, MODE_OFF);
    }

    static void setMode(Context c, int subId, String mode) {
        prefs(c).edit().putString(KEY_MODE + subId, mode).apply();
    }

    public static Set<String> manualBands(Context c, int subId) {
        return new TreeSet<>(prefs(c).getStringSet(KEY_BANDS + subId, new TreeSet<>()));
    }

    // The state of SystemUI's 5G quick settings tile: 1 on, 0 off, unset until first used. SystemUI
    // applies it to the data SIM again on every SIM event, so a choice made here has to go there too.
    private static final String TILE_5G = "ax_5g_enabled";

    /** Whether the 5G quick settings tile turned 5G off. */
    static boolean tileBlocksNr(Context c) {
        return Settings.Secure.getInt(c.getContentResolver(), TILE_5G, 1) == 0;
    }

    /** Sets the allowed network types of a SIM, as Settings' "Preferred network type" does. */
    static void setNetworkTypes(Context c, int subId, long mask) {
        TelephonyManager tm = c.getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
        boolean nr = (mask & TelephonyManager.NETWORK_TYPE_BITMASK_NR) != 0;
        boolean tile = subId == SubscriptionManager.getDefaultDataSubscriptionId()
                && Settings.Secure.getInt(c.getContentResolver(), TILE_5G, -1) != -1;
        // SystemUI answers every change below at once, and with the tile on it writes the types it
        // just read plus 5G: turn the tile off before the change, on after it.
        if (tile && !nr) {
            Settings.Secure.putInt(c.getContentResolver(), TILE_5G, 0);
        }
        tm.setAllowedNetworkTypesForReason(TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER,
                mask);
        if (tile && nr) {
            Settings.Secure.putInt(c.getContentResolver(), TILE_5G, 1);
            tm.setAllowedNetworkTypesForReason(
                    TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_CARRIER,
                    tm.getAllowedNetworkTypesForReason(
                            TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_CARRIER)
                            | TelephonyManager.NETWORK_TYPE_BITMASK_NR);
        }
    }

    /** Sends the 5G mode (slider: 0 NSA only, 1 auto, 2 SA only) if the user ever chose one. */
    static void applyNrMode(Context c, int subId, int slotIndex) {
        SharedPreferences p = prefs(c);
        if (p.contains(KEY_NR_MODE + subId)) {
            int pos = p.getInt(KEY_NR_MODE + subId, 1);
            QtiNr.set(slotIndex, pos == 0 ? QtiNr.NSA : pos == 2 ? QtiNr.SA : QtiNr.COMBINED);
        }
    }
}
