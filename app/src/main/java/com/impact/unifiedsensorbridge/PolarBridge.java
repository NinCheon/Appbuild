package com.impact.unifiedsensorbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Base64;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import java.util.UUID;

/**
 * Polar Bridge - Standard BLE Heart Rate (0x180D/0x2A37)
 *
 * Minimal implementation to get non-zero HR (and RR when available) via notifications.
 */
public class PolarBridge {
    private static final String TAG = "PolarBridge";

    private static final String DEFAULT_POLAR_MAC = "24:AC:AC:0A:B0:92";

    // Serialize connectGatt starts across Polar/Shimmer to avoid BLE stack confusion.
    private static final long GLOBAL_CONNECT_GAP_MS = 2500;

    // Auto reconnect/backoff.
    private static final long CONNECT_TIMEOUT_MS = 12000;
    private static final long RETRY_BASE_DELAY_MS = 3000;
    private static final long MAX_RETRY_DELAY_MS = 30000;
    // -1 means keep retrying until connected (or user disconnects).
    private static final int MAX_CONNECT_RETRIES = -1;

    private static final String HR_SOURCE_NONE = "NONE";
    private static final String HR_SOURCE_STANDARD_180D = "STANDARD_180D";
    private static final String HR_SOURCE_POLAR_PROPRIETARY_FB005C26 = "POLAR_PROPRIETARY_FB005C26";

    private static final UUID UUID_HR_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HR_MEASUREMENT = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Polar Sense / Verity proprietary UUIDs (as observed via nRF Connect)
    // Some Polar firmwares expose proprietary notify streams instead of (or in addition to) 0x180D.
    private static final UUID UUID_POLAR_SERVICE1 = UUID.fromString("fb005c20-02e7-f387-1cad-8acd2d8df0c8");
    private static final UUID UUID_POLAR_SERVICE1_NOTIFY = UUID.fromString("fb005c26-02e7-f387-1cad-8acd2d8df0c8");

    // Polar PMD service (streaming PPG/ACC/PPI on Verity Sense).
    private static final UUID UUID_POLAR_PMD_SERVICE = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8");
    private static final UUID UUID_POLAR_PMD_CP = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8");
    private static final UUID UUID_POLAR_PMD_DATA = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8");

    // PMD control point opcodes (best-effort).
    private static final int PMD_OP_GET_MEASUREMENT_SETTINGS = 0x01;
    private static final int PMD_OP_START_MEASUREMENT = 0x02;
    // PMD settings keys (Polar PMD CP protocol):
    // Format is a TLV-like list: [settingId(u8), count(u8), values...]
    // Value sizes are setting-specific.
    private static final int PMD_SETTING_SAMPLE_RATE = 0x00; // uint16 LE values
    private static final int PMD_SETTING_RESOLUTION = 0x01;  // uint16 LE values
    private static final int PMD_SETTING_RANGE = 0x02;       // uint16 LE values
    private static final int PMD_SETTING_CHANNELS = 0x04;    // uint8 values

    // Requested sensor sampling rates.
    // Verity Sense PPG commonly supports 55Hz.
    private static final int REQUESTED_PPG_SAMPLE_RATE_HZ = 55;

    // PMD measurement types.
    // NOTE: We infer these from control-point responses on Verity Sense:
    // - type=0x02 returns ACC-like settings (e.g., sampleRate=0x34, resolution=0x10, range=0x08, channels=0x03)
    // - type=0x03 is supported with empty settings (typical for PPI)
    // Therefore, PPG is 0x01, ACC is 0x02, PPI is 0x03.
    private static final int PMD_MEAS_TYPE_PPG = 0x01;
    private static final int PMD_MEAS_TYPE_ACC = 0x02;
    private static final int PMD_MEAS_TYPE_PPI = 0x03;
    
    // 기본 생성자 - Unity에서 AndroidJavaObject로 인스턴스화하기 위해 필요
    public PolarBridge() {
        Log.d(TAG, "Default constructor called");
    }
    
    private volatile boolean isConnected = false;
    private volatile boolean isStreaming = false;
    private String deviceId = "";

    private volatile int currentHeartRate = 0;
    private volatile int currentRrIntervalMs = 0;
    // Pure/raw mode: do not derive additional metrics (HRV, etc.).
    private volatile int currentHrvMs = 0;

    private final Deque<Integer> rrHistoryMs = new ArrayDeque<>();
    private static final int RR_HISTORY_MAX = 20;

    // RR/HRV from PMD PPI (beat-to-beat). Keep separate from standard HR (2A37) to avoid mixing streams.
    private final Deque<Integer> rrHistoryFromPpiMs = new ArrayDeque<>();

    // PMD PPG channels (decoded from PMD DATA when available)
    private volatile int currentPpg0 = 0;
    private volatile int currentPpg1 = 0;
    private volatile int currentPpg2 = 0;
    private volatile int currentPpg3 = 0;

    // PMD PPI (beat-to-beat) latest sample
    private volatile int currentPpIntervalMs = 0;
    private volatile int currentPpErrorEstimateMs = 0;
    private volatile int currentPpiHr = 0;
    private volatile long lastUpdateTime = System.currentTimeMillis();

    private volatile long packetCounter = 0;

    private static final long PPG_AVAILABLE_WINDOW_MS = 2000;
    private volatile long lastPpgDecodedAtMs = 0L;
    private volatile long lastPpiDecodedAtMs = 0L;
    private volatile long lastAnyNotifyAtMs = 0L;

    // Keep last raw notification payload for logging/recording.
    private volatile byte[] lastNotificationPayload = null;
    private volatile String lastNotificationPayloadBase64 = "";
    private volatile int lastNotificationPayloadLen = 0;

    private Context context;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic hrMeasurementCharacteristic;

    // Subscribe to ALL notify/indicate characteristics for raw validation.
    private final Deque<BluetoothGattCharacteristic> notifyEnableQueue = new ArrayDeque<>();
    private final Map<String, Long> notifyCountByCharUuid = new HashMap<>();

    // PMD streaming (PPG/ACC/PPI) is NOT started automatically by just enabling notifications.
    // We must write start commands to the PMD control point (fb005c81) after CCCDs are enabled.
    private BluetoothGattCharacteristic pmdControlPointCharacteristic;
    private BluetoothGattCharacteristic pmdDataCharacteristic;
    private final Deque<byte[]> pmdCommandQueue = new ArrayDeque<>();
    private final Map<Integer, byte[]> pmdSettingsPayloadByType = new HashMap<>();
    private volatile int pmdPhase = 0; // 0=settings, 1=start
    private volatile boolean pmdStartRequested = true; // default on: capture all raw streams
    private volatile boolean pmdStartInProgress = false;
    private volatile boolean pmdStarted = false;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean userRequestedDisconnect = false;
    private volatile String requestedDeviceAddress = null;
    private volatile int connectAttempt = 0;
    private volatile long lastConnectStartUptimeMs = 0L;
    private volatile int connectTimeoutGeneration = 0;

    // Track only our own scheduled runnables; avoid removeCallbacksAndMessages(null).
    private Runnable pendingConnectRunnable = null;
    private Runnable pendingConnectTimeoutRunnable = null;

    // NOTE: Avoid enums here. Unity/AGP's D8 step has been observed to crash (NPE) while dexing
    // PolarBridge$HrSource.class. Strings keep behavior equivalent while removing the enum classfile.
    private volatile String hrSource = HR_SOURCE_NONE;

    private final BluetoothGattCallback gattCallback = new PolarGattCallback(this);
    
    public static class PolarData {
        public int heartRate = 0;
        public int heartRateVariability = 0;
        public int rrInterval = 0;
        public int ppg0 = 0;
        public int ppg1 = 0;
        public int ppg2 = 0;
        public int ppg3 = 0;
        public int ppInterval = 0;
        public int ppErrorEstimate = 0;
        public int ppiHr = 0;
        public boolean isConnected = false;
        public long timestamp = System.currentTimeMillis();
    }
    
    public void initialize(Object context) {
        if (context instanceof Context) {
            this.context = (Context) context;
        } else {
            Log.w(TAG, "initialize: context is not android.content.Context: " + (context == null ? "null" : context.getClass().getName()));
            this.context = null;
        }

        adapter = BluetoothAdapter.getDefaultAdapter();
        Log.d(TAG, "Initialized. adapter=" + (adapter != null));

        // Auto-connect on init is disabled to avoid overlapping connectGatt calls.
        // Use the explicit Connect action.
    }
    
    public boolean connect(String deviceAddress) {
        deviceId = deviceAddress;
        requestedDeviceAddress = deviceAddress;
        userRequestedDisconnect = false;
        connectAttempt = 0;
        Log.d(TAG, "connect requested: " + deviceAddress);

        if (context == null) {
            Log.e(TAG, "connect failed: context is null (call initialize(activity) first)");
            return false;
        }
        if (adapter == null) {
            Log.e(TAG, "connect failed: BluetoothAdapter is null");
            return false;
        }
        if (!adapter.isEnabled()) {
            Log.e(TAG, "connect failed: Bluetooth is disabled");
            return false;
        }

        try {
            // Validate early so caller gets immediate feedback.
            BluetoothDevice device = adapter.getRemoteDevice(deviceAddress);
            if (device == null) {
                Log.e(TAG, "connect failed: getRemoteDevice returned null");
                return false;
            }

            // If we already have a GATT for this device (auto-connect or prior manual connect),
            // do not tear it down on a redundant connect() call.
            BluetoothGatt currentGatt = gatt;
            String currentAddr = null;
            try {
                if (currentGatt != null && currentGatt.getDevice() != null) {
                    currentAddr = currentGatt.getDevice().getAddress();
                }
            } catch (Exception ignored) {
            }
            if (currentGatt != null && currentAddr != null && currentAddr.equalsIgnoreCase(deviceAddress)) {
                Log.d(TAG, "connect(): already have GATT for " + currentAddr + " (isConnected=" + isConnected + ") - skipping reset");
                return true;
            }

            disconnectInternal(false);
            scheduleConnectAttempt(0L, "initial");
            return true;
        } catch (IllegalArgumentException ex) {
            Log.e(TAG, "connect failed: invalid address: " + deviceAddress, ex);
            return false;
        } catch (SecurityException ex) {
            Log.e(TAG, "connect failed: missing Bluetooth permission", ex);
            return false;
        }
    }

    private void scheduleConnectAttempt(long delayMs, String reason) {
        final String addr = requestedDeviceAddress;
        if (addr == null) {
            Log.w(TAG, "scheduleConnectAttempt skipped - no requested device address");
            return;
        }
        if (context == null || adapter == null || !adapter.isEnabled()) {
            Log.w(TAG, "scheduleConnectAttempt skipped - context/adapter not ready");
            return;
        }

        final int attemptNumber = connectAttempt + 1;
        final String maxStr = (MAX_CONNECT_RETRIES < 0) ? "inf" : String.valueOf(MAX_CONNECT_RETRIES);
        Log.d(TAG, "scheduling connect attempt " + attemptNumber + "/" + maxStr + " in " + delayMs + "ms (reason=" + reason + ")");

        if (pendingConnectRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectRunnable);
        }
        pendingConnectRunnable = () -> {
            if (userRequestedDisconnect) {
                Log.d(TAG, "connect attempt aborted - user requested disconnect");
                return;
            }
            connectAttempt++;
            startConnectGatt(addr);
        };
        mainHandler.postDelayed(pendingConnectRunnable, Math.max(0L, delayMs));
    }

    private void startConnectGatt(String deviceAddress) {
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(deviceAddress);
        } catch (IllegalArgumentException ex) {
            Log.e(TAG, "startConnectGatt failed: invalid address: " + deviceAddress, ex);
            return;
        }

        BleConnectGate.runOrPost(mainHandler, GLOBAL_CONNECT_GAP_MS, () -> {
            if (userRequestedDisconnect) {
                Log.d(TAG, "startConnectGatt aborted - user requested disconnect");
                return;
            }
            BluetoothGatt newGatt;
            try {
                newGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } catch (SecurityException ex) {
                Log.e(TAG, "connectGatt failed: missing Bluetooth permission", ex);
                handleGattFailureAndMaybeRetry(null, "security_exception");
                return;
            } catch (Exception ex) {
                Log.e(TAG, "connectGatt failed", ex);
                handleGattFailureAndMaybeRetry(null, "connectGatt_exception");
                return;
            }

            lastConnectStartUptimeMs = SystemClock.uptimeMillis();

            BluetoothGatt old;
            synchronized (this) {
                old = gatt;
                gatt = newGatt;
                connectTimeoutGeneration++;
            }
            if (old != null && old != newGatt) {
                closeGattQuietly(old, "replaced");
            }

            Log.d(TAG, "connectGatt started (attempt=" + connectAttempt + ")");
            armConnectTimeout(newGatt);
        });
    }

    private void armConnectTimeout(BluetoothGatt forGatt) {
        final int gen = connectTimeoutGeneration;
        if (pendingConnectTimeoutRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectTimeoutRunnable);
        }
        pendingConnectTimeoutRunnable = () -> {
            if (userRequestedDisconnect) {
                return;
            }
            BluetoothGatt current;
            synchronized (this) {
                current = gatt;
                if (gen != connectTimeoutGeneration) {
                    return;
                }
            }
            if (current != forGatt) {
                return;
            }
            if (isConnected) {
                return;
            }
            long sinceStart = SystemClock.uptimeMillis() - lastConnectStartUptimeMs;
            Log.w(TAG, "connect timeout after " + sinceStart + "ms (attempt=" + connectAttempt + ")");
            handleGattFailureAndMaybeRetry(forGatt, "connect_timeout");
        };
        mainHandler.postDelayed(pendingConnectTimeoutRunnable, CONNECT_TIMEOUT_MS);
    }

    private void handleGattFailureAndMaybeRetry(BluetoothGatt failingGatt, String reason) {
        closeGattQuietly(failingGatt, reason);

        isConnected = false;
        isStreaming = false;
        hrMeasurementCharacteristic = null;
        hrSource = HR_SOURCE_NONE;
        lastNotificationPayload = null;
        lastNotificationPayloadBase64 = "";
        lastNotificationPayloadLen = 0;

        if (userRequestedDisconnect) {
            Log.d(TAG, "not retrying - user requested disconnect");
            return;
        }

        if (MAX_CONNECT_RETRIES >= 0 && connectAttempt >= MAX_CONNECT_RETRIES) {
            Log.w(TAG, "giving up after " + connectAttempt + " attempts (lastReason=" + reason + ")");
            return;
        }

        long backoff = RETRY_BASE_DELAY_MS * (1L << Math.min(4, Math.max(0, connectAttempt - 1)));
        backoff = Math.min(backoff, MAX_RETRY_DELAY_MS);
        backoff += (long) (Math.random() * 500);
        scheduleConnectAttempt(backoff, "retry:" + reason);
    }

    private void refreshGatt(BluetoothGatt g) {
        if (g == null) return;
        try {
            java.lang.reflect.Method m = g.getClass().getMethod("refresh");
            Object ok = m.invoke(g);
            Log.d(TAG, "gatt refresh=" + ok);
        } catch (Exception ignored) {
        }
    }

    private void closeGattQuietly(BluetoothGatt gattToClose, String reason) {
        if (gattToClose == null) return;
        synchronized (this) {
            if (gatt == gattToClose) {
                gatt = null;
            }
            connectTimeoutGeneration++;
        }
        try {
            gattToClose.disconnect();
        } catch (Exception ignored) {
        }
        refreshGatt(gattToClose);
        try {
            gattToClose.close();
        } catch (Exception ignored) {
        }
        Log.d(TAG, "gatt closed (reason=" + reason + ")");
    }

    void onConnectionStateChangeInternal(BluetoothGatt gatt, int status, int newState) {
        synchronized (this) {
            connectTimeoutGeneration++;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "onConnectionStateChange: status=" + status + " newState=" + newState);
            handleGattFailureAndMaybeRetry(gatt, "status=" + status);
            return;
        }

        if (newState == BluetoothProfile.STATE_CONNECTED) {
            isConnected = true;
            Log.d(TAG, "GATT connected; discovering services");
            try {
                gatt.discoverServices();
            } catch (SecurityException ex) {
                Log.e(TAG, "discoverServices failed: missing Bluetooth permission", ex);
            }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            Log.d(TAG, "GATT disconnected");
            isConnected = false;
            isStreaming = false;
            hrMeasurementCharacteristic = null;
            hrSource = HR_SOURCE_NONE;
            lastNotificationPayload = null;
            lastNotificationPayloadBase64 = "";
            lastNotificationPayloadLen = 0;

            if (!userRequestedDisconnect) {
                handleGattFailureAndMaybeRetry(gatt, "disconnected");
            }
        }
    }

    void onServicesDiscoveredInternal(BluetoothGatt gatt, int status) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.e(TAG, "onServicesDiscovered failed: status=" + status);
            return;
        }

        // Diagnostics + raw-capture strategy:
        // - Enumerate ALL services/characteristics
        // - Enable notify/indicate on every characteristic that has CCCD
        // - Still remember HR measurement char so we can decode strict 0x2A37 only
        notifyEnableQueue.clear();
        notifyCountByCharUuid.clear();
        pmdControlPointCharacteristic = null;
        pmdDataCharacteristic = null;
        pmdCommandQueue.clear();
        pmdSettingsPayloadByType.clear();
        pmdPhase = 0;
        pmdStartInProgress = false;
        pmdStarted = false;

        try {
            List<BluetoothGattService> services = gatt.getServices();
            int n = (services == null) ? 0 : services.size();
            Log.d(TAG, "services discovered: " + n);
            if (services != null) {
                for (BluetoothGattService s : services) {
                    if (s == null) continue;
                    Log.d(TAG, "service uuid=" + s.getUuid() + " chars=" + (s.getCharacteristics() == null ? 0 : s.getCharacteristics().size()));
                    List<BluetoothGattCharacteristic> chars = s.getCharacteristics();
                    if (chars == null) continue;
                    for (BluetoothGattCharacteristic ch : chars) {
                        if (ch == null) continue;
                        int props = ch.getProperties();
                        boolean canNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                        boolean canIndicate = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
                        Log.d(TAG, "  char uuid=" + ch.getUuid() + " props=0x" + Integer.toHexString(props)
                                + " notify=" + canNotify + " indicate=" + canIndicate + " cccd=" + (cccd != null));

                        if ((canNotify || canIndicate) && cccd != null) {
                            notifyEnableQueue.add(ch);
                        }

                        if (UUID_POLAR_PMD_CP.equals(ch.getUuid())) {
                            pmdControlPointCharacteristic = ch;
                        } else if (UUID_POLAR_PMD_DATA.equals(ch.getUuid())) {
                            pmdDataCharacteristic = ch;
                        }

                        // Discover HR characteristic for strict decode
                        if (UUID_HR_MEASUREMENT.equals(ch.getUuid())) {
                            hrMeasurementCharacteristic = ch;
                            hrSource = HR_SOURCE_STANDARD_180D;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            Log.w(TAG, "Failed to enumerate services for notify enable", ex);
        }

        // Fallback: if standard HR isn't present, remember proprietary notify uuid if present.
        if (hrMeasurementCharacteristic == null) {
            try {
                BluetoothGattService polarService1 = gatt.getService(UUID_POLAR_SERVICE1);
                if (polarService1 != null) {
                    BluetoothGattCharacteristic polarNotify = polarService1.getCharacteristic(UUID_POLAR_SERVICE1_NOTIFY);
                    if (polarNotify != null) {
                        hrMeasurementCharacteristic = polarNotify;
                        hrSource = HR_SOURCE_POLAR_PROPRIETARY_FB005C26;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        Log.d(TAG, "Will enable notifications on " + notifyEnableQueue.size() + " characteristics");
        if (!startEnableNotificationsQueueStep(gatt)) {
            Log.w(TAG, "Failed to start notification enable queue");
        }
    }

    private boolean startEnableNotificationsQueueStep(BluetoothGatt gatt) {
        if (gatt == null) return false;
        if (notifyEnableQueue.isEmpty()) return false;

        BluetoothGattCharacteristic ch = notifyEnableQueue.peekFirst();
        if (ch == null) {
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        }

        boolean notificationSet = gatt.setCharacteristicNotification(ch, true);
        Log.d(TAG, "setCharacteristicNotification(" + ch.getUuid() + ")=" + notificationSet);

        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
        if (cccd == null) {
            Log.w(TAG, "CCCD missing on " + ch.getUuid() + " (skipping)");
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        }

        try {
            int props = ch.getProperties();
            boolean supportsNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
            boolean supportsIndicate = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
            if (supportsNotify || !supportsIndicate) {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
            }
            boolean writeStarted = gatt.writeDescriptor(cccd);
            Log.d(TAG, "writeDescriptor(CCCD) started=" + writeStarted + " (ch=" + ch.getUuid() + ")");
            return writeStarted;
        } catch (SecurityException ex) {
            Log.e(TAG, "writeDescriptor failed: missing Bluetooth permission", ex);
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        } catch (Exception ex) {
            Log.e(TAG, "writeDescriptor failed", ex);
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        }
    }

    // enableNotifications() replaced by queue-based enable across all notify/indicate characteristics.

    public String getHrSource() {
        return hrSource;
    }

    public int getLastRawLen() {
        return lastNotificationPayloadLen;
    }

    public String getLastRawBase64() {
        return lastNotificationPayloadBase64;
    }

    public long getPacketCounter() {
        return packetCounter;
    }

    public String startRawCsvLogging(String sessionTag) {
        if (context == null) return null;
        return RawCsvLogger.getInstance().start(context, sessionTag);
    }

    public String stopRawCsvLogging() {
        return RawCsvLogger.getInstance().stop();
    }

    void onDescriptorWriteInternal(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        if (descriptor == null) return;
        if (!UUID_CCCD.equals(descriptor.getUuid())) return;

        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "CCCD write failed: status=" + status + " (continuing)");
        }

        // Advance queue regardless of status (best-effort).
        if (!notifyEnableQueue.isEmpty()) {
            notifyEnableQueue.pollFirst();
            if (!notifyEnableQueue.isEmpty()) {
                if (startEnableNotificationsQueueStep(gatt)) {
                    return;
                }
                notifyEnableQueue.clear();
            }
        }

        isStreaming = true;
        Log.d(TAG, "Notifications enabled (raw capture). hrSource=" + hrSource);

        // Best-effort: start PMD streams after CCCDs are enabled.
        // Delay slightly to avoid colliding with the final descriptor write on some stacks.
        mainHandler.postDelayed(() -> maybeStartPmdStreaming(gatt, "auto_after_cccd"), 250);
    }

    void onCharacteristicWriteInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        if (characteristic == null) return;
        if (pmdControlPointCharacteristic == null) return;

        UUID u = characteristic.getUuid();
        if (u == null || !u.equals(pmdControlPointCharacteristic.getUuid())) {
            return;
        }

        if (status != BluetoothGatt.GATT_SUCCESS) {
            Log.w(TAG, "PMD CP write failed: status=" + status);
        }

        // Advance queue regardless (best-effort).
        if (!pmdCommandQueue.isEmpty()) {
            pmdCommandQueue.pollFirst();
        }

        if (!pmdCommandQueue.isEmpty()) {
            mainHandler.postDelayed(() -> writeNextPmdCommand(gatt), 50);
            return;
        }

        // Phase transition: after GET_SETTINGS writes complete, enqueue START commands using cached payload encoding.
        if (pmdPhase == 0) {
            pmdPhase = 1;
            final BluetoothGatt g = gatt;
            // IMPORTANT: GET_SETTINGS responses are indications and can arrive slightly after the writes complete.
            // Wait a short moment to maximize the chance we cached PPI settings (type=0x03, often empty payload).
            mainHandler.postDelayed(() -> {
                try {
                    enqueuePmdStartCommandsFromCached();
                    if (!pmdCommandQueue.isEmpty()) {
                        writeNextPmdCommand(g);
                        return;
                    }
                } catch (Exception ignored) {
                }

                // If there is still nothing to write, finish best-effort.
                pmdStartInProgress = false;
                pmdStarted = true;
                Log.d(TAG, "PMD command sequence completed (best-effort, no START cmds)");
            }, 150);
            return;
        }

        pmdStartInProgress = false;
        pmdStarted = true;
        Log.d(TAG, "PMD command sequence completed (best-effort)");
    }

    public boolean startPpgStream() {
        return startPmd();
    }

    public boolean startPmd() {
        pmdStartRequested = true;
        BluetoothGatt current;
        synchronized (this) {
            current = gatt;
        }
        return maybeStartPmdStreaming(current, "explicit_request");
    }

    private boolean maybeStartPmdStreaming(BluetoothGatt gatt, String reason) {
        if (!pmdStartRequested) return false;
        if (pmdStarted || pmdStartInProgress) return true;
        if (gatt == null) return false;
        if (pmdControlPointCharacteristic == null || pmdDataCharacteristic == null) {
            // Verity Sense can expose PMD; if absent, nothing to do.
            Log.d(TAG, "PMD not available (cp=" + (pmdControlPointCharacteristic != null) + ", data=" + (pmdDataCharacteristic != null) + ")");
            return false;
        }

        // Ensure we're talking to the right service.
        try {
            if (pmdControlPointCharacteristic.getService() == null
                    || pmdControlPointCharacteristic.getService().getUuid() == null
                    || !UUID_POLAR_PMD_SERVICE.equals(pmdControlPointCharacteristic.getService().getUuid())) {
                // Still try, but log it.
                Log.w(TAG, "PMD CP service UUID unexpected: " + (pmdControlPointCharacteristic.getService() == null ? "null" : pmdControlPointCharacteristic.getService().getUuid()));
            }
        } catch (Exception ignored) {
        }

        pmdCommandQueue.clear();

        pmdPhase = 0;

        // Request settings first so we can start using the device's expected payload encoding.
        // Responses are indications on fb005c81; we cache the returned settings payload bytes.
        pmdCommandQueue.add(buildPmdGetSettingsCmd(PMD_MEAS_TYPE_PPG));
        pmdCommandQueue.add(buildPmdGetSettingsCmd(PMD_MEAS_TYPE_ACC));
        pmdCommandQueue.add(buildPmdGetSettingsCmd(PMD_MEAS_TYPE_PPI));

        pmdStartInProgress = true;
        Log.d(TAG, "PMD start requested (reason=" + reason + ") queuedCmds=" + pmdCommandQueue.size());
        return writeNextPmdCommand(gatt);
    }

    private void enqueuePmdStartCommandsFromCached() {
        pmdCommandQueue.clear();

        // Best-effort: if a measurement type is not supported, the GET_SETTINGS response status
        // will be non-zero; we clear any cached payload for that type.
        pmdCommandQueue.add(buildPmdStartCmdFromCached(PMD_MEAS_TYPE_PPG));
        pmdCommandQueue.add(buildPmdStartCmdFromCached(PMD_MEAS_TYPE_ACC));

        // PPI (type=0x03) is delivered via PMD DATA. Its GET_SETTINGS response is often an empty payload.
        // It can arrive slightly later than other types, so allow a fallback start cmd when settings aren't cached yet.
        pmdCommandQueue.add(buildPmdStartCmdFromCached(PMD_MEAS_TYPE_PPI, true));

        // Remove any nulls.
        while (!pmdCommandQueue.isEmpty() && pmdCommandQueue.peekFirst() == null) {
            pmdCommandQueue.pollFirst();
        }
        Log.d(TAG, "PMD start phase queuedCmds=" + pmdCommandQueue.size());
    }

    private byte[] buildPmdStartCmdFromCached(int measurementType) {
        return buildPmdStartCmdFromCached(measurementType, false);
    }

    private byte[] buildPmdStartCmdFromCached(int measurementType, boolean allowFallbackWhenMissing) {
        byte[] settingsPayload = pmdSettingsPayloadByType.get(measurementType);
        if (settingsPayload == null) {
            if (!allowFallbackWhenMissing) {
                // If we never got a successful settings response, do not start (PPG/ACC require the encoding).
                Log.w(TAG, "PMD: no cached settings for type=" + measurementType + " (skipping start)");
                return null;
            }
            Log.w(TAG, "PMD: no cached settings for type=" + measurementType + " (fallback START without payload)");
            return new byte[]{(byte) PMD_OP_START_MEASUREMENT, (byte) measurementType};
        }

        if (settingsPayload.length == 0) {
            return new byte[]{(byte) PMD_OP_START_MEASUREMENT, (byte) measurementType};
        }

        // Prefer building a "selected" settings payload (one value per setting) when we recognize the format.
        // This allows us to request a specific sample rate (e.g., 55Hz for Verity Sense PPG) without heuristics.
        byte[] selected = null;
        if (measurementType == PMD_MEAS_TYPE_PPG) {
            selected = trySelectPmdSettingsPayload(settingsPayload, REQUESTED_PPG_SAMPLE_RATE_HZ);
        } else {
            selected = trySelectPmdSettingsPayload(settingsPayload, -1);
        }
        if (selected != null) {
            settingsPayload = selected;
        }

        byte[] cmd = new byte[2 + settingsPayload.length];
        cmd[0] = (byte) PMD_OP_START_MEASUREMENT;
        cmd[1] = (byte) measurementType;
        System.arraycopy(settingsPayload, 0, cmd, 2, settingsPayload.length);
        return cmd;
    }

    private static int valueSizeBytesForPmdSetting(int settingId) {
        if (settingId == PMD_SETTING_CHANNELS) return 1;
        if (settingId == PMD_SETTING_SAMPLE_RATE) return 2;
        if (settingId == PMD_SETTING_RESOLUTION) return 2;
        if (settingId == PMD_SETTING_RANGE) return 2;
        return -1;
    }

    // Convert GET_SETTINGS "available options" payload into a START payload that selects exactly one value per setting.
    // If targetSampleRateHz > 0 and that value is present in the sample rate options, pick it; otherwise pick the first.
    // Returns null if the payload includes unknown settings or is malformed (caller should fall back to legacy behavior).
    private static byte[] trySelectPmdSettingsPayload(byte[] available, int targetSampleRateHz) {
        if (available == null || available.length < 3) return null;
        try {
            int off = 0;
            // Worst-case selected payload is smaller than available.
            byte[] out = new byte[available.length];
            int outLen = 0;

            while (off + 2 <= available.length) {
                int settingId = available[off] & 0xFF;
                int count = available[off + 1] & 0xFF;
                off += 2;
                if (count <= 0) return null;

                int valueSize = valueSizeBytesForPmdSetting(settingId);
                if (valueSize <= 0) {
                    return null;
                }

                int bytesNeeded = count * valueSize;
                if (off + bytesNeeded > available.length) return null;

                int chosenIndex = 0;
                if (settingId == PMD_SETTING_SAMPLE_RATE && targetSampleRateHz > 0) {
                    // Values are uint16 LE.
                    for (int i = 0; i < count; i++) {
                        int vOff = off + (i * valueSize);
                        int v = (available[vOff] & 0xFF) | ((available[vOff + 1] & 0xFF) << 8);
                        if (v == targetSampleRateHz) {
                            chosenIndex = i;
                            break;
                        }
                    }
                }

                // Emit selected setting: [settingId, 1, chosenValue]
                out[outLen++] = (byte) settingId;
                out[outLen++] = 0x01;

                int chosenOff = off + (chosenIndex * valueSize);
                for (int j = 0; j < valueSize; j++) {
                    out[outLen++] = available[chosenOff + j];
                }

                off += bytesNeeded;
            }

            if (outLen <= 0) return null;
            byte[] trimmed = new byte[outLen];
            System.arraycopy(out, 0, trimmed, 0, outLen);
            return trimmed;
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean writeNextPmdCommand(BluetoothGatt gatt) {
        if (gatt == null) return false;
        if (pmdControlPointCharacteristic == null) return false;
        if (pmdCommandQueue.isEmpty()) return false;

        byte[] cmd = pmdCommandQueue.peekFirst();
        if (cmd == null || cmd.length == 0) {
            pmdCommandQueue.pollFirst();
            return writeNextPmdCommand(gatt);
        }

        try {
            pmdControlPointCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            pmdControlPointCharacteristic.setValue(cmd);
            boolean started = gatt.writeCharacteristic(pmdControlPointCharacteristic);
            Log.d(TAG, "PMD CP write started=" + started + " len=" + cmd.length);
            if (!started) {
                // Avoid tight retry loops.
                pmdStartInProgress = false;
            }
            return started;
        } catch (SecurityException ex) {
            Log.e(TAG, "PMD CP write failed: missing Bluetooth permission", ex);
            pmdStartInProgress = false;
            return false;
        } catch (Exception ex) {
            Log.e(TAG, "PMD CP write failed", ex);
            pmdStartInProgress = false;
            return false;
        }
    }

    private static byte[] buildPmdGetSettingsCmd(int measurementType) {
        return new byte[]{(byte) PMD_OP_GET_MEASUREMENT_SETTINGS, (byte) measurementType};
    }

    // PMD start commands are constructed from cached GET_SETTINGS payload bytes.

    void onCharacteristicChangedInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (characteristic == null) return;

        byte[] value = characteristic.getValue();
        storeRawPayload(value);
        packetCounter++;
        lastAnyNotifyAtMs = System.currentTimeMillis();

        // Cache PMD settings payloads from CP indications so we can start using the encoding the device expects.
        try {
            UUID cu = characteristic.getUuid();
            if (cu != null && cu.equals(UUID_POLAR_PMD_CP) && value != null && value.length >= 5 && (value[0] & 0xFF) == 0xF0) {
                int op = value[1] & 0xFF;
                int type = value[2] & 0xFF;
                int status = value[3] & 0xFF;
                if (op == PMD_OP_GET_MEASUREMENT_SETTINGS) {
                    if (status == 0) {
                        if (value.length > 5) {
                            byte[] payload = new byte[value.length - 5];
                            System.arraycopy(value, 5, payload, 0, payload.length);
                            pmdSettingsPayloadByType.put(type, payload);
                        } else {
                            pmdSettingsPayloadByType.put(type, new byte[0]);
                        }
                    } else {
                        pmdSettingsPayloadByType.remove(type);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        String charUuid = characteristic.getUuid() != null ? characteristic.getUuid().toString() : "";
        long c = 0;
        try {
            Long prev = notifyCountByCharUuid.get(charUuid);
            c = (prev == null ? 0L : prev) + 1L;
            notifyCountByCharUuid.put(charUuid, c);
        } catch (Exception ignored) {
        }

        if (c == 1) {
            String svcUuid = "";
            try {
                if (characteristic.getService() != null && characteristic.getService().getUuid() != null) {
                    svcUuid = characteristic.getService().getUuid().toString();
                }
            } catch (Exception ignored) {
            }
            Log.d(TAG, "notify first: svc=" + svcUuid + " ch=" + charUuid + " len=" + lastNotificationPayloadLen);
        }

        // Only parse standard HR Measurement (0x2A37).
        // All other characteristic payloads are recorded as rawBase64 only.
        boolean isHrMeasurement = false;
        HrRow hrRow = null;
        if (UUID_HR_MEASUREMENT.equals(characteristic.getUuid())) {
            isHrMeasurement = true;
            hrSource = HR_SOURCE_STANDARD_180D;
            hrRow = handleStandardHrMeasurement(value);
        }

        RawCsvLogger logger = RawCsvLogger.getInstance();
        if (logger.isRunning()) {
            String svcUuid = "";
            try {
                if (characteristic.getService() != null && characteristic.getService().getUuid() != null) {
                    svcUuid = characteristic.getService().getUuid().toString();
                }
            } catch (Exception ignored) {
            }
                Integer rowHeartRate = (isHrMeasurement && hrRow != null) ? hrRow.heartRate : null;
                Integer rowRrInterval = (isHrMeasurement && hrRow != null) ? hrRow.rrIntervalMs : null;

                String rowSource = isHrMeasurement ? "HR_2A37" : "RAW";
                logger.logPolar(
                    deviceId,
                    packetCounter,
                    rowSource,
                    lastNotificationPayloadLen,
                    lastNotificationPayloadBase64,
                    rowHeartRate,
                    rowRrInterval,
                    svcUuid,
                    charUuid);
        }
    }

    private static final class HrRow {
        final Integer heartRate;
        final Integer rrIntervalMs;
        final Integer hrvMs;

        HrRow(Integer heartRate, Integer rrIntervalMs, Integer hrvMs) {
            this.heartRate = heartRate;
            this.rrIntervalMs = rrIntervalMs;
            this.hrvMs = hrvMs;
        }
    }

    private static final class PmdRow {
        final Integer ppIntervalMs;
        final Integer ppErrorEstimateMs;
        final Integer ppiHr;
        final Integer ppg0;
        final Integer ppg1;
        final Integer ppg2;
        final Integer ppg3;

        PmdRow(Integer ppIntervalMs, Integer ppErrorEstimateMs, Integer ppiHr,
               Integer ppg0, Integer ppg1, Integer ppg2, Integer ppg3) {
            this.ppIntervalMs = ppIntervalMs;
            this.ppErrorEstimateMs = ppErrorEstimateMs;
            this.ppiHr = ppiHr;
            this.ppg0 = ppg0;
            this.ppg1 = ppg1;
            this.ppg2 = ppg2;
            this.ppg3 = ppg3;
        }
    }

    private static int readS24LE(byte[] b, int offset) {
        int v = (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8) | ((b[offset + 2] & 0xFF) << 16);
        if ((v & 0x00800000) != 0) v |= 0xFF000000;
        return v;
    }

    // PMD DATA frameType is present on some firmware/MTU combinations.
    // Common Polar layout: [0]=type, [1..8]=timestamp(8), [9]=frameType, [10..]=data.
    // Older/MTU-limited captures in this project appeared as 20-byte packets with no frameType.
    private static Integer parsePmdFrameTypeOrNull(byte[] value) {
        if (value == null) return null;
        // Be conservative: treat byte[9] as frameType only when payload is long enough to actually contain
        // frameType + at least one raw PPG sample. Otherwise byte[9] is likely part of data on MTU=20 frames.
        // Known frameType values we handle: 0 (raw/uncompressed).
        if (value.length < 22) return null;
        int ft = value[9] & 0xFF;
        if (ft == 0) return ft;
        return null;
    }

    private PmdRow handlePmdData(byte[] value) {
        if (value == null || value.length < 1) return null;
        int type = value[0] & 0xFF;
        if (type == PMD_MEAS_TYPE_PPG) {
            Integer frameType = parsePmdFrameTypeOrNull(value);

            // If frameType is present, only decode raw/uncompressed frames.
            // Common Polar layout: [0]=type, [1..8]=timestamp(8), [9]=frameType, [10..]=data
            if (frameType != null) {
                if (frameType != 0) return null;
                if (value.length < 22) return null;
                try {
                    int base = 10;
                    int p0 = readS24LE(value, base + 0);
                    int p1 = readS24LE(value, base + 3);
                    int p2 = readS24LE(value, base + 6);
                    int p3 = readS24LE(value, base + 9);
                    currentPpg0 = p0;
                    currentPpg1 = p1;
                    currentPpg2 = p2;
                    currentPpg3 = p3;
                    lastUpdateTime = System.currentTimeMillis();
                    lastPpgDecodedAtMs = lastUpdateTime;
                    return new PmdRow(null, null, null, p0, p1, p2, p3);
                } catch (Exception ignored) {
                }
                return null;
            }

            // Legacy/MTU-limited layout observed in earlier captures:
            // [0] measurement type (0x01)
            // [1..7] device timestamp (7 bytes)
            // [8..19] one PPG sample with 4 channels, each 24-bit signed little-endian
            if (value.length < 20) return null;

            try {
                int base = 8;
                int p0 = readS24LE(value, base + 0);
                int p1 = readS24LE(value, base + 3);
                int p2 = readS24LE(value, base + 6);
                int p3 = readS24LE(value, base + 9);
                currentPpg0 = p0;
                currentPpg1 = p1;
                currentPpg2 = p2;
                currentPpg3 = p3;
                lastUpdateTime = System.currentTimeMillis();
                lastPpgDecodedAtMs = lastUpdateTime;
                return new PmdRow(null, null, null, p0, p1, p2, p3);
            } catch (Exception ignored) {
            }
            return null;
        }

        if (type == PMD_MEAS_TYPE_PPI) {
            if (StrictMode.STRICT_RAW_ONLY) {
                return null;
            }
            // PMD PPI (type=0x03): beat-to-beat interval samples.
            // We keep parsing best-effort, but never fabricate values.
            // Observed (MTU-limited) frames:
            // [0] type (0x03)
            // [1..7] device timestamp (7 bytes)
            // [8..] payload containing 1+ samples.
            // Captures show two possible alignments; try both and pick the more plausible decode.
            try {
                PpiSample a = decodeLastPpiSample(value, 8);
                PpiSample b = decodeLastPpiSample(value, 10);
                PpiSample chosen = chooseMorePlausiblePpi(a, b);
                if (chosen != null && chosen.ppIntervalMs > 0) {
                    currentPpIntervalMs = chosen.ppIntervalMs;
                    currentPpErrorEstimateMs = chosen.ppErrorEstimateMs;
                    currentPpiHr = chosen.hr;

                    // Treat PPI interval as RR interval (ms) for downstream consumers.
                    currentRrIntervalMs = chosen.ppIntervalMs;
                    rrHistoryFromPpiMs.addLast(chosen.ppIntervalMs);
                    while (rrHistoryFromPpiMs.size() > RR_HISTORY_MAX) {
                        rrHistoryFromPpiMs.removeFirst();
                    }
                    Integer rmssdMs = computeRmssdMsOrNull(rrHistoryFromPpiMs);
                    if (rmssdMs != null) {
                        currentHrvMs = rmssdMs;
                    }

                    lastUpdateTime = System.currentTimeMillis();
                    lastPpiDecodedAtMs = lastUpdateTime;
                    return new PmdRow(chosen.ppIntervalMs, chosen.ppErrorEstimateMs, chosen.hr, null, null, null, null);
                }
            } catch (Exception ignored) {
            }
        }

        return null;
    }

    private static final class PpiSample {
        final int hr;
        final int ppIntervalMs;
        final int ppErrorEstimateMs;
        final int flags;

        PpiSample(int hr, int ppIntervalMs, int ppErrorEstimateMs, int flags) {
            this.hr = hr;
            this.ppIntervalMs = ppIntervalMs;
            this.ppErrorEstimateMs = ppErrorEstimateMs;
            this.flags = flags;
        }
    }

    private static int scorePpi(PpiSample s) {
        if (s == null) return -1;
        int score = 0;
        // Polar PPI interval is typically in milliseconds.
        if (s.ppIntervalMs >= 250 && s.ppIntervalMs <= 2500) score += 4;
        if (s.ppErrorEstimateMs >= 0 && s.ppErrorEstimateMs <= 250) score += 2;
        if (s.hr >= 20 && s.hr <= 240) score += 1;
        // Flags are not validated here; keep neutral.
        return score;
    }

    private static PpiSample chooseMorePlausiblePpi(PpiSample a, PpiSample b) {
        int sa = scorePpi(a);
        int sb = scorePpi(b);
        if (sb > sa) return b;
        if (sa >= 0) return a;
        return b;
    }

    // Attempts to decode the last complete PPI sample starting at sampleStart.
    // Sample layout follows Polar's typical PPI sample: hr(u8), ppInterval(u16 LE), ppErrorEstimate(u16 LE), flags(u8).
    private static PpiSample decodeLastPpiSample(byte[] value, int sampleStart) {
        if (value == null) return null;
        if (sampleStart < 0) return null;
        if (value.length < sampleStart + 6) return null;

        int offset = sampleStart;
        PpiSample last = null;
        while (offset + 6 <= value.length) {
            int hr = value[offset] & 0xFF;
            int pp = (value[offset + 1] & 0xFF) | ((value[offset + 2] & 0xFF) << 8);
            int err = (value[offset + 3] & 0xFF) | ((value[offset + 4] & 0xFF) << 8);
            int flags = value[offset + 5] & 0xFF;
            last = new PpiSample(hr, pp, err, flags);
            offset += 6;
        }
        return last;
    }

    // Best-effort decode for Polar proprietary PPI notifications on fb005c26.
    // Payload is observed as N records of 7 bytes:
    // [seq(u8), hr(u8), ppInterval(u16 LE), ppErrorEstimate(u16 LE), flags(u8)]
    private PpiSample decodePolarService1PpiOrNull(byte[] value) {
        if (value == null || value.length < 7) return null;
        PpiSample last = null;
        for (int off = 0; off + 7 <= value.length; off += 7) {
            int hr = value[off + 1] & 0xFF;
            int pp = (value[off + 2] & 0xFF) | ((value[off + 3] & 0xFF) << 8);
            int err = (value[off + 4] & 0xFF) | ((value[off + 5] & 0xFF) << 8);
            int flags = value[off + 6] & 0xFF;

            // Only accept plausible intervals; never fabricate values.
            if (pp < 250 || pp > 2500) continue;
            if (err < 0 || err > 5000) continue;

            rrHistoryFromPpiMs.addLast(pp);
            while (rrHistoryFromPpiMs.size() > RR_HISTORY_MAX) {
                rrHistoryFromPpiMs.removeFirst();
            }

            last = new PpiSample(hr, pp, err, flags);
        }
        return last;
    }

    private void storeRawPayload(byte[] value) {
        if (value == null) {
            lastNotificationPayload = null;
            lastNotificationPayloadBase64 = "";
            lastNotificationPayloadLen = 0;
            return;
        }

        // Copy to avoid referencing mutable buffer.
        byte[] copy = new byte[value.length];
        System.arraycopy(value, 0, copy, 0, value.length);
        lastNotificationPayload = copy;
        lastNotificationPayloadLen = copy.length;
        lastNotificationPayloadBase64 = Base64.encodeToString(copy, Base64.NO_WRAP);
    }

    // Strict parsing of STANDARD Heart Rate Measurement (0x2A37) only.
    private HrRow handleStandardHrMeasurement(byte[] value) {
        if (value == null || value.length < 2) return null;

        try {
            int flags = value[0] & 0xFF;
            boolean hrIs16Bit = (flags & 0x01) != 0;
            boolean rrPresent = (flags & 0x10) != 0;

            int index = 1;
            Integer hr;
            if (hrIs16Bit) {
                if (value.length < index + 2) return null;
                hr = (value[index] & 0xFF) | ((value[index + 1] & 0xFF) << 8);
                index += 2;
            } else {
                hr = value[index] & 0xFF;
                index += 1;
            }

            // Update values only when the decoded HR is plausible.
            if (hr >= 0 && hr <= 255) {
                currentHeartRate = hr;
                lastUpdateTime = System.currentTimeMillis();
            }

            // RR interval is part of the standard characteristic payload; we can decode it without deriving extra metrics.
            Integer rrMs = null;
            if (rrPresent) {
                Integer lastRrMs = null;
                while (value.length >= index + 2) {
                    int rr1024 = (value[index] & 0xFF) | ((value[index + 1] & 0xFF) << 8);
                    index += 2;
                    int rr = (int) Math.round(rr1024 * (1000.0 / 1024.0));
                    if (rr > 0) {
                        lastRrMs = rr;
                        rrHistoryMs.addLast(rr);
                        while (rrHistoryMs.size() > RR_HISTORY_MAX) {
                            rrHistoryMs.removeFirst();
                        }
                    }
                }
                if (lastRrMs != null && lastRrMs > 0) rrMs = lastRrMs;
            }

            currentRrIntervalMs = (rrMs == null) ? 0 : rrMs;

            Integer rmssdMs = computeRmssdMsOrNull(rrHistoryMs);
            if (rmssdMs != null) {
                currentHrvMs = rmssdMs;
            }
            return new HrRow(hr, rrMs, rmssdMs);
        } catch (Exception ex) {
            // Pure/raw: ignore decode errors.
        }

        return null;
    }

    private static Integer computeRmssdMsOrNull(Deque<Integer> rrMs) {
        if (rrMs == null || rrMs.size() < 2) return null;
        int n = rrMs.size();
        int[] v = new int[n];
        int i = 0;
        for (Integer x : rrMs) {
            v[i++] = (x == null) ? 0 : x;
        }

        double sumSq = 0.0;
        int count = 0;
        for (int k = 1; k < v.length; k++) {
            int a = v[k - 1];
            int b = v[k];
            if (a <= 0 || b <= 0) continue;
            int d = b - a;
            sumSq += (double) d * (double) d;
            count++;
        }
        if (count <= 0) return null;
        double rmssd = Math.sqrt(sumSq / count);
        if (!Double.isFinite(rmssd) || rmssd <= 0.0) return null;
        return (int) Math.round(rmssd);
    }
    
    public PolarData getLatestData() {
        PolarData data = new PolarData();
        data.heartRate = currentHeartRate;
        data.rrInterval = currentRrIntervalMs;
        data.heartRateVariability = currentHrvMs;
        data.ppg0 = currentPpg0;
        data.ppg1 = currentPpg1;
        data.ppg2 = currentPpg2;
        data.ppg3 = currentPpg3;
        data.ppInterval = currentPpIntervalMs;
        data.ppErrorEstimate = currentPpErrorEstimateMs;
        data.ppiHr = currentPpiHr;
        data.timestamp = lastUpdateTime;
        data.isConnected = isConnected;
        return data;
    }

    public String getLatestDataJson() {
        PolarData data = getLatestData();

        boolean ppgAvailable = false;
        long now = System.currentTimeMillis();
        if (isConnected && lastPpgDecodedAtMs > 0 && (now - lastPpgDecodedAtMs) <= PPG_AVAILABLE_WINDOW_MS) {
            ppgAvailable = true;
        }

        boolean isRealSensor = isConnected && packetCounter > 0 && lastNotificationPayloadLen > 0;

        boolean ppIntervalAvailable = !StrictMode.STRICT_RAW_ONLY && (data.ppInterval > 0);
        boolean rrAvailable = data.rrInterval > 0;
        boolean hrAvailable = data.heartRate > 0;
        boolean hrvAvailable = data.heartRateVariability > 0;

        return "{"
            + "\"heartRate\":" + (hrAvailable ? Integer.toString(data.heartRate) : (StrictMode.STRICT_RAW_ONLY ? "null" : Integer.toString(data.heartRate))) + "," 
            + "\"rrInterval\":" + (rrAvailable ? Integer.toString(data.rrInterval) : (StrictMode.STRICT_RAW_ONLY ? "null" : Integer.toString(data.rrInterval))) + "," 
            + "\"ppInterval\":" + (ppIntervalAvailable ? Integer.toString(data.ppInterval) : (StrictMode.STRICT_RAW_ONLY ? "null" : Integer.toString(data.ppInterval))) + "," 
            + "\"ppIntervalAvailable\":" + ppIntervalAvailable + "," 
            + "\"heartRateVariability\":" + (hrvAvailable ? Integer.toString(data.heartRateVariability) : (StrictMode.STRICT_RAW_ONLY ? "null" : Integer.toString(data.heartRateVariability))) + "," // hrv → heartRateVariability
                + "\"ppgAvailable\":" + ppgAvailable + "," 
                + "\"timestamp\":" + data.timestamp + ","
                + "\"deviceId\":\"" + deviceId + "\","
                + "\"isRealSensor\":" + isRealSensor + ","
                + "\"isConnected\":" + data.isConnected + ","
                + "\"hrSource\":\"" + hrSource + "\","
                + "\"packetCounter\":" + packetCounter + ","
                + "\"rawLen\":" + lastNotificationPayloadLen + ","
                + "\"rawBase64\":\"" + lastNotificationPayloadBase64 + "\","
                + "\"sensorType\":\"Polar\""
                + "}";
    }
    
    public String getConnectionStatus() {
        if (isConnected && isStreaming) return "Connected (HR notifications enabled, source=" + hrSource + ")";
        if (isConnected) return "Connected (waiting for HR notifications, source=" + hrSource + ")";
        return "Disconnected";
    }
    
    public int getCurrentHeartRate() {
        return currentHeartRate;
    }
    
    public boolean isConnected() {
        return isConnected;
    }
    
    public void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean isUserInitiated) {
        Log.d(TAG, "Disconnecting");
        if (isUserInitiated) {
            userRequestedDisconnect = true;
        }
        synchronized (this) {
            connectTimeoutGeneration++;
        }
        // Cancel only our pending runnables (do not clear the whole handler queue).
        if (pendingConnectRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectRunnable);
            pendingConnectRunnable = null;
        }
        if (pendingConnectTimeoutRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectTimeoutRunnable);
            pendingConnectTimeoutRunnable = null;
        }

        BluetoothGatt localGatt;
        synchronized (this) {
            localGatt = gatt;
            gatt = null;
        }

        hrMeasurementCharacteristic = null;
        pmdControlPointCharacteristic = null;
        pmdDataCharacteristic = null;
        pmdCommandQueue.clear();
        pmdSettingsPayloadByType.clear();
        pmdPhase = 0;
        pmdStartInProgress = false;
        pmdStarted = false;
        isStreaming = false;
        isConnected = false;
        hrSource = HR_SOURCE_NONE;
        lastNotificationPayload = null;
        lastNotificationPayloadBase64 = "";
        lastNotificationPayloadLen = 0;

        closeGattQuietly(localGatt, isUserInitiated ? "user" : "reset");
        Log.d(TAG, "Disconnected");
    }
    
    public void cleanup() {
        Log.d(TAG, "Cleaning up");
        disconnect();
        Log.d(TAG, "Cleanup completed");
    }
    
    // 추가된 public 메서드들
    public void setPowerSaveMode(boolean enabled) {
        Log.d(TAG, "setPowerSaveMode: " + enabled);
        // 전원 절약 모드 설정 구현
    }
    
    public String getDebugInfo() {
        StringBuilder debug = new StringBuilder();
        debug.append("PolarBridge Debug Info:\n");
        debug.append("Connected: ").append(isConnected).append("\n");
        debug.append("Streaming: ").append(isStreaming).append("\n");
        debug.append("Device ID: ").append(deviceId).append("\n");
        debug.append("Current HR: ").append(currentHeartRate).append("\n");
        debug.append("Last Update: ").append(lastUpdateTime).append("\n");
        return debug.toString();
    }
    
    public void connectToService(String serviceUuid, String charUuid) {
        Log.d(TAG, "connectToService: " + serviceUuid + ", char: " + charUuid);
        // BLE 서비스/특성 연결 구현
    }
    
    public void writeToCharacteristic(String serviceUuid, String charUuid, byte[] data) {
        Log.d(TAG, "writeToCharacteristic: " + serviceUuid + ", char: " + charUuid + ", data length: " + (data == null ? 0 : data.length));
        // BLE 특성 쓰기 구현
    }
    
    public void shutdown() {
        Log.d(TAG, "Shutting down PolarBridge");
        cleanup();
    }
}