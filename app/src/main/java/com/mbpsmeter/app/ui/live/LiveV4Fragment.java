package com.mbpsmeter.app.ui.live;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import androidx.fragment.app.Fragment;

import com.mbpsmeter.app.R;
import com.mbpsmeter.app.ui.custom.GaugeView;
import com.mbpsmeter.app.util.SignalReader;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * LIVE V6:
 * - Asal signal + tower info (Cell ID, band)
 * - Walk Test (har 5m auto-record), drop alarm, drop diary auto-log
 */
public class LiveV4Fragment extends Fragment {

    private TextView tvGps, tvTime, tvOperator, tvNetType, tvCellInfo, tvDropAlert, tvWalkCount, tvWeakAlert, tvSpeedPulse;
    private GaugeView gauge;
    private Button btnSave, btnStop, btnWalk;
    private SharedPreferences prefs;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable runnable;

    private int currentDbm = -85;
    private boolean noSignal = false;
    private double curLat = 24.8607, curLng = 67.0011;
    // GPS freshness (v1.0.8): reading sirf TAZA fix par save hogi.
    // curLat/curLng sirf display-center ke liye hain jab tak fix na mile.
    private boolean locFresh = false;
    private float locAcc = -1;
    private String curNet = "Unknown", curOp = "", curCell = "", curBand = "";
    private boolean isRunning = false;

    // v1.0.9: quality score + ajza (label ab in par hai, sirf dBm par nahi)
    private int curScore = -1, curRsrq = Integer.MIN_VALUE, curSinr = Integer.MIN_VALUE;

    // v1.0.9: Live speed pulse — halki sample download jo asal speed ka pulse deti hai
    private volatile boolean pulseOn = false;
    private Thread pulseThread = null;

    // v1.0.9: signal badalte hi fresh reading (purani cached value chipki na rahe)
    private android.telephony.PhoneStateListener phoneListener;

    private boolean walkMode = false;
    private Location lastWalkLoc = null;
    private int walkCount = 0;

    private long lastAlertAt = 0;

    // drop diary episode tracking
    private boolean inDrop = false;
    private long dropStart = 0;
    private int dropMin = -120;
    private double dropLat = 0, dropLng = 0;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container, @Nullable Bundle savedInstanceState) {
        View v = inflater.inflate(R.layout.fragment_live_v4, container, false);

        tvGps = v.findViewById(R.id.tvGps);
        tvTime = v.findViewById(R.id.tvTime);
        tvOperator = v.findViewById(R.id.tvOperator);
        tvNetType = v.findViewById(R.id.tvNetType);
        tvCellInfo = v.findViewById(R.id.tvCellInfo);
        tvDropAlert = v.findViewById(R.id.tvDropAlert);
        tvWeakAlert = v.findViewById(R.id.tvWeakAlert);
        tvWalkCount = v.findViewById(R.id.tvWalkCount);
        tvSpeedPulse = v.findViewById(R.id.tvSpeedPulse);
        gauge = v.findViewById(R.id.gauge);
        btnSave = v.findViewById(R.id.btnSave);
        btnStop = v.findViewById(R.id.btnStop);
        btnWalk = v.findViewById(R.id.btnWalk);

        prefs = requireActivity().getSharedPreferences("MbpsMeter", Context.MODE_PRIVATE);

        btnSave.setOnClickListener(view -> save(false, "MANUAL", ""));
        btnStop.setOnClickListener(view -> {
            if (isRunning) {
                stopLoop();
                btnStop.setText(R.string.start);
                Toast.makeText(getContext(), R.string.stopped, Toast.LENGTH_SHORT).show();
            } else {
                startLoop();
                btnStop.setText(R.string.stop);
                Toast.makeText(getContext(), R.string.started, Toast.LENGTH_SHORT).show();
            }
        });
        btnWalk.setOnClickListener(view -> {
            walkMode = !walkMode;
            lastWalkLoc = null;
            if (walkMode) {
                btnWalk.setText(R.string.walk_stop);
                Toast.makeText(getContext(), R.string.walk_on_toast, Toast.LENGTH_LONG).show();
            } else {
                btnWalk.setText(R.string.walk_start);
                Toast.makeText(getContext(), getString(R.string.walk_off_toast) + " - " + walkCount, Toast.LENGTH_SHORT).show();
            }
        });
        updateLocation();
        startLoop();
        return v;
    }

    // ---------- loop ----------

    private void startLoop() {
        isRunning = true;
        runnable = new Runnable() {
            @Override public void run() {
                try {
                    tick();
                } catch (Exception e) {
                    // Signal reading me koi bhi error aaye to app crash nahi hogi,
                    // loop agle tick par dobara try karega.
                    e.printStackTrace();
                }
                if (isRunning) handler.postDelayed(this, 2500);
            }
        };
        handler.post(runnable);
        startPulse();
    }

    private void stopLoop() {
        isRunning = false;
        handler.removeCallbacks(runnable);
        stopPulse();
    }

    // ---------- v1.0.9: Live speed pulse ----------

    /**
     * Har ~12 second me ek halki sample download (~300 KB, Cloudflare) —
     * "Live speed" asal waqt ki speed ka pulse hai, full speed test nahi.
     * Sirf jab LIVE loop chal raha ho aur reading asal ho.
     */
    private void startPulse() {
        if (pulseOn) return;
        pulseOn = true;
        pulseThread = new Thread(() -> {
            while (pulseOn) {
                try { Thread.sleep(1500); } catch (Exception ignored) {}
                if (!pulseOn) break;
                if (!noSignal) {
                    double mbps = sampleSpeed();
                    if (mbps >= 0 && pulseOn) {
                        final String txt = String.format(Locale.US, "%.1f", mbps);
                        handler.post(() -> {
                            if (tvSpeedPulse != null && isAdded()) {
                                try { tvSpeedPulse.setText(getString(R.string.live_speed_value, txt)); }
                                catch (Exception ignored) {}
                            }
                        });
                    }
                }
                try { Thread.sleep(10500); } catch (Exception ignored) {}
            }
        });
        pulseThread.start();
    }

    private void stopPulse() {
        pulseOn = false;
        if (pulseThread != null) {
            pulseThread.interrupt();
            pulseThread = null;
        }
    }

    /**
     * Live pulse v1.0.10: timer connection se PEHLE shuru, pehle 100 KB
     * (connection + slow-start ramp + buffer burst) ginne se bahar, phir
     * asal window ke bytes / asal waqt. Window 1 second se chhoti ho to
     * -1 (number nahi dikhayenge) — buffer se ek dum nikla data jhooti
     * 8-10 Mbps bana deta tha jab asal speed 1-2 Mbps thi.
     * Accept-Encoding: identity lazmi hai warna gzip decompress hue
     * bytes gin kar speed kai guna barh jati hai.
     */
    private double sampleSpeed() {
        HttpURLConnection con = null;
        try {
            long tConnect = System.nanoTime();
            con = (HttpURLConnection) new URL("https://speed.cloudflare.com/__down?bytes=2000000").openConnection();
            con.setConnectTimeout(6000);
            con.setReadTimeout(8000);
            con.setRequestProperty("User-Agent", "MbpsMeter LivePulse");
            con.setRequestProperty("Accept-Encoding", "identity");
            InputStream in = con.getInputStream();
            byte[] buf = new byte[16384];
            long bytes = 0;          // ramp ke baad ke bytes
            long total = 0;
            long tWindow = -1;       // ramp khatam honay ka waqt
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (tWindow < 0) {
                    if (total >= 100_000) tWindow = System.nanoTime();
                } else {
                    bytes += n;
                    double w = (System.nanoTime() - tWindow) / 1e9;
                    if (w >= 4.0) break; // 4s window kafi hai
                }
                if (System.nanoTime() - tConnect > 8_000_000_000L) break;
            }
            try { in.close(); } catch (Exception ignored) {}
            if (tWindow < 0) return -1;
            double secs = (System.nanoTime() - tWindow) / 1e9;
            if (bytes < 50_000 || secs < 1.0) return -1;
            return (bytes * 8.0) / (secs * 1e6);
        } catch (Exception e) {
            return -1;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    // ---------- v1.0.9: signal-change listener (stale value khatam) ----------

    private void registerSignalListener() {
        try {
            if (phoneListener != null) return;
            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager)
                    requireContext().getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) return;
            phoneListener = new android.telephony.PhoneStateListener() {
                @Override public void onSignalStrengthsChanged(android.telephony.SignalStrength ss) {
                    if (isRunning) {
                        handler.post(() -> {
                            try { tick(); } catch (Exception ignored) {}
                        });
                    }
                }
            };
            tm.listen(phoneListener, android.telephony.PhoneStateListener.LISTEN_SIGNAL_STRENGTHS);
        } catch (Exception ignored) {
            // Permission/system mana kare to 2.5s wala poll waisay hi chalta rahega
            phoneListener = null;
        }
    }

    private void unregisterSignalListener() {
        try {
            if (phoneListener == null) return;
            android.telephony.TelephonyManager tm = (android.telephony.TelephonyManager)
                    requireContext().getSystemService(Context.TELEPHONY_SERVICE);
            if (tm != null) tm.listen(phoneListener, android.telephony.PhoneStateListener.LISTEN_NONE);
        } catch (Exception ignored) {}
        phoneListener = null;
    }

    private void tick() {
        SignalReader.Result r = SignalReader.read(requireContext());
        if (r.real) {
            currentDbm = r.dbm;
            curNet = r.networkType;
            curOp = r.operator;
            curCell = r.cellId;
            curBand = r.band;
            curScore = r.quality;
            curRsrq = r.rsrq;
            curSinr = r.sinr;
            noSignal = false;
        } else {
            // Koi asal data nahi - fake numbers nahi, saaf "--" dikhao
            noSignal = true;
            curNet = getString(R.string.no_signal_data);
            curOp = "";
            curCell = "";
            curBand = "";
            curScore = -1;
            curRsrq = Integer.MIN_VALUE;
            curSinr = Integer.MIN_VALUE;
        }
        updateLocation();
        updateUI();

        long now = System.currentTimeMillis();

        // Walk Test: har 5 meter par auto record — SIRF strong signal (-73 ya zyada)
        // save hoga (Zahid, 2026-10-27); kamzor point skip, faasla aakhri SAVED
        // point se naapa jayega taake agla strong spot miss na ho.
        if (walkMode) {
            Location loc = currentLocation();
            if (loc != null && !noSignal && currentDbm >= -73
                    && (lastWalkLoc == null || loc.distanceTo(lastWalkLoc) >= 5f)) {
                save(false, "WALK", "");
                lastWalkLoc = loc;
                walkCount++;
                if (tvWalkCount != null) tvWalkCount.setText(walkCount + " " + getString(R.string.pts));
            }
        }

        // Drop diary + alarm (diary entry sirf fresh fix par — galat jagah stamp na ho)
        if (currentDbm <= -105) {
            if (!inDrop && locFresh) {
                inDrop = true;
                dropStart = now;
                dropMin = currentDbm;
                dropLat = curLat;
                dropLng = curLng;
            } else {
                dropMin = Math.min(dropMin, currentDbm);
            }
            if (now - lastAlertAt > 30000) {
                lastAlertAt = now;
                if (tvDropAlert != null) tvDropAlert.setVisibility(View.VISIBLE);
                vibrate();
            }
        } else {
            if (inDrop && currentDbm > -100) {
                saveDrop(dropStart, now, dropMin, dropLat, dropLng);
                inDrop = false;
            }
            if (tvDropAlert != null) tvDropAlert.setVisibility(View.GONE);
        }
    }

    private void saveDrop(long start, long end, int minDbm, double lat, double lng) {
        try {
            JSONArray arr = new JSONArray(prefs.getString("drops", "[]"));
            JSONObject o = new JSONObject();
            o.put("start", start);
            o.put("end", end);
            o.put("minDbm", minDbm);
            o.put("lat", lat);
            o.put("lng", lng);
            arr.put(o);
            while (arr.length() > 200) arr.remove(0);
            prefs.edit().putString("drops", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    private void vibrate() {
        try {
            Vibrator vib = (Vibrator) requireContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (vib == null || !vib.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                vib.vibrate(VibrationEffect.createOneShot(400, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vib.vibrate(400);
            }
        } catch (Exception ignored) {}
    }

    // ---------- UI ----------

    private void updateUI() {
        if (gauge != null) {
            if (noSignal) gauge.setValueWithColor(-120);
            else gauge.setQuality(currentDbm, curScore);
        }

        // v1.0.9: weak banner ab QUALITY par hai (score < 35) — sirf dBm par nahi.
        // Score na mile to purana -92 wala usool.
        if (tvWeakAlert != null) {
            boolean weak = !noSignal && (curScore >= 0 ? curScore < 35 : currentDbm <= -92);
            tvWeakAlert.setVisibility(weak ? View.VISIBLE : View.GONE);
        }

        if (tvOperator != null) tvOperator.setText(curOp.isEmpty() ? getString(R.string.unknown_operator) : curOp);
        if (tvNetType != null) tvNetType.setText(curNet);
        if (tvCellInfo != null) {
            String s = "";
            if (!curCell.isEmpty() || !curBand.isEmpty()) {
                s = getString(R.string.tower_info) + ": " + curCell;
                if (!curBand.isEmpty()) s += " | " + curBand;
            }
            // v1.0.9: quality ajza mojood hon to dikhao (pro users ke liye saboot)
            if (!noSignal && curRsrq != Integer.MIN_VALUE && curRsrq != Integer.MAX_VALUE) {
                if (!s.isEmpty()) s += "  ·  ";
                s += "RSRQ " + curRsrq;
                if (curSinr != Integer.MIN_VALUE && curSinr != Integer.MAX_VALUE) {
                    s += "  ·  SINR " + curSinr;
                }
            }
            tvCellInfo.setText(s);
        }
        if (tvGps != null) {
            if (locFresh) {
                String s = String.format(Locale.getDefault(), "GPS: %.5f, %.5f", curLat, curLng);
                if (locAcc > 0) s += String.format(Locale.getDefault(), " (±%.0f m)", locAcc);
                tvGps.setText(s);
            } else {
                // Jhooti purani location dikhane se behtar saaf "searching"
                tvGps.setText(getString(R.string.gps_searching));
            }
        }
        if (tvTime != null) tvTime.setText(new SimpleDateFormat("hh:mm:ss a", Locale.getDefault()).format(new Date()));
    }

    // ---------- location ----------

    private void updateLocation() {
        try {
            // Sirf TAZA fix ko sach mano. Purani/last-known fix par curLat/curLng
            // update nahi honge aur locFresh=false rahega — display par
            // "GPS: searching" aayega aur save gate reading rok dega.
            android.location.Location h = com.mbpsmeter.app.util.LocationHelper.getLast();
            if (h != null && com.mbpsmeter.app.util.LocationHelper.isFresh(h)) {
                curLat = h.getLatitude();
                curLng = h.getLongitude();
                locFresh = true;
                locAcc = h.hasAccuracy() ? h.getAccuracy() : -1;
            } else {
                locFresh = false;
                locAcc = (h != null && h.hasAccuracy()) ? h.getAccuracy() : -1;
            }
        } catch (Exception ignored) {}
    }

    /** Sirf fresh fix (Walk Test ke liye) — stale fix par null. */
    private Location currentLocation() {
        try {
            android.location.Location h = com.mbpsmeter.app.util.LocationHelper.getLast();
            if (h != null && com.mbpsmeter.app.util.LocationHelper.isFresh(h)) return h;
        } catch (Exception ignored) {}
        return null;
    }

    // ---------- save ----------

    private void save(boolean silent, String type, String room) {
        if (noSignal) {
            if (!silent && getContext() != null) {
                Toast.makeText(getContext(), R.string.no_signal_data, Toast.LENGTH_LONG).show();
            }
            return;
        }
        // GPS gate (v1.0.8): taza fix ke baghair reading save NAHI hogi —
        // warna purani/default jagah par pin lag kar user ka aitmaad toot'ta hai.
        updateLocation();
        if (!locFresh) {
            if (!silent && !"WALK".equals(type) && getContext() != null) {
                Toast.makeText(getContext(), R.string.gps_wait_toast, Toast.LENGTH_LONG).show();
            }
            return;
        }
        try {
            updateLocation();
            JSONArray arr = new JSONArray(prefs.getString("signals", "[]"));
            JSONObject obj = new JSONObject();
            obj.put("dbm", currentDbm);
            obj.put("time", System.currentTimeMillis());
            obj.put("lat", curLat);
            obj.put("lng", curLng);
            obj.put("type", type);
            if (!room.isEmpty()) obj.put("room", room);
            obj.put("net", curNet);
            obj.put("op", curOp);
            if (!curCell.isEmpty()) obj.put("cell", curCell);
            if (!curBand.isEmpty()) obj.put("band", curBand);
            // v1.0.9: quality bhi record ho (purane records par koi asar nahi)
            if (curScore >= 0) obj.put("q", curScore);
            if (curRsrq != Integer.MIN_VALUE && curRsrq != Integer.MAX_VALUE) obj.put("rsrq", curRsrq);
            if (curSinr != Integer.MIN_VALUE && curSinr != Integer.MAX_VALUE) obj.put("sinr", curSinr);
            arr.put(obj);

            SharedPreferences.Editor ed = prefs.edit();
            ed.putString("signals", arr.toString());
            int oldBest = prefs.getInt("best_dbm", -120);
            if (currentDbm > oldBest) {
                ed.putFloat("best_lat", (float) curLat);
                ed.putFloat("best_lng", (float) curLng);
                ed.putInt("best_dbm", currentDbm);
            }
            ed.apply();
            if (!silent) Toast.makeText(getContext(), currentDbm + " dBm " + getString(R.string.room_recorded), Toast.LENGTH_SHORT).show();
            // Strong readings khud Supabase par (auto-sync, throttled)
            try { com.mbpsmeter.app.util.SupabaseSync.autoSync(requireContext()); } catch (Exception ignored) {}
        } catch (Exception e) { e.printStackTrace(); }
    }

    @Override
    public void onResume() {
        super.onResume();
        try { com.mbpsmeter.app.util.LocationHelper.start(requireContext()); } catch (Exception ignored) {}
        registerSignalListener();
    }

    @Override
    public void onPause() {
        super.onPause();
        try { com.mbpsmeter.app.util.LocationHelper.stop(); } catch (Exception ignored) {}
        unregisterSignalListener();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        stopPulse();
        unregisterSignalListener();
        if (handler != null && runnable != null) handler.removeCallbacks(runnable);
    }
}
