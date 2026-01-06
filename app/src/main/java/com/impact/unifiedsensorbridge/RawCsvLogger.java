package com.impact.unifiedsensorbridge;

import android.content.Context;
import android.util.Log;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * RawCsvLogger
 *
 * Writes raw BLE notification payloads to a single CSV file on-device (Quest / Android).
 *
 * Design goals:
 * - Capture every notification (avoid Unity polling drops)
 * - No extra storage permissions (uses app-specific external files dir)
 * - Lightweight + synchronized; periodic flush
 */
final class RawCsvLogger {

    private static final String TAG = "RawCsvLogger";

    private static final RawCsvLogger INSTANCE = new RawCsvLogger();

    static RawCsvLogger getInstance() {
        return INSTANCE;
    }

    private final Object lock = new Object();

    private BufferedWriter polarWriter;
    private BufferedWriter shimmerWriter;
    private String currentPolarPath;
    private String currentShimmerPath;
    private boolean running;

    private String lastError;

    private long polarLineCount;
    private long shimmerLineCount;
    private long lastFlushUptimeMs;

    private RawCsvLogger() {
    }

    String start(Context context, String sessionTag) {
        if (context == null) {
            setLastErrorLocked("start: context is null");
            return null;
        }

        synchronized (lock) {
            if (running && (polarWriter != null || shimmerWriter != null)) {
                return getCurrentPath();
            }

            try {
                File root = context.getExternalFilesDir(null);
                if (root == null) {
                    // Some devices/environments can return null here; fall back to internal storage.
                    root = context.getFilesDir();
                    Log.w(TAG, "getExternalFilesDir(null) returned null; falling back to filesDir=" + root);
                }

                File baseDir = new File(root, "Logs");
                if (!baseDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    boolean ok = baseDir.mkdirs();
                    if (!ok && !baseDir.exists()) {
                        throw new IllegalStateException("Failed to create Logs dir: " + baseDir.getAbsolutePath());
                    }
                }

                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String safeTag = sanitizeTag(sessionTag);

                String polarName = (safeTag == null || safeTag.isEmpty())
                    ? ("polar_raw_ble_" + ts + ".csv")
                    : (safeTag + "_polar_raw_ble_" + ts + ".csv");
                String shimmerName = (safeTag == null || safeTag.isEmpty())
                    ? ("shimmer_raw_ble_" + ts + ".csv")
                    : (safeTag + "_shimmer_raw_ble_" + ts + ".csv");

                File polarFile = new File(baseDir, polarName);
                File shimmerFile = new File(baseDir, shimmerName);

                polarWriter = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(polarFile, false), StandardCharsets.UTF_8), 64 * 1024);
                shimmerWriter = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(shimmerFile, false), StandardCharsets.UTF_8), 64 * 1024);
                currentPolarPath = polarFile.getAbsolutePath();
                currentShimmerPath = shimmerFile.getAbsolutePath();
                running = true;
                polarLineCount = 0;
                shimmerLineCount = 0;
                lastFlushUptimeMs = android.os.SystemClock.uptimeMillis();
                lastError = null;

                // Header
                // NOTE: This logger records ONLY data that is directly received from the devices:
                // - raw BLE payload (Base64) + metadata (UUIDs, counters)
                // - Polar HR (2A37) is allowed and recorded (heartRate, rrInterval)
                // Everything else must be derived offline from rawBase64 if needed.
                // Polar CSV keeps the original 11 columns.
                String polarHeader =
                    "unixTimeMs,sensorType,deviceAddress,packetCounter,hrSource,rawLen,rawBase64,heartRate,rrInterval,serviceUuid,charUuid\n";
                // Shimmer CSV drops HR-specific columns.
                String shimmerHeader =
                    "unixTimeMs,sensorType,deviceAddress,packetCounter,rawLen,rawBase64,serviceUuid,charUuid\n";

                polarWriter.write(polarHeader);
                shimmerWriter.write(shimmerHeader);
                polarWriter.flush();
                shimmerWriter.flush();
                Log.i(TAG, "Raw CSV started: polar=" + currentPolarPath + " shimmer=" + currentShimmerPath);
                return getCurrentPath();
            } catch (Exception ex) {
                running = false;
                currentPolarPath = null;
                currentShimmerPath = null;
                polarWriter = null;
                shimmerWriter = null;
                setLastErrorLocked("start failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                Log.e(TAG, "Raw CSV start failed", ex);
                return null;
            }
        }
    }

    String stop() {
        synchronized (lock) {
            String path = getCurrentPath();
            running = false;
            currentPolarPath = null;
            currentShimmerPath = null;
            polarLineCount = 0;
            shimmerLineCount = 0;
            lastFlushUptimeMs = 0;

            BufferedWriter pw = polarWriter;
            BufferedWriter sw = shimmerWriter;
            polarWriter = null;
            shimmerWriter = null;
            if (pw != null) {
                try { pw.flush(); } catch (Exception ignored) {}
                try { pw.close(); } catch (Exception ignored) {}
            }
            if (sw != null) {
                try { sw.flush(); } catch (Exception ignored) {}
                try { sw.close(); } catch (Exception ignored) {}
            }

            if (path != null) {
                Log.i(TAG, "Raw CSV stopped: " + path);
            }
            return path;
        }
    }

    boolean isRunning() {
        synchronized (lock) {
            return running && (polarWriter != null || shimmerWriter != null);
        }
    }

    long getLineCount() {
        synchronized (lock) {
            return polarLineCount + shimmerLineCount;
        }
    }

    String getLastError() {
        synchronized (lock) {
            return lastError;
        }
    }

    String getCurrentPath() {
        synchronized (lock) {
            if (currentPolarPath == null && currentShimmerPath == null) return null;
            if (currentPolarPath == null) return currentShimmerPath;
            if (currentShimmerPath == null) return currentPolarPath;
            return "polar=" + currentPolarPath + " | shimmer=" + currentShimmerPath;
        }
    }

    String getPolarPath() {
        synchronized (lock) {
            return currentPolarPath;
        }
    }

    String getShimmerPath() {
        synchronized (lock) {
            return currentShimmerPath;
        }
    }

    void logPolar(String deviceAddress, long packetCounter, String hrSource, int rawLen, String rawBase64,
                  Integer heartRate, Integer rrInterval, String serviceUuid, String charUuid) {
        writePolarLine(System.currentTimeMillis(), deviceAddress, packetCounter, hrSource, rawLen, rawBase64,
            heartRate, rrInterval, serviceUuid, charUuid);
    }

    void logShimmer(String deviceAddress, long packetCounter, int rawLen, String rawBase64,
                    String serviceUuid, String charUuid) {
        writeShimmerLine(System.currentTimeMillis(), deviceAddress, packetCounter, rawLen, rawBase64,
            serviceUuid, charUuid);
    }

    private void writePolarLine(long unixTimeMs, String deviceAddress, long packetCounter, String hrSource,
                                int rawLen, String rawBase64,
                                Integer heartRate, Integer rrInterval,
                                String serviceUuid, String charUuid) {
        synchronized (lock) {
            if (!running || polarWriter == null) {
                return;
            }

            try {
                BufferedWriter writer = polarWriter;
                writer.write(Long.toString(unixTimeMs));
                writer.write(',');
                writer.write(escapeCsv("Polar"));
                writer.write(',');
                writer.write(escapeCsv(deviceAddress));
                writer.write(',');
                writer.write(Long.toString(packetCounter));
                writer.write(',');
                writer.write(escapeCsv(hrSource));
                writer.write(',');
                writer.write(Integer.toString(rawLen));
                writer.write(',');
                writer.write(escapeCsv(rawBase64));
                writer.write(',');
                writeIntOrEmpty(writer, heartRate);
                writer.write(',');
                writeIntOrEmpty(writer, rrInterval);
                writer.write(',');
                writer.write(escapeCsv(serviceUuid));
                writer.write(',');
                writer.write(escapeCsv(charUuid));
                writer.write('\n');

                polarLineCount++;
                flushMaybeLocked(writer);
            } catch (Exception ex) {
                recordWriteFailureLocked(ex);
            }
        }
    }

    private void writeShimmerLine(long unixTimeMs, String deviceAddress, long packetCounter,
                                  int rawLen, String rawBase64,
                                  String serviceUuid, String charUuid) {
        synchronized (lock) {
            if (!running || shimmerWriter == null) {
                return;
            }

            try {
                BufferedWriter writer = shimmerWriter;
                writer.write(Long.toString(unixTimeMs));
                writer.write(',');
                writer.write(escapeCsv("Shimmer"));
                writer.write(',');
                writer.write(escapeCsv(deviceAddress));
                writer.write(',');
                writer.write(Long.toString(packetCounter));
                writer.write(',');
                writer.write(Integer.toString(rawLen));
                writer.write(',');
                writer.write(escapeCsv(rawBase64));
                writer.write(',');
                writer.write(escapeCsv(serviceUuid));
                writer.write(',');
                writer.write(escapeCsv(charUuid));
                writer.write('\n');

                shimmerLineCount++;
                flushMaybeLocked(writer);
            } catch (Exception ex) {
                recordWriteFailureLocked(ex);
            }
        }
    }

    private void flushMaybeLocked(BufferedWriter writer) throws Exception {
        long nowUptime = android.os.SystemClock.uptimeMillis();
        long total = polarLineCount + shimmerLineCount;
        if (total % 250 == 0 || (nowUptime - lastFlushUptimeMs) >= 1000) {
            writer.flush();
            lastFlushUptimeMs = nowUptime;
        }
    }

    private void recordWriteFailureLocked(Exception ex) {
        setLastErrorLocked("write failed: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
        try {
            Log.e(TAG, "Raw CSV write failed (polarPath=" + currentPolarPath + ", shimmerPath=" + currentShimmerPath + ")", ex);
        } catch (Exception ignored) {
        }
    }

    private void setLastErrorLocked(String msg) {
        // Caller must hold lock
        lastError = msg;
    }

    private static String sanitizeTag(String tag) {
        if (tag == null) return null;
        String t = tag.trim();
        if (t.isEmpty()) return "";
        t = t.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (t.length() > 48) t = t.substring(0, 48);
        return t;
    }

    private static String escapeCsv(String value) {
        if (value == null) return "\"\"";
        String v = value;
        // Always quote because base64 can contain '+' '/' '=' and we want robust parsing.
        v = v.replace("\"", "\"\"");
        return "\"" + v + "\"";
    }

    private static void writeIntOrEmpty(BufferedWriter writer, Integer v) throws Exception {
        if (v == null) {
            // empty
            return;
        }
        writer.write(Integer.toString(v));
    }
}
