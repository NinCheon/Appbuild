package com.impact.appbuild;

import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private com.impact.unifiedsensorbridge.UnifiedSensorBridge bridge;
    private static final String DEFAULT_SHIMMER = "FD:55:7A:AB:FE:75";
    private static final String DEFAULT_POLAR = "24:AC:AC:0A:B0:92";

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            String json = "";
            try {
                json = bridge.getDataAsJSON();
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

                    // SHIMMER
                    if (obj.has("shimmer") || obj.has("Shimmer") || obj.has("shimmer3")) {
                        JSONObject s = null;
                        if (obj.has("shimmer")) s = obj.optJSONObject("shimmer");
                        else if (obj.has("Shimmer")) s = obj.optJSONObject("Shimmer");
                        else s = obj.optJSONObject("shimmer3");
                        if (s != null) sb.append(formatShimmer(s));
                    }

                    // POLAR
                    if (obj.has("polar") || obj.has("Polar") || obj.has("polar_sense")) {
                        JSONObject p = null;
                        if (obj.has("polar")) p = obj.optJSONObject("polar");
                        else if (obj.has("Polar")) p = obj.optJSONObject("Polar");
                        else p = obj.optJSONObject("polar_sense");
                        if (p != null) sb.append(formatPolar(p));
                    }

                    if (sb.length() == 0) out = json;
                    else out = sb.toString();

                } catch (JSONException e) {
                    Log.w("AppBuild", "JSON parse failed", e);
                }
                tv.setText(out);
            }
            handler.postDelayed(this, 200);
        }
    };

    private String formatShimmer(JSONObject s) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- Shimmer (device) ---\n");
        // helper to read field with fallback names
        String pkt = optFirstString(s, "packetId", "packet_id", "id", "pkt");
        appendField(sb, "Packet ID", pkt, "shimmer-notify");

        String ts = optFirstString(s, "timestamp", "ts", "time");
        appendField(sb, "Timestamp", ts, "shimmer-notify");

        // accelerations
        appendField(sb, "Accel (low-noise)", optFirstString(s, "accelLowNoise", "accel_low", "accel_ln"), "shimmer-sensor");
        appendField(sb, "Accel (wide-range)", optFirstString(s, "accelWide", "accel_w", "accel"), "shimmer-sensor");

        appendField(sb, "Gyro", optFirstString(s, "gyro", "gyroscope"), "shimmer-sensor");
        appendField(sb, "Magnetometer", optFirstString(s, "mag", "magnetometer"), "shimmer-sensor");

        appendField(sb, "External ADC (raw)", optFirstString(s, "extAdc", "external_adc", "adc_ext"), "shimmer-adc");
        appendField(sb, "Internal ADC (raw)", optFirstString(s, "intAdc", "internal_adc", "adc_int"), "shimmer-adc");

        appendField(sb, "Temperature", optFirstString(s, "temp", "temperature"), "shimmer-sensor");
        appendField(sb, "Pressure", optFirstString(s, "pressure", "baro"), "shimmer-sensor");

        appendField(sb, "GSR Raw", optFirstString(s, "gsrRaw", "gsr_raw"), "shimmer-gsr");
        appendField(sb, "GSR Range", optFirstString(s, "gsrRange", "gsr_range"), "shimmer-gsr");

        // raw payloads
        String rawB64 = optFirstString(s, "rawBase64", "shimmerRawBase64", "payload");
        appendField(sb, "Raw Payload (base64)", rawB64, "notify-uuid");

        // Attempt to decode raw payload (int16 little-endian words) into likely sensor channels
        if (rawB64 != null && rawB64.length() > 0) {
            try {
                String parsed = decodeShimmerRaw(rawB64);
                sb.append(parsed);
                try { Log.d("AppBuildParsed", parsed); } catch (Exception ignored) {}
            } catch (Exception ignored) {}
        }

        sb.append("\n");
        return sb.toString();
    }

    // Decode base64 shimmer payload into signed 16-bit words (little-endian)
    // Heuristic mapping: [accelX, accelY, accelZ, gyroX, gyroY, gyroZ, magX, magY, magZ, extAdc, intAdc, ...]
    private String decodeShimmerRaw(String base64) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- Decoded Shimmer Raw --\n");
        try {
            byte[] data = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
            if (data == null || data.length == 0) {
                sb.append("<empty>\n");
                return sb.toString();
            }
            int words = data.length / 2;
            short[] vals = new short[words];
            for (int i = 0; i < words; i++) {
                int lo = data[i*2] & 0xFF;
                int hi = data[i*2 + 1] & 0xFF;
                vals[i] = (short)((hi << 8) | lo);
            }

            // Append raw signed ints with heuristic labels
            int idx = 0;
            if (words >= 3) {
                sb.append("Accel X_raw: ").append(vals[0]).append("\n");
                sb.append("Accel Y_raw: ").append(vals[1]).append("\n");
                sb.append("Accel Z_raw: ").append(vals[2]).append("\n");
                idx = 3;
            }
            if (words >= idx + 3) {
                sb.append("Gyro X_raw: ").append(vals[idx]).append("\n");
                sb.append("Gyro Y_raw: ").append(vals[idx+1]).append("\n");
                sb.append("Gyro Z_raw: ").append(vals[idx+2]).append("\n");
                idx += 3;
            }
            if (words >= idx + 3) {
                sb.append("Mag X_raw: ").append(vals[idx]).append("\n");
                sb.append("Mag Y_raw: ").append(vals[idx+1]).append("\n");
                sb.append("Mag Z_raw: ").append(vals[idx+2]).append("\n");
                idx += 3;
            }
            if (words >= idx + 1) {
                sb.append("Ext ADC_raw: ").append(vals[idx]).append("\n");
                idx += 1;
            }
            if (words >= idx + 1) {
                sb.append("Int ADC_raw: ").append(vals[idx]).append("\n");
                idx += 1;
            }

            // Any remaining words
            if (words > idx) {
                sb.append("Extra words:");
                for (int i = idx; i < words; i++) sb.append(' ').append(vals[i]);
                sb.append('\n');
            }

        } catch (IllegalArgumentException e) {
            sb.append("<base64 decode failed>\n");
        }
        return sb.toString();
    }

    private String formatPolar(JSONObject p) {
        StringBuilder sb = new StringBuilder();
        sb.append("--- Polar (device) ---\n");
        appendField(sb, "Raw Payload (base64)", optFirstString(p, "rawBase64", "polarRawBase64", "payload"), "notify-uuid");
        appendField(sb, "Heart Rate", optFirstString(p, "hr", "heart_rate", "hr_value"), "polar-hr-char");
        appendField(sb, "RR/Interval", optFirstString(p, "rr", "rr_interval"), "polar-hr-char");
        appendField(sb, "Battery", optFirstString(p, "battery", "bat"), "polar-info");
        sb.append("\n");
        return sb.toString();
    }

    private void appendField(StringBuilder sb, String label, String value, String source) {
        sb.append(label).append(": ");
        sb.append(value == null || value.length() == 0 ? "<n/a>" : value);
        sb.append(" \t[source: ").append(source).append("]\n");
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

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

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
            try { bridge.connectToDevices(shimmer, polar); } catch (Exception ignored) {}
        });

        // Auto-connect shortly after launch
        handler.postDelayed(() -> {
            try {
                bridge.connectToDevices(DEFAULT_SHIMMER, DEFAULT_POLAR);
            } catch (Exception ignored) {
            }
        }, 800);

        btnStartCsv.setOnClickListener(v -> { try { bridge.startRawCsvLogging("phone_test"); } catch (Exception ignored) {} });
        btnStopCsv.setOnClickListener(v -> { try { bridge.stopRawCsvLogging(); } catch (Exception ignored) {} });
        btnDisconnect.setOnClickListener(v -> { try { bridge.disconnect(); } catch (Exception ignored) {} });

        handler.post(poll);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(poll);
        try {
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
