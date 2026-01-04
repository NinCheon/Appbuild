package com.impact.unifiedsensorbridge;

import android.content.Context;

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

    private static final RawCsvLogger INSTANCE = new RawCsvLogger();

    static RawCsvLogger getInstance() {
        return INSTANCE;
    }

    private final Object lock = new Object();

    private BufferedWriter writer;
    private String currentPath;
    private boolean running;

    private long lineCount;
    private long lastFlushUptimeMs;

    private RawCsvLogger() {
    }

    String start(Context context, String sessionTag) {
        if (context == null) {
            return null;
        }

        synchronized (lock) {
            if (running && writer != null) {
                return currentPath;
            }

            try {
                File baseDir = new File(context.getExternalFilesDir(null), "Logs");
                if (!baseDir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    baseDir.mkdirs();
                }

                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String safeTag = sanitizeTag(sessionTag);
                String fileName = (safeTag == null || safeTag.isEmpty())
                        ? ("raw_ble_" + ts + ".csv")
                        : (safeTag + "_raw_ble_" + ts + ".csv");

                File file = new File(baseDir, fileName);

                FileOutputStream fos = new FileOutputStream(file, false);
                writer = new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8), 64 * 1024);
                currentPath = file.getAbsolutePath();
                running = true;
                lineCount = 0;
                lastFlushUptimeMs = android.os.SystemClock.uptimeMillis();

                // Header
                // NOTE: This is a RAW logger. Any decoded fields should be derived offline from rawBase64.
                // serviceUuid/charUuid let us verify we are capturing all notify/indicate streams.
                // Backwards compatibility: keep the original first 11 columns in the same order.
                writer.write(
                    "unixTimeMs,sensorType,deviceAddress,packetCounter,hrSource,rawLen,rawBase64,heartRate,rrInterval,serviceUuid,charUuid"
                        + ",heartRateVariability,ppInterval,ppErrorEstimate,ppiHr,ppg0,ppg1,ppg2,ppg3"
                        + ",gsrRaw,gsrResistance,gsrConductance,ppgRaw,intAdc,extAdc"
                        + ",adc0,adc1,adc2,adc3,adc4,adc5,frameLen,frameStatus"
                        + ",accelX,accelY,accelZ,gyroX,gyroY,gyroZ"
                        + ",pmdFrameType,shimmerFrameCounter"
                        + "\n");
                writer.flush();
                return currentPath;
            } catch (Exception ex) {
                running = false;
                currentPath = null;
                writer = null;
                return null;
            }
        }
    }

    String stop() {
        synchronized (lock) {
            String path = currentPath;
            running = false;
            currentPath = null;
            lineCount = 0;
            lastFlushUptimeMs = 0;

            BufferedWriter w = writer;
            writer = null;
            if (w != null) {
                try {
                    w.flush();
                } catch (Exception ignored) {
                }
                try {
                    w.close();
                } catch (Exception ignored) {
                }
            }
            return path;
        }
    }

    boolean isRunning() {
        synchronized (lock) {
            return running && writer != null;
        }
    }

    String getCurrentPath() {
        synchronized (lock) {
            return currentPath;
        }
    }

        void logPolar(String deviceAddress, long packetCounter, String hrSource, int rawLen, String rawBase64,
              Integer heartRate, Integer rrInterval, String serviceUuid, String charUuid) {
        // Overload: no extra decoded fields.
        logPolar(deviceAddress, packetCounter, hrSource, rawLen, rawBase64,
            heartRate, rrInterval,
            null, null, null, null,
            null, null, null, null,
            null,
            serviceUuid, charUuid);
    }

    void logPolar(String deviceAddress, long packetCounter, String hrSource, int rawLen, String rawBase64,
                  Integer heartRate, Integer rrInterval,
              Integer heartRateVariability,
              Integer ppInterval, Integer ppErrorEstimate, Integer ppiHr,
              Integer ppg0, Integer ppg1, Integer ppg2, Integer ppg3,
                                    Integer pmdFrameType,
                  String serviceUuid, String charUuid) {
        writeLine(System.currentTimeMillis(), "Polar", deviceAddress, packetCounter, hrSource, rawLen, rawBase64,
                heartRate, rrInterval,
                heartRateVariability,
                ppInterval, ppErrorEstimate, ppiHr,
                ppg0, ppg1, ppg2, ppg3,
                null, null, null, null,
                null, null,
                null, null, null, null, null, null,
                null, null,
                null, null, null,
                null, null, null,
                                pmdFrameType,
                                null,
                serviceUuid, charUuid);
    }

        void logShimmer(String deviceAddress, long packetCounter, int rawLen, String rawBase64,
                String serviceUuid, String charUuid) {
        // Backwards-compatible overload: raw only (no fabricated decoded values).
        logShimmer(deviceAddress, packetCounter, rawLen, rawBase64,
            null, null, null, null,
            null, null,
            null, null, null, null, null, null,
            null, null,
            null, null, null,
            null, null, null,
            null,
            serviceUuid, charUuid);
        }

    void logShimmer(String deviceAddress, long packetCounter, int rawLen, String rawBase64,
                    Integer gsrRaw, Double gsrResistance, Double gsrConductance, Integer ppgRaw,
                    Integer intAdc, Integer extAdc,
                    Integer adc0, Integer adc1, Integer adc2, Integer adc3, Integer adc4, Integer adc5,
                    Integer frameLen, Integer frameStatus,
                    Integer accelX, Integer accelY, Integer accelZ,
                    Integer gyroX, Integer gyroY, Integer gyroZ,
                    Long shimmerFrameCounter,
                    String serviceUuid, String charUuid) {
        writeLine(System.currentTimeMillis(), "Shimmer", deviceAddress, packetCounter, "", rawLen, rawBase64,
                null, null,
                null,
                null, null, null,
                null, null, null, null,
                gsrRaw, gsrResistance, gsrConductance, ppgRaw,
                intAdc, extAdc,
                adc0, adc1, adc2, adc3, adc4, adc5,
                frameLen, frameStatus,
                accelX, accelY, accelZ,
                gyroX, gyroY, gyroZ,
                null,
                shimmerFrameCounter,
                serviceUuid, charUuid);
    }

    private void writeLine(long unixTimeMs, String sensorType, String deviceAddress, long packetCounter, String hrSource,
                           int rawLen, String rawBase64,
                           Integer heartRate, Integer rrInterval,
                           Integer heartRateVariability,
                           Integer ppInterval, Integer ppErrorEstimate, Integer ppiHr,
                           Integer ppg0, Integer ppg1, Integer ppg2, Integer ppg3,
                           Integer gsrRaw, Double gsrResistance, Double gsrConductance, Integer ppgRaw,
                           Integer intAdc, Integer extAdc,
                           Integer adc0, Integer adc1, Integer adc2, Integer adc3, Integer adc4, Integer adc5,
                           Integer frameLen, Integer frameStatus,
                           Integer accelX, Integer accelY, Integer accelZ,
                           Integer gyroX, Integer gyroY, Integer gyroZ,
                           Integer pmdFrameType,
                           Long shimmerFrameCounter,
                           String serviceUuid, String charUuid) {
        synchronized (lock) {
            if (!running || writer == null) {
                return;
            }

            try {
                writer.write(Long.toString(unixTimeMs));
                writer.write(',');
                writer.write(escapeCsv(sensorType));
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
                writeIntOrEmpty(heartRate);
                writer.write(',');
                writeIntOrEmpty(rrInterval);
                writer.write(',');
                writer.write(escapeCsv(serviceUuid));
                writer.write(',');
                writer.write(escapeCsv(charUuid));

                // Extended decoded fields (best-effort / nullable for non-applicable rows)
                writer.write(',');
                writeIntOrEmpty(heartRateVariability);
                writer.write(',');
                writeIntOrEmpty(ppInterval);
                writer.write(',');
                writeIntOrEmpty(ppErrorEstimate);
                writer.write(',');
                writeIntOrEmpty(ppiHr);
                writer.write(',');
                writeIntOrEmpty(ppg0);
                writer.write(',');
                writeIntOrEmpty(ppg1);
                writer.write(',');
                writeIntOrEmpty(ppg2);
                writer.write(',');
                writeIntOrEmpty(ppg3);

                writer.write(',');
                writeIntOrEmpty(gsrRaw);
                writer.write(',');
                writeDoubleOrEmpty(gsrResistance);
                writer.write(',');
                writeDoubleOrEmpty(gsrConductance);
                writer.write(',');
                writeIntOrEmpty(ppgRaw);
                writer.write(',');
                writeIntOrEmpty(intAdc);
                writer.write(',');
                writeIntOrEmpty(extAdc);
                writer.write(',');
                writeIntOrEmpty(adc0);
                writer.write(',');
                writeIntOrEmpty(adc1);
                writer.write(',');
                writeIntOrEmpty(adc2);
                writer.write(',');
                writeIntOrEmpty(adc3);
                writer.write(',');
                writeIntOrEmpty(adc4);
                writer.write(',');
                writeIntOrEmpty(adc5);
                writer.write(',');
                writeIntOrEmpty(frameLen);
                writer.write(',');
                writeIntOrEmpty(frameStatus);
                writer.write(',');
                writeIntOrEmpty(accelX);
                writer.write(',');
                writeIntOrEmpty(accelY);
                writer.write(',');
                writeIntOrEmpty(accelZ);
                writer.write(',');
                writeIntOrEmpty(gyroX);
                writer.write(',');
                writeIntOrEmpty(gyroY);
                writer.write(',');
                writeIntOrEmpty(gyroZ);

                writer.write(',');
                writeIntOrEmpty(pmdFrameType);
                writer.write(',');
                writeLongOrEmpty(shimmerFrameCounter);
                writer.write('\n');

                lineCount++;
                long nowUptime = android.os.SystemClock.uptimeMillis();
                if (lineCount % 250 == 0 || (nowUptime - lastFlushUptimeMs) >= 1000) {
                    writer.flush();
                    lastFlushUptimeMs = nowUptime;
                }
            } catch (Exception ignored) {
                // If logging fails, keep app running; user can stop/start again.
            }
        }
    }

    private static String sanitizeTag(String tag) {
        if (tag == null) return null;
        String t = tag.trim();
        if (t.isEmpty()) return "";
        // Keep it filesystem-friendly.
        t = t.replaceAll("[^a-zA-Z0-9._-]", "_");
        // Avoid excessively long filenames.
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

    private void writeIntOrEmpty(Integer v) throws Exception {
        if (v == null) {
            // empty
            return;
        }
        writer.write(Integer.toString(v));
    }

    private void writeDoubleOrEmpty(Double v) throws Exception {
        if (v == null) {
            return;
        }
        // Use Java default string formatting to preserve full precision.
        writer.write(Double.toString(v));
    }

    private void writeLongOrEmpty(Long v) throws Exception {
        if (v == null) {
            return;
        }
        writer.write(Long.toString(v));
    }
}
