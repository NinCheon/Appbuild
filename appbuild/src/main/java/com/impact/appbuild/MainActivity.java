package com.impact.appbuild;

import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.util.Log;
import android.text.method.ScrollingMovementMethod;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private com.impact.unifiedsensorbridge.UnifiedSensorBridge bridge;
    private static final String DEFAULT_SHIMMER = "FD:55:7A:AB:FE:75";
    private static final String DEFAULT_POLAR = "24:AC:AC:0A:B0:92";
    // Recent packet counter tracking for basic stall detection
    private String lastShimmerPacket = null;
    private long lastShimmerPacketMs = 0;

    private void scheduleAutorunIfRequested(EditText etPolar, EditText etShimmer) {
        boolean autorun = false;
        boolean autoCsv = false;
        String sessionTag = "phone_autorun";
        try {
            if (getIntent() != null) {
                autorun = getIntent().getBooleanExtra("autorun", false);
                autoCsv = getIntent().getBooleanExtra("autocsv", false);
                String st = getIntent().getStringExtra("sessionTag");
                if (st != null && !st.trim().isEmpty()) sessionTag = st.trim();
            }
        } catch (Exception ignored) {
        }

        if (!autorun) return;

        final String finalSessionTag = sessionTag;
        final boolean finalAutoCsv = autoCsv;
        setStatus("ADB autorun 활성화됨. 2초 후 자동 연결 시도...");

        handler.postDelayed(new Runnable() {
            int tries = 0;

            @Override
            public void run() {
                tries++;
                if (bridge == null) {
                    setStatus("autorun 실패: bridge=null");
                    return;
                }

                if (!hasBlePerms()) {
                    requestBlePerms();
                    setStatus("autorun: BLE 권한 필요. 권한 요청/대기 중... (try=" + tries + ")");
                    if (tries < 5) handler.postDelayed(this, 1200);
                    return;
                }

                String polar = (etPolar != null) ? etPolar.getText().toString().trim() : DEFAULT_POLAR;
                String shimmer = (etShimmer != null) ? etShimmer.getText().toString().trim() : DEFAULT_SHIMMER;

                setStatus("autorun: connectToDevices 호출... shimmer=" + shimmer + " polar=" + polar);
                try {
                    bridge.connectToDevices(shimmer, polar);
                } catch (Exception e) {
                    setStatus("autorun connect 실패: " + e.getClass().getSimpleName() + "/" + e.getMessage());
                    return;
                }

                if (finalAutoCsv) {
                    handler.postDelayed(() -> {
                        try {
                            String p = bridge.startRawCsvLogging(finalSessionTag);
                            setStatus("autorun: Raw CSV 시작: " + (p == null ? "(null)" : p));
                        } catch (Exception e) {
                            setStatus("autorun CSV 시작 실패: " + e.getClass().getSimpleName() + "/" + e.getMessage());
                        }
                    }, 1500);
                }
            }
        }, 2000);
    }

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            String json = "{}";
            try {
                if (bridge != null) json = bridge.getDataAsJSON();
            } catch (Exception ignored) {
            }

            // Log raw JSON for debugging / mapping verification
            try { Log.d("AppBuildRaw", json == null ? "" : json); } catch (Exception ignored) {}
            TextView tv = findViewById(R.id.tvJson);
            if (tv != null) {
                // Try to pretty-print and map fields to readable output with source hints
                String out = json;
                try {
                    JSONObject obj = new JSONObject(json == null ? "{}" : json);
                    StringBuilder sb = new StringBuilder();

                    // Basic shimmer packetCounter stall detection: show top-line status when stalled
                    String shimmerPkt = null;
                    JSONObject shimmerObj = null;
                    if (obj.has("shimmer")) shimmerObj = obj.optJSONObject("shimmer");
                    else if (obj.has("Shimmer")) shimmerObj = obj.optJSONObject("Shimmer");
                    else if (obj.has("shimmer3")) shimmerObj = obj.optJSONObject("shimmer3");
                    if (shimmerObj != null) shimmerPkt = optFirstString(shimmerObj, "shimmerPacketCounter", "packetCounter", "packet_id", "packetId");
                    else shimmerPkt = optFirstString(obj, "shimmerPacketCounter", "packetCounter", "packet_id", "packetId");

                    long now = System.currentTimeMillis();
                    String topStatus = null;
                    if (shimmerPkt != null) {
                        if (!shimmerPkt.equals(lastShimmerPacket)) {
                            lastShimmerPacket = shimmerPkt;
                            lastShimmerPacketMs = now;
                            topStatus = "Shimmer packetCounter updated: " + shimmerPkt;
                        } else {
                            if (lastShimmerPacketMs == 0) lastShimmerPacketMs = now;
                            long dt = now - lastShimmerPacketMs;
                            if (dt > 3000) topStatus = "Shimmer stream stalled (no packetCounter change for " + dt + " ms)";
                        }
                    } else {
                        topStatus = "Shimmer packetCounter: <not provided by bridge>";
                    }
                    if (topStatus != null) sb.append("[STATUS] ").append(topStatus).append("\n\n");

                        // Attempt to format SHIMMER and POLAR info. Support both nested (shimmer/polar objects)
                        // and flat JSON produced by UnifiedSensorBridge (flat keys like gsrRaw, heartRate, etc.).
                        // Attempt to format SHIMMER and POLAR info. Support both nested (shimmer/polar objects)
                        // and flat JSON produced by UnifiedSensorBridge (flat keys like gsrRaw, heartRate, etc.).
                        if (shimmerObj != null) sb.append(formatShimmer(shimmerObj));
                        else sb.append(formatShimmer(obj)); // try flat keys

                        JSONObject polarObj = null;
                        if (obj.has("polar")) polarObj = obj.optJSONObject("polar");
                        else if (obj.has("Polar")) polarObj = obj.optJSONObject("Polar");
                        else if (obj.has("polar_sense")) polarObj = obj.optJSONObject("polar_sense");

                        if (polarObj != null) sb.append(formatPolar(polarObj));
                        else sb.append(formatPolar(obj));

                    if (sb.length() == 0) out = json;
                    else out = sb.toString();

                } catch (JSONException e) {
                    Log.w("AppBuild", "JSON parse failed", e);
                }
                tv.setText(out);
            }
            // Update CSV path UI
            TextView tvPath = findViewById(R.id.tvCsvPath);
            if (tvPath != null) {
                try {
                    String p = bridge.getRawCsvPath();
                    boolean running = false;
                    long lines = 0;
                    String err = null;
                    try {
                        running = bridge.isRawCsvLogging();
                        lines = bridge.getRawCsvLineCount();
                        err = bridge.getRawCsvLastError();
                    } catch (Exception ignored) {
                    }

                    StringBuilder sb = new StringBuilder();
                    sb.append(p == null ? "CSV: <not logging>" : ("CSV: " + p));
                    sb.append("\nCSV running: ").append(running ? "true" : "false");
                    sb.append("  lines: ").append(lines);
                    if (err != null && !err.trim().isEmpty()) {
                        sb.append("\nCSV lastError: ").append(err);
                    }
                    tvPath.setText(sb.toString());
                } catch (Exception ignored) {}
            }
            handler.postDelayed(this, 200);
        }
    };

    private String formatShimmer(JSONObject s) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- Shimmer (device) ---\n");

        // Timestamp (if provided at top-level or in shimmer object)
        String ts = optFirstString(s, "timestamp", "ts", "time");
        appendField(sb, "Timestamp (ms)", ts, ts == null ? "<not provided by bridge>" : "JSON.timestamp");

        // Prefer flat JSON keys; always output fields with explicit provenance
        String rawB64 = optFirstString(s, "shimmerRawBase64", "rawBase64", "payload");
        appendField(sb, "Raw Payload (base64)", rawB64, rawB64 == null ? "<not provided by bridge>" : "JSON.shimmerRawBase64");

        String rawLen = optFirstString(s, "shimmerRawLen", "rawLen");
        appendField(sb, "Raw Len", rawLen, rawLen == null ? "<not provided by bridge>" : "JSON.shimmerRawLen");

        String pkt = optFirstString(s, "shimmerPacketCounter", "packetCounter", "packet_id", "packetId");
        appendField(sb, "Packet Counter", pkt, pkt == null ? "<not provided by bridge>" : "JSON.shimmerPacketCounter");

        String pktLen = optFirstString(s, "packetLen", "pktLen", "payloadLen");
        appendField(sb, "Packet Len", pktLen, pktLen == null ? "<not provided by bridge>" : "JSON.packetLen");

        String gsrRaw = optFirstString(s, "gsrRaw", "gsr_raw");
        appendField(sb, "GSR Raw (u16)", gsrRaw, gsrRaw == null ? "<not provided by bridge>" : "JSON.gsrRaw");

        // Derive gsrRange only when gsrRaw is present; show ADC12 too for provenance
        String gsrRange = optFirstString(s, "gsrRange", "gsr_range");
        if (gsrRange == null && gsrRaw != null) {
            try {
                int raw = Integer.parseInt(gsrRaw);
                int derived = (raw >>> 14) & 0x3;
                int adc12 = raw & 0x0FFF;
                gsrRange = Integer.toString(derived);
                appendField(sb, "GSR Range", gsrRange, "derived(JSON.gsrRaw>>14)");
                appendField(sb, "GSR ADC12", Integer.toString(adc12), "derived(JSON.gsrRaw&0x0FFF)");
            } catch (NumberFormatException ex) {
                appendField(sb, "GSR Range", null, "<cannot-derive: invalid gsrRaw>");
            }
        } else {
            appendField(sb, "GSR Range", gsrRange, gsrRange == null ? "<not provided by bridge>" : "JSON.gsrRange");
        }

        // External/Internal ADC explicit fields (always present for requirement)
        String extAdc = optFirstString(s, "extAdc", "external_adc", "adc_ext");
        appendField(sb, "External ADC (raw)", extAdc, extAdc == null ? "<not provided by bridge>" : "JSON.extAdc");

        String intAdc = optFirstString(s, "intAdc", "internal_adc", "adc_int");
        appendField(sb, "Internal ADC (raw)", intAdc, intAdc == null ? "<not provided by bridge>" : "JSON.intAdc");

        // PPG channels
        String p0 = optFirstString(s, "ppg0");
        String p0src = (p0 == null) ? "<not provided by bridge>" : ("0".equals(p0) ? "placeholder(bridge hardcoded 0)" : "JSON.ppg0");
        appendField(sb, "PPG0 (u16)", p0, p0src);
        String p1 = optFirstString(s, "ppg1");
        String p1src = (p1 == null) ? "<not provided by bridge>" : ("0".equals(p1) ? "placeholder(bridge hardcoded 0)" : "JSON.ppg1");
        appendField(sb, "PPG1 (u16)", p1, p1src);
        String p2 = optFirstString(s, "ppg2");
        String p2src = (p2 == null) ? "<not provided by bridge>" : ("0".equals(p2) ? "placeholder(bridge hardcoded 0)" : "JSON.ppg2");
        appendField(sb, "PPG2 (u16)", p2, p2src);
        String p3 = optFirstString(s, "ppg3");
        String p3src = (p3 == null) ? "<not provided by bridge>" : ("0".equals(p3) ? "placeholder(bridge hardcoded 0)" : "JSON.ppg3");
        appendField(sb, "PPG3 (u16)", p3, p3src);

        // ADC channels individually (extra debug channels)
        String adc0 = optFirstString(s, "adc0");
        appendField(sb, "ADC0 (u16)", adc0, adc0 == null ? "<not provided by bridge>" : "JSON.adc0");
        String adc1 = optFirstString(s, "adc1");
        appendField(sb, "ADC1 (u16)", adc1, adc1 == null ? "<not provided by bridge>" : "JSON.adc1");
        String adc2 = optFirstString(s, "adc2");
        appendField(sb, "ADC2 (u16)", adc2, adc2 == null ? "<not provided by bridge>" : "JSON.adc2");
        String adc3 = optFirstString(s, "adc3");
        appendField(sb, "ADC3 (u16)", adc3, adc3 == null ? "<not provided by bridge>" : "JSON.adc3");

        String temp = optFirstString(s, "temperature", "temp");
        String tempSrc = (temp == null) ? "<not provided by bridge>" : (("0".equals(temp) || "0.0".equals(temp)) ? "placeholder(bridge constant 0.0)" : "JSON.temperature");
        appendField(sb, "Temp (degC)", temp, tempSrc);

        String pres = optFirstString(s, "pressure");
        String presSrc = (pres == null) ? "<not provided by bridge>" : (("0".equals(pres) || "0.0".equals(pres)) ? "placeholder(bridge constant 0.0)" : "JSON.pressure");
        appendField(sb, "Pressure (Pa)", pres, presSrc);

        // Accel: show low-noise trio under required label; wide-range explicitly marked not provided
        String ax = optFirstString(s, "accelX", "accel_x");
        String ay = optFirstString(s, "accelY", "accel_y");
        String az = optFirstString(s, "accelZ", "accel_z");
        String accelLN = (ax == null || ay == null || az == null) ? null : (ax + " / " + ay + " / " + az);
        appendField(sb, "Accel (low-noise) X/Y/Z", accelLN, accelLN == null ? "<not provided by bridge>" : "JSON.accelX/accelY/accelZ");
        appendField(sb, "Accel (wide-range) X/Y/Z", null, "<not provided by bridge (requires shimmer channel config)>");

        String gx = optFirstString(s, "gyroX", "gyro_x");
        String gy = optFirstString(s, "gyroY", "gyro_y");
        String gz = optFirstString(s, "gyroZ", "gyro_z");
        appendField(sb, "Gyro X", gx, gx == null ? "<not provided by bridge>" : "JSON.gyroX");
        appendField(sb, "Gyro Y", gy, gy == null ? "<not provided by bridge>" : "JSON.gyroY");
        appendField(sb, "Gyro Z", gz, gz == null ? "<not provided by bridge>" : "JSON.gyroZ");

        String mx = optFirstString(s, "magX", "mag_x");
        String my = optFirstString(s, "magY", "mag_y");
        String mz = optFirstString(s, "magZ", "mag_z");
        appendField(sb, "Mag X", mx, mx == null ? "<not provided by bridge>" : "JSON.magX");
        appendField(sb, "Mag Y", my, my == null ? "<not provided by bridge>" : "JSON.magY");
        appendField(sb, "Mag Z", mz, mz == null ? "<not provided by bridge>" : "JSON.magZ");

        String conn = optFirstString(s, "shimmerConnected", "isConnected");
        appendField(sb, "Connected", conn, conn == null ? "<not provided by bridge>" : "JSON.shimmerConnected");

        // Decode raw payload in a two-stage way aligned to bridge interpretation
        if (rawB64 != null && rawB64.length() > 0) {
            try {
                String parsed = decodeShimmerRaw(rawB64);
                sb.append(parsed);
                try { Log.d("AppBuildParsed", parsed); } catch (Exception ignored) {}
            } catch (Exception ignored) {}
        } else {
            sb.append("(no shimmer raw payload present)\n");
        }

        sb.append("\n");
        return sb.toString();
    }

    // Decode base64 shimmer payload into 16-bit words and present:
    // 1) Bridge-aligned interpretation (word0=gsrRaw u16, word1=ppgRaw u16,
    //    word2..4=accelX/Y/Z s16, word5..7=gyroX/Y/Z s16, ...)
    // 2) Raw word dump with indices
    private String decodeShimmerRaw(String base64) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- Decoded Shimmer Raw (bridge-aligned) --\n");
        try {
            byte[] data = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            if (data == null || data.length == 0) {
                sb.append("<empty>\n");
                return sb.toString();
            }
            int words = data.length / 2;
            int[] u16 = new int[words];
            short[] s16 = new short[words];
            for (int i = 0; i < words; i++) {
                int lo = data[i*2] & 0xFF;
                int hi = data[i*2 + 1] & 0xFF;
                u16[i] = (hi << 8) | lo;
                s16[i] = (short) u16[i];
            }

            // Bridge interpretation
            if (words > 0) sb.append("word[0] u16 -> gsrRawCandidate: ").append(u16[0]).append("\n");
            if (words > 1) sb.append("word[1] u16 -> ppgRawCandidate: ").append(u16[1]).append("\n");
            if (words > 4) {
                sb.append("word[2..4] s16 -> accelCandidate: ")
                        .append(s16[2]).append(" / ").append(s16[3]).append(" / ").append(s16[4]).append("\n");
            } else if (words > 2) {
                sb.append("accelCandidate partial: ");
                for (int i = 2; i < Math.min(words,5); i++) sb.append(s16[i]).append(i<Math.min(words,5)-1?" / ":"\n");
            }
            if (words > 7) {
                sb.append("word[5..7] s16 -> gyroCandidate: ")
                        .append(s16[5]).append(" / ").append(s16[6]).append(" / ").append(s16[7]).append("\n");
            } else if (words > 5) {
                sb.append("gyroCandidate partial: ");
                for (int i = 5; i < Math.min(words,8); i++) sb.append(s16[i]).append(i<Math.min(words,8)-1?" / ":"\n");
            }

            // word8/9 may contain ADC candidates but mapping is not certain — label weakly
            if (words > 8) sb.append("word[8] u16 (unknown/candidate): ").append(u16[8]).append("\n");
            if (words > 9) sb.append("word[9] u16 (unknown/candidate): ").append(u16[9]).append("\n");

            // Raw word dump
            sb.append("-- Raw words (index:value) --\n");
            for (int i = 0; i < words; i++) {
                sb.append(i).append(":").append(u16[i]);
                if (i < words-1) sb.append(' ');
            }
            sb.append('\n');

        } catch (IllegalArgumentException e) {
            sb.append("<base64 decode failed>\n");
        }
        return sb.toString();
    }

    // Helper: read first int-like key
    private int optFirstInt(JSONObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k)) {
                try {
                    return o.getInt(k);
                } catch (Exception ignored) {}
            }
        }
        return 0;
    }

    // HR Measurement(0x2A37) raw payload의 첫 바이트(flags) 읽기
    private Integer polarHrFlags(String polarRawBase64) {
        if (polarRawBase64 == null || polarRawBase64.length() == 0) return null;
        try {
            byte[] b = android.util.Base64.decode(polarRawBase64, android.util.Base64.DEFAULT);
            if (b == null || b.length < 1) return null;
            return b[0] & 0xFF;
        } catch (Exception e) {
            return null;
        }
    }

    private String formatPolar(JSONObject p) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- Polar (device) ---\n");
        String ts = optFirstString(p, "timestamp", "ts", "time");
        appendField(sb, "Timestamp (ms)", ts, ts == null ? "<not provided by bridge>" : "JSON.timestamp");
        // Prefer flat keys emitted by UnifiedSensorBridge; always output fields with honest sources
        String prb = optFirstString(p, "polarRawBase64", "rawBase64", "payload");
        appendField(sb, "Raw Payload (base64)", prb, prb == null ? "<not provided by bridge>" : "JSON.polarRawBase64");

        String prl = optFirstString(p, "polarRawLen", "rawLen");
        appendField(sb, "Raw Len", prl, prl == null ? "<not provided by bridge>" : "JSON.polarRawLen");

        String hr = optFirstString(p, "heartRate", "hr", "heart_rate");
        appendField(sb, "HR", hr, hr == null ? "<not provided by bridge>" : "JSON.heartRate");

        String hrv = optFirstString(p, "heartRateVariability", "hrv");
        appendField(sb, "HRV", hrv, hrv == null ? "<not provided by bridge>" : "JSON.heartRateVariability");

        String rr = optFirstString(p, "rrInterval", "rr", "rr_interval");
        appendField(sb, "RR/Interval", rr, rr == null ? "<not provided by bridge>" : "JSON.rrInterval");

        // PP Interval - may be a placeholder copied from rrInterval; label clearly
        String ppInterval = optFirstString(p, "ppInterval");
        if (ppInterval == null) {
            appendField(sb, "PP Interval", null, "<not provided by bridge>");
        } else if (rr != null && ppInterval.equals(rr)) {
            appendField(sb, "PP Interval", ppInterval, "placeholder(copy of JSON.rrInterval)");
        } else {
            appendField(sb, "PP Interval", ppInterval, "JSON.ppInterval");
        }

        String src = optFirstString(p, "polarHrSource", "polar_hr_source", "polarSource");
        appendField(sb, "Source", src, src == null ? "<not provided by bridge>" : "JSON.polarHrSource");

        String connected = optFirstString(p, "polarConnected", "isConnected");
        appendField(sb, "Connected", connected, connected == null ? "<not provided by bridge>" : "JSON.polarConnected");

        String batt = optFirstString(p, "battery", "bat");
        appendField(sb, "Battery", batt, batt == null ? "<not provided by bridge>" : "JSON.battery");

        // RR present flag: decode from polarRawBase64[0] flags when possible
        Integer flags = polarHrFlags(prb);
        if (flags == null) {
            appendField(sb, "HR Flags", null, "<cannot-decode: missing polarRawBase64>");
            appendField(sb, "RR Present Flag", null, "<cannot-decode: missing polarRawBase64>");
        } else {
            appendField(sb, "HR Flags", String.format("0x%02X", flags), "decoded(polarRawBase64[0])");
            String rrPresent = ((flags & 0x10) != 0) ? "true" : "false";
            appendField(sb, "RR Present Flag", rrPresent, "decoded(flags&0x10)");
        }

        // Always print PPG0..3 even if null — but mark '0' as bridge placeholder schema
        String p0 = optFirstString(p, "ppg0");
        String p0src = (p0 == null) ? "<not provided by bridge>" : ("0".equals(p0) ? "placeholder(bridge schema; not Polar PPG)" : "JSON.ppg0");
        appendField(sb, "PPG0", p0, p0src);
        String p1 = optFirstString(p, "ppg1");
        String p1src = (p1 == null) ? "<not provided by bridge>" : ("0".equals(p1) ? "placeholder(bridge schema; not Polar PPG)" : "JSON.ppg1");
        appendField(sb, "PPG1", p1, p1src);
        String p2 = optFirstString(p, "ppg2");
        String p2src = (p2 == null) ? "<not provided by bridge>" : ("0".equals(p2) ? "placeholder(bridge schema; not Polar PPG)" : "JSON.ppg2");
        appendField(sb, "PPG2", p2, p2src);
        String p3 = optFirstString(p, "ppg3");
        String p3src = (p3 == null) ? "<not provided by bridge>" : ("0".equals(p3) ? "placeholder(bridge schema; not Polar PPG)" : "JSON.ppg3");
        appendField(sb, "PPG3", p3, p3src);

        sb.append("\n");
        return sb.toString();
    }

    private void appendField(StringBuilder sb, String label, String value, String source) {
        sb.append(label).append(": ");
        sb.append(value == null || value.length() == 0 ? "<n/a>" : value);
        sb.append(" \t[source: ").append(source == null ? "unknown" : source).append("]\n");
    }

    private String optFirstString(JSONObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k)) {
                try {
                    Object v = o.get(k);
                    if (v == null) continue;
                    if (v instanceof JSONObject || v instanceof JSONArray) return v.toString();
                    return String.valueOf(v);
                } catch (JSONException ignored) {}
            }
        }
        return null;
    }

    // Permission helper: check BLE perms for Android 12+
    private boolean hasBlePerms() {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            return checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void setStatus(String msg) {
        TextView tvPath = findViewById(R.id.tvCsvPath);
        if (tvPath != null) tvPath.setText("STATUS: " + msg);
        try { Log.i("AppBuildStatus", msg); } catch (Exception ignored) {}
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean allGranted = true;
        for (int r : grantResults) allGranted &= (r == PackageManager.PERMISSION_GRANTED);
        setStatus(allGranted ? "권한 승인됨. 이제 Connect 누르세요." : "권한 거절됨. BLE 연결 불가");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Enable scrolling inside tvJson so user can swipe within the TextView
        TextView tvJsonView = findViewById(R.id.tvJson);
        if (tvJsonView != null) {
            tvJsonView.setMovementMethod(new ScrollingMovementMethod());
            tvJsonView.setVerticalScrollBarEnabled(true);
            tvJsonView.setOnTouchListener((v, event) -> {
                v.getParent().requestDisallowInterceptTouchEvent(true);
                return false;
            });
        }

        requestBlePerms();

        try {
            bridge = new com.impact.unifiedsensorbridge.UnifiedSensorBridge();
            bridge.initialize(this);
        } catch (Exception ignored) {
        }

        EditText etPolar = findViewById(R.id.etPolar);
        EditText etShimmer = findViewById(R.id.etShimmer);

        // Autofill known device MACs
        etPolar.setText(DEFAULT_POLAR);
        etShimmer.setText(DEFAULT_SHIMMER);

        Button btnConnect = findViewById(R.id.btnConnect);
        Button btnStartCsv = findViewById(R.id.btnStartCsv);
        Button btnStopCsv = findViewById(R.id.btnStopCsv);
        Button btnDisconnect = findViewById(R.id.btnDisconnect);

        btnConnect.setOnClickListener(v -> {
            String polar = etPolar.getText().toString().trim();
            String shimmer = etShimmer.getText().toString().trim();

            Log.i("AppBuild", "Connect clicked. shimmer=" + shimmer + ", polar=" + polar);

            try {
                if (!hasBlePerms()) {
                    Log.w("AppBuild", "BLE permissions not granted yet. Requesting...");
                    requestBlePerms();
                    setStatus("권한 승인 필요: BLE permission 요청 중...");
                    return;
                }
                if (bridge == null) {
                    setStatus("bridge가 null입니다. initialize 실패");
                    return;
                }

                setStatus("연결 시도중... shimmer=" + shimmer + " polar=" + polar);
                bridge.connectToDevices(shimmer, polar);

            } catch (Exception e) {
                Log.e("AppBuild", "connectToDevices failed", e);
                setStatus("Connect 실패: " + e.getClass().getSimpleName() + " / " + e.getMessage());
            }
        });

        // Auto-connect is disabled to keep connect attempts user-driven and avoid
        // overlapping connectGatt calls that can cause 133/147 style failures.

        // Optional: ADB automation (does not change normal UX)
        scheduleAutorunIfRequested(etPolar, etShimmer);

        btnStartCsv.setOnClickListener(v -> {
            try {
                String p = (bridge == null) ? null : bridge.startRawCsvLogging("phone_test");
                if (p == null) {
                    String err = null;
                    try {
                        err = bridge.getRawCsvLastError();
                    } catch (Exception ignored) {
                    }
                    setStatus("CSV start 실패 (path=null)" + (err == null ? "" : (" / " + err)));
                } else {
                    setStatus("CSV start OK: " + p);
                }
            } catch (Exception e) {
                Log.e("AppBuild", "startRawCsvLogging failed", e);
                setStatus("CSV start 예외: " + e.getClass().getSimpleName() + " / " + e.getMessage());
            }
        });

        btnStopCsv.setOnClickListener(v -> {
            try {
                String p = (bridge == null) ? null : bridge.stopRawCsvLogging();
                setStatus("CSV stop: " + (p == null ? "(null)" : p));
            } catch (Exception e) {
                Log.e("AppBuild", "stopRawCsvLogging failed", e);
                setStatus("CSV stop 예외: " + e.getClass().getSimpleName() + " / " + e.getMessage());
            }
        });
        btnDisconnect.setOnClickListener(v -> { try { bridge.disconnect(); } catch (Exception ignored) {} });

        handler.post(poll);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(poll);
        try {
            try {
                if (bridge != null) bridge.stopRawCsvLogging();
            } catch (Exception ignored) {
            }
            bridge.disconnect();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    private void requestBlePerms() {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.BLUETOOTH_CONNECT, android.Manifest.permission.BLUETOOTH_SCAN}, 101);
            }
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 102);
            }
        }
    }

}
