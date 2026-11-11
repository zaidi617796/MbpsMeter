package com.mbpsmeter.app.util;

/**
 * Signal QUALITY score (0..100) — v1.0.9.
 *
 * Masla jo users ne report kiya: sirf dBm (taqat) dekh kar STRONG/WEAK kehna
 * asal tajurbe se match nahi karta tha. Kamzor signal par bhi khaali tower par
 * video saaf chalti hai, aur strong signal par bhi bheer walay tower par kuch
 * nahi chalta. Is liye ab label quality par hai:
 *
 * - Har technology ki APNI scale (WiFi / 4G / 5G / 3G / 2G par ek hi dBm ka
 *   matlab alag hota hai).
 * - 4G/5G par taqat (RSRP) ke saath safaai/shor (RSRQ + SINR) bhi shamil hai —
 *   yehi do cheezein bheer aur interference ko pakarti hain.
 *
 * Score bands: >= 65 STRONG, 35..64 FAIR, < 35 WEAK.
 */
public class SignalQuality {

    public static final int STRONG_SCORE = 65;
    public static final int FAIR_SCORE = 35;

    /** Piecewise-linear map: xs barhti hui (ascending) honi chahiye. */
    private static int map(int v, int[] xs, int[] ys) {
        if (v <= xs[0]) return ys[0];
        for (int i = 1; i < xs.length; i++) {
            if (v <= xs[i]) {
                int x0 = xs[i - 1], x1 = xs[i], y0 = ys[i - 1], y1 = ys[i];
                if (x1 == x0) return y1;
                return y0 + (y1 - y0) * (v - x0) / (x1 - x0);
            }
        }
        return ys[ys.length - 1];
    }

    private static boolean valid(int v) {
        return v != Integer.MIN_VALUE && v != Integer.MAX_VALUE;
    }

    /** WiFi RSSI: -50 behtareen, -90 taqreeban khatam. */
    public static int scoreWifi(int rssi) {
        return map(rssi,
                new int[]{-90, -80, -70, -60, -50},
                new int[]{10, 35, 60, 85, 100});
    }

    /** 4G LTE / 5G NR: RSRP (taqat) + RSRQ (bheer) + SINR (safaai). */
    public static int scoreLte(int rsrp, int rsrq, int sinr) {
        int sRsrp = map(rsrp,
                new int[]{-125, -115, -105, -95, -85, -75},
                new int[]{5, 25, 45, 65, 85, 100});
        boolean hasRsrq = valid(rsrq) && rsrq >= -40 && rsrq <= 5;
        boolean hasSinr = valid(sinr) && sinr >= -30 && sinr <= 40;
        if (!hasRsrq && !hasSinr) return sRsrp;
        int sRsrq = hasRsrq ? map(rsrq,
                new int[]{-20, -17, -14, -11, -8},
                new int[]{10, 35, 60, 85, 100}) : -1;
        int sSinr = hasSinr ? map(sinr,
                new int[]{-5, 0, 5, 10, 15, 20},
                new int[]{5, 25, 50, 70, 88, 100}) : -1;
        if (hasRsrq && hasSinr) {
            return Math.round(0.50f * sRsrp + 0.25f * sRsrq + 0.25f * sSinr);
        }
        if (hasSinr) {
            return Math.round(0.65f * sRsrp + 0.35f * sSinr);
        }
        return Math.round(0.70f * sRsrp + 0.30f * sRsrq);
    }

    /** 3G (WCDMA) dBm. */
    public static int scoreWcdma(int dbm) {
        return map(dbm,
                new int[]{-110, -100, -90, -80, -70},
                new int[]{5, 30, 55, 80, 95});
    }

    /** 2G (GSM) dBm — data waisay hi slow hota hai, is liye score FAIR se upar nahi. */
    public static int scoreGsm(int dbm) {
        int s = map(dbm,
                new int[]{-105, -95, -85, -75, -65},
                new int[]{5, 25, 50, 70, 85});
        return Math.min(s, FAIR_SCORE + 10);
    }

    /** Result se seedha score (unknown ho to -1). */
    public static int scoreFor(SignalReader.Result r) {
        if (r == null || !r.real) return -1;
        if (r.isWifi) return scoreWifi(r.dbm);
        String t = r.networkType == null ? "" : r.networkType;
        if (t.contains("5G") || t.contains("4G")) {
            int rsrp = valid(r.rsrp) ? r.rsrp : r.dbm;
            return scoreLte(rsrp, r.rsrq, r.sinr);
        }
        if (t.contains("3G")) return scoreWcdma(r.dbm);
        if (t.contains("2G")) return scoreGsm(r.dbm);
        // Unknown tech: purani unified scale ka score-roop
        if (r.dbm >= -75) return 80;
        if (r.dbm > -92) return 50;
        return 20;
    }

    public static String labelForScore(int score) {
        if (score < 0) return "Unknown";
        if (score >= STRONG_SCORE) return "Strong";
        if (score >= FAIR_SCORE) return "Fair";
        return "Weak";
    }

    /** Sirf dBm ho (purane records) to unified scale wala label: -75 / -92. */
    public static String labelForDbm(int dbm) {
        if (dbm >= -75) return "Strong";
        if (dbm > -92) return "Fair";
        return "Weak";
    }
}
