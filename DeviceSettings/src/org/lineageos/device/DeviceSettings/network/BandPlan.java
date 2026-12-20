/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.AccessNetworkConstants.AccessNetworkType;
import android.telephony.RadioAccessSpecifier;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Band lock state and plans, per subscription. A band is written "rat:band" (rat = an
 * AccessNetworkType: NGRAN 6, EUTRAN 3, UTRAN 2, GERAN 1), as the old page stored it.
 *
 * Auto mode starts from the operator's known bands (found by MCC-MNC, not by the network name)
 * and keeps the ones that fit the chosen goal; BandAuto refines that with what this phone
 * measured.
 */
public final class BandPlan {

    private static final String TAG = "BandPlan";
    static final String PREFS = "band_lock";

    public static final String MODE_OFF = "off";
    public static final String MODE_MANUAL = "manual";
    public static final String MODE_AUTO = "auto";

    public static final String GOAL_SPEED = "speed";
    public static final String GOAL_BALANCED = "balanced";
    public static final String GOAL_COVERAGE = "coverage";
    public static final String GOAL_BATTERY = "battery";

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

    /** Below 1 GHz: reaches far and indoors. */
    static boolean lowBand(int rat, int band) {
        return rat == NR ? band == 28 || band == 5 || band == 8 || band == 20 || band == 71
                : band == 5 || band == 8 || band == 20 || band == 28 || band == 12 || band == 13
                        || band == 26 || band == 71;
    }

    /** TDD high bands: most capacity, weakest through walls. */
    static boolean tddHigh(int rat, int band) {
        return rat == NR ? band == 78 || band == 77 || band == 41 || band == 40
                : band == 40 || band == 41 || band == 38;
    }

    /** The operator's bands that fit a goal. Empty when the operator is unknown. */
    public static Set<String> seed(Operator op, String goal) {
        Set<String> out = new TreeSet<>();
        if (op == null) {
            return out;
        }
        for (int b : op.nr) {
            boolean keep;
            switch (goal) {
                case GOAL_COVERAGE: keep = lowBand(NR, b); break;
                case GOAL_BATTERY: keep = false; break;
                default: keep = true;
            }
            if (keep) {
                out.add(NR + ":" + b);
            }
        }
        for (int b : op.lte) {
            boolean keep;
            switch (goal) {
                case GOAL_SPEED: keep = !lowBand(LTE, b); break;
                case GOAL_COVERAGE: keep = !tddHigh(LTE, b); break;
                case GOAL_BATTERY: keep = !tddHigh(LTE, b); break;
                default: keep = true;
            }
            if (keep) {
                out.add(LTE + ":" + b);
            }
        }
        // Speed without any low band left still needs an anchor for calls: keep the lowest LTE.
        if (!hasRat(out, LTE) && op.lte.length > 0) {
            out.add(LTE + ":" + op.lte[0]);
        }
        return out;
    }

    private static final int WEAK_LTE = -115;  // dBm RSRP
    private static final int WEAK_NR = -112;   // dBm SS-RSRP
    private static final int MIN_SIGNAL = 5;
    private static final int MIN_HOUR = 3;
    private static final double SLOW = 0.4;    // below 40 % of the best band at this hour

    /**
     * Narrows a seed with what was measured in this area: drops bands with weak signal here and
     * bands that are slow at this hour while another one is much faster. At least one 4G band
     * always stays, for calls. {@code why} gets one line per dropped band (may be null).
     */
    static Set<String> refine(Set<String> seed, Map<String, BandStats.Band> stats, int hour,
            List<String> why) {
        Set<String> out = new TreeSet<>(seed);
        long best = -1;
        for (String k : seed) {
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
                note(why, k, "weak here, " + b.rsrp() + " dBm");
            } else if (best > 0 && b.hourN[hour] >= MIN_HOUR && b.hourAvg(hour) < best * SLOW) {
                out.remove(k);
                note(why, k, "slow at this hour, " + b.hourAvg(hour) / 1000 + " Mbit/s");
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
            }
        }
        return out;
    }

    private static void note(List<String> why, String band, String reason) {
        if (why != null) {
            String[] p = band.split(":");
            why.add((Integer.parseInt(p[0]) == NR ? "n" : "B") + p[1] + ": " + reason);
        }
    }

    static boolean hasRat(Set<String> bands, int rat) {
        for (String k : bands) {
            if (k.startsWith(rat + ":")) {
                return true;
            }
        }
        return false;
    }

    /** RadioAccessSpecifiers for a band set (empty set = no lock). */
    public static List<RadioAccessSpecifier> specifiers(Set<String> bands) {
        Map<Integer, List<Integer>> byRat = new java.util.TreeMap<>();
        for (String k : bands) {
            String[] p = k.split(":");
            byRat.computeIfAbsent(Integer.parseInt(p[0]), r -> new ArrayList<>())
                    .add(Integer.parseInt(p[1]));
        }
        List<RadioAccessSpecifier> out = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : byRat.entrySet()) {
            int[] arr = e.getValue().stream().mapToInt(Integer::intValue).toArray();
            out.add(new RadioAccessSpecifier(e.getKey(), arr, null));
        }
        return out;
    }

    /**
     * Applies a band set to a subscription; empty clears the lock. {@code done} gets whether the
     * modem accepted it (may be null).
     */
    public static void apply(Context context, int subId, Set<String> bands, Executor executor,
            Consumer<Boolean> done) {
        TelephonyManager tm = context.getSystemService(TelephonyManager.class)
                .createForSubscriptionId(subId);
        Log.i(TAG, "sub " + subId + " bands " + (bands.isEmpty() ? "all" : bands));
        try {
            tm.setSystemSelectionChannels(specifiers(bands), executor, ok -> {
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
        return prefs(c).getString("mode_" + subId, MODE_OFF);
    }

    public static String goal(Context c, int subId) {
        return prefs(c).getString("goal_" + subId, GOAL_BALANCED);
    }

    public static Set<String> manualBands(Context c, int subId) {
        return new TreeSet<>(prefs(c).getStringSet("bands_" + subId, new TreeSet<>()));
    }

    /** Network type: "all", "nr_lte" or "lte". */
    public static String networkType(Context c, int subId) {
        return prefs(c).getString("type_" + subId, "all");
    }

    /** 5G mode as a QtiNr value. */
    public static int nrMode(Context c, int subId) {
        return prefs(c).getInt("nr_" + subId, QtiNr.COMBINED);
    }

    static final List<String> TYPES = Arrays.asList("all", "nr_lte", "lte");

    static long typeMask(String type) {
        long lte = TelephonyManager.NETWORK_TYPE_BITMASK_LTE
                | TelephonyManager.NETWORK_TYPE_BITMASK_LTE_CA;
        long nr = TelephonyManager.NETWORK_TYPE_BITMASK_NR;
        long legacy = TelephonyManager.NETWORK_TYPE_BITMASK_GSM
                | TelephonyManager.NETWORK_TYPE_BITMASK_GPRS
                | TelephonyManager.NETWORK_TYPE_BITMASK_EDGE
                | TelephonyManager.NETWORK_TYPE_BITMASK_UMTS
                | TelephonyManager.NETWORK_TYPE_BITMASK_HSDPA
                | TelephonyManager.NETWORK_TYPE_BITMASK_HSUPA
                | TelephonyManager.NETWORK_TYPE_BITMASK_HSPA
                | TelephonyManager.NETWORK_TYPE_BITMASK_HSPAP;
        switch (type) {
            case "nr_lte": return nr | lte;
            case "lte": return lte;
            default: return nr | lte | legacy;
        }
    }

    /**
     * Network type (USER reason) and 5G mode, only those the user chose on this page: the USER
     * reason is also Settings' "Preferred network type", which is left alone otherwise.
     */
    static void applyRadioSettings(Context context, int subId, int slotIndex) {
        SharedPreferences p = prefs(context);
        if (p.contains("type_" + subId)) {
            try {
                context.getSystemService(TelephonyManager.class).createForSubscriptionId(subId)
                        .setAllowedNetworkTypesForReason(
                                TelephonyManager.ALLOWED_NETWORK_TYPES_REASON_USER,
                                typeMask(networkType(context, subId)));
            } catch (RuntimeException e) {
                Log.w(TAG, "setAllowedNetworkTypesForReason failed", e);
            }
        }
        if (p.contains("nr_" + subId)) {
            QtiNr.set(slotIndex, nrMode(context, subId));
        }
    }
}
