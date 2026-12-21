/*
 * SPDX-FileCopyrightText: 2026 The AxionOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.device.DeviceSettings.network;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/**
 * What this phone measured per area ("mccmnc:tac") and band ("rat:band"): signal samples and
 * speed while data was busy, also per hour of the day. Kept in a small JSON preference, the
 * oldest areas dropped past MAX_AREAS.
 */
final class BandStats {

    private static final String PREFS = "band_stats";
    private static final int MAX_AREAS = 60;
    private static final long MAX_AGE_MS = 7 * 24 * 3600_000L;
    /** Samples before an area counts as known. */
    static final int KNOWN_SAMPLES = 20;

    /** One band in one area. */
    static final class Band {
        int n;            // signal samples
        long rsrpSum;
        int tpN;          // speed samples
        long tpSum;       // kbit/s
        final int[] hourN = new int[24];
        final long[] hourTp = new long[24];
        long at;          // last sample, wall clock

        int rsrp() {
            return n == 0 ? Integer.MIN_VALUE : (int) (rsrpSum / n);
        }

        long hourAvg(int h) {
            return hourN[h] == 0 ? -1 : hourTp[h] / hourN[h];
        }
    }

    private final SharedPreferences mPrefs;
    private final Map<String, Map<String, Band>> mAreas = new HashMap<>();
    private final Map<String, Long> mSeen = new HashMap<>();
    private boolean mDirty;

    BandStats(Context context) {
        mPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        for (Map.Entry<String, ?> e : mPrefs.getAll().entrySet()) {
            try {
                load(e.getKey(), new JSONObject((String) e.getValue()));
            } catch (JSONException | ClassCastException ignored) {
                // a broken entry is just forgotten
            }
        }
    }

    /** Bands measured here in the last days. Older ones are left out, so a dropped band is retried. */
    Map<String, Band> area(String area) {
        Map<String, Band> out = new HashMap<>();
        long oldest = System.currentTimeMillis() - MAX_AGE_MS;
        for (Map.Entry<String, Band> e : mAreas.getOrDefault(area, new HashMap<>()).entrySet()) {
            if (e.getValue().at >= oldest) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    int samples(String area) {
        int n = 0;
        for (Band b : area(area).values()) {
            n += b.n;
        }
        return n;
    }

    private Band band(String area, String band) {
        mSeen.put(area, System.currentTimeMillis());
        mDirty = true;
        Band b = mAreas.computeIfAbsent(area, a -> new HashMap<>())
                .compute(band, (k, old) -> old == null
                        || old.at < System.currentTimeMillis() - MAX_AGE_MS ? new Band() : old);
        b.at = System.currentTimeMillis();
        return b;
    }

    void addSignal(String area, String band, int rsrp) {
        Band b = band(area, band);
        b.n++;
        b.rsrpSum += rsrp;
    }

    void addSpeed(String area, String band, long kbps, int hour) {
        Band b = band(area, band);
        b.tpN++;
        b.tpSum += kbps;
        b.hourN[hour]++;
        b.hourTp[hour] += kbps;
    }

    void save() {
        if (!mDirty) {
            return;
        }
        mDirty = false;
        while (mAreas.size() > MAX_AREAS) {
            String oldest = null;
            for (String a : mAreas.keySet()) {
                if (oldest == null || mSeen.getOrDefault(a, 0L) < mSeen.getOrDefault(oldest, 0L)) {
                    oldest = a;
                }
            }
            mAreas.remove(oldest);
            mSeen.remove(oldest);
        }
        SharedPreferences.Editor ed = mPrefs.edit().clear();
        for (Map.Entry<String, Map<String, Band>> a : mAreas.entrySet()) {
            try {
                ed.putString(a.getKey(), toJson(a.getKey(), a.getValue()).toString());
            } catch (JSONException ignored) {
                // not reachable: only numbers go in
            }
        }
        ed.apply();
    }

    private JSONObject toJson(String area, Map<String, Band> bands) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("seen", mSeen.getOrDefault(area, 0L));
        JSONObject bs = new JSONObject();
        for (Map.Entry<String, Band> e : bands.entrySet()) {
            Band b = e.getValue();
            JSONArray hn = new JSONArray(), ht = new JSONArray();
            for (int h = 0; h < 24; h++) {
                hn.put(b.hourN[h]);
                ht.put(b.hourTp[h]);
            }
            bs.put(e.getKey(), new JSONObject().put("n", b.n).put("at", b.at).put("rsrp", b.rsrpSum)
                    .put("tpN", b.tpN).put("tp", b.tpSum).put("hn", hn).put("ht", ht));
        }
        return o.put("bands", bs);
    }

    private void load(String area, JSONObject o) throws JSONException {
        mSeen.put(area, o.optLong("seen"));
        JSONObject bs = o.getJSONObject("bands");
        Map<String, Band> m = new HashMap<>();
        for (java.util.Iterator<String> it = bs.keys(); it.hasNext(); ) {
            String k = it.next();
            JSONObject j = bs.getJSONObject(k);
            Band b = new Band();
            b.n = j.getInt("n");
            b.at = j.optLong("at");
            b.rsrpSum = j.getLong("rsrp");
            b.tpN = j.getInt("tpN");
            b.tpSum = j.getLong("tp");
            JSONArray hn = j.getJSONArray("hn"), ht = j.getJSONArray("ht");
            for (int h = 0; h < 24; h++) {
                b.hourN[h] = hn.getInt(h);
                b.hourTp[h] = ht.getLong(h);
            }
            m.put(k, b);
        }
        mAreas.put(area, m);
    }
}
