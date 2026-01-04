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
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Shimmer3 GSR+ Bridge - REAL Hardware Implementation
 * Target MAC: FD:55:7A:AB:FE:75
 * 
 * This class attempts to connect to actual Shimmer3 GSR+ hardware
 * and collect real sensor data via Bluetooth communication
 */
public class Shimmer3Bridge {
    private static final String TAG = "Shimmer3Bridge_REAL";
    private static final String TARGET_MAC = "FD:55:7A:AB:FE:75";

    // Connection stability: avoid immediate reconnect after close, and retry with backoff.
    private static final long CONNECT_SETTLE_DELAY_MS = 3000;
    private static final long RETRY_BASE_DELAY_MS = 3000;
    private static final long MAX_RETRY_DELAY_MS = 30000;
    // -1 means keep retrying until connected (or user disconnects).
    private static final int MAX_CONNECT_RETRIES = -1;

    // If connectGatt starts but callbacks never arrive, recover via timeout.
    private static final long CONNECT_TIMEOUT_MS = 12000;

    // Serialize connectGatt starts across Polar/Shimmer to avoid BLE stack confusion.
    private static final long GLOBAL_CONNECT_GAP_MS = 2500;

    // CYSPP profile UUIDs (as observed in nRF Connect)
    private static final UUID UUID_CYSPP_SERVICE = UUID.fromString("65333333-a115-11e2-9e9a-0800200ca100");
    private static final UUID UUID_CYSPP_ACK_DATA = UUID.fromString("65333333-a115-11e2-9e9a-0800200ca101");
    private static final UUID UUID_CYSPP_UNACK_DATA = UUID.fromString("65333333-a115-11e2-9e9a-0800200ca102");
    private static final UUID UUID_CYSPP_RX_FLOW = UUID.fromString("65333333-a115-11e2-9e9a-0800200ca103");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // BtStream-like commands (minimal)
    private static final byte CMD_START_STREAMING = 0x07;
    private static final byte CMD_STOP_STREAMING = 0x20;
    
    private boolean isConnected = false;
    private boolean isStreaming = false;
    private ScheduledExecutorService sensorDataCollector;
    private Object context;

    private Context androidContext;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic[] notifyEnableOrder;
    private int notifyEnableCursor = 0;
    private final Deque<BluetoothGattCharacteristic> notifyEnableQueue = new ArrayDeque<>();
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic flowCharacteristic;
    private long packetCounter = 0;
    private int lastPacketSize = 0;

    private final Object gattLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String requestedDeviceAddress = null;
    private int connectAttempt = 0;
    private volatile boolean userRequestedDisconnect = false;

    private volatile long lastConnectStartUptimeMs = 0L;
    private volatile int connectTimeoutGeneration = 0;

    // Track only our own scheduled runnables; avoid removeCallbacksAndMessages(null).
    private Runnable pendingConnectRunnable = null;
    private Runnable pendingConnectTimeoutRunnable = null;

    // Pure/raw mode: expose last notification payload without parsing.
    private volatile byte[] lastNotificationPayload = null;
    private volatile String lastNotificationPayloadBase64 = "";

    // Shimmer streaming packets are often framed and can contain multiple sensor frames per BLE notification.
    // We reassemble a byte stream and split on 0xC3 terminators (observed in captured packets).
    private final Object shimmerParseLock = new Object();
    private final ByteArrayOutputStream shimmerRxBuffer = new ByteArrayOutputStream(512);
    private static final int SHIMMER_FRAME_TERMINATOR = 0xC3;
    private static final int SHIMMER_COMMON_FRAME_LEN = 13; // bytes between terminators

    private static final class DecodedFrame {
        final int frameLen;
        final int status;
        final int w0;
        final int w1;
        final int w2;
        final int w3;
        final int w4;
        final int w5;

        DecodedFrame(int frameLen, int status, int w0, int w1, int w2, int w3, int w4, int w5) {
            this.frameLen = frameLen;
            this.status = status;
            this.w0 = w0;
            this.w1 = w1;
            this.w2 = w2;
            this.w3 = w3;
            this.w4 = w4;
            this.w5 = w5;
        }
    }

    // Last decoded frame fields (raw)
    private volatile int lastFrameLen = 0;
    private volatile int lastFrameStatusByte = 0;
    private volatile int adc0 = 0, adc1 = 0, adc2 = 0, adc3 = 0, adc4 = 0, adc5 = 0;

    // Track whether we have a recently-decoded frame (so UI/JSON can be honest about availability).
    private static final long DECODE_FRESH_MS = 2000;
    private volatile boolean haveDecodedFrame = false;
    private volatile long lastDecodedAtMs = 0L;
    private volatile String lastDecodedCharUuid = "";

    private volatile long frameCounter = 0;
    private final Map<Integer, Long> frameLenHistogram = new HashMap<>();

    private volatile byte lastCommandSent = 0x00;
    private volatile long lastCommandSentAtMs = 0L;

    // Flow-control + start sequencing: Android GATT allows one outstanding write at a time.
    private volatile boolean pendingStartStreamingAfterFlowCredits = false;
    private volatile int lastFlowCreditsSent = 0;
    private volatile int lastFlowCreditIndicated = 0;
    
    // Real sensor data values
    private int currentGsrRaw = 0;
    private Double currentGsrResistance = null;
    private Double currentGsrConductance = null;
    private int currentPpgRaw = 0;
    private int currentAccelX = 0, currentAccelY = 0, currentAccelZ = 0;
    private int currentGyroX = 0, currentGyroY = 0, currentGyroZ = 0;
    private long lastUpdateTime = System.currentTimeMillis();
    
    // Hardware connection state
    private boolean hardwareDetected = false;

    private final BluetoothGattCallback gattCallback = new ShimmerGattCallback(this);

    // 기본 생성자 - Unity에서 AndroidJavaObject로 인스턴스화하기 위해 필요
    public Shimmer3Bridge() {
        System.out.println("[SHIMMER_DEBUG] Default constructor called");
    }

    public static class Shimmer3Data {
        public int gsrRaw = 0;
        public double gsrResistance = 0.0;
        public double gsrConductance = 0.0;
        public boolean gsrRawAvailable = false;
        public boolean gsrResistanceAvailable = false;
        public boolean gsrConductanceAvailable = false;
        public int ppgRaw = 0;
        public boolean ppgRawAvailable = false;
        // Explicit raw ADC visibility (for UI/debug; values are device/firmware-defined)
        public int intAdc = 0;
        public int extAdc = 0;
        public boolean intAdcAvailable = false;
        public boolean extAdcAvailable = false;
        public int adc0 = 0, adc1 = 0, adc2 = 0, adc3 = 0, adc4 = 0, adc5 = 0;
        public int frameLen = 0;
        public int frameStatus = 0;
        public int accelX = 0, accelY = 0, accelZ = 0;
        public int gyroX = 0, gyroY = 0, gyroZ = 0;
        public boolean accelAvailable = false;
        public boolean gyroAvailable = false;
        public boolean isConnected = false;
        public long timestamp = System.currentTimeMillis();
    }

    public void initialize(Object context) {
        this.context = context;
        if (context instanceof Context) {
            this.androidContext = (Context) context;
        } else {
            this.androidContext = null;
        }

        adapter = BluetoothAdapter.getDefaultAdapter();
        System.out.println("[SHIMMER_DEBUG] ========== SHIMMER3 BRIDGE INITIALIZATION ===========");
        System.out.println("[SHIMMER_DEBUG] Initializing for REAL hardware connection");
        System.out.println("[SHIMMER_DEBUG] Target device MAC: " + TARGET_MAC);
        System.out.println("[SHIMMER_DEBUG] Expected Service UUID: 65333333-a115-11e2-9e9a-0800200ca100");
        System.out.println("[SHIMMER_DEBUG] Context received: " + (context != null ? "Valid" : "NULL"));
        
        // Reset connection state
        isConnected = false;
        isStreaming = false;
        hardwareDetected = false;

        packetCounter = 0;
        lastPacketSize = 0;
        notifyCharacteristic = null;
        writeCharacteristic = null;

        if (gatt != null) {
            try {
                gatt.close();
            } catch (Exception ignored) {
            }
            gatt = null;
        }
        
        // Initialize sensor values to zero (will be populated by real hardware)
        currentGsrRaw = 0;
        currentPpgRaw = 0;
        currentAccelX = currentAccelY = currentAccelZ = 0;
        currentGyroX = currentGyroY = currentGyroZ = 0;
        
        System.out.println("SHIMMER_REAL: Bridge ready for hardware connection");

        // Auto-connect on init is disabled to avoid overlapping connectGatt calls
        // (which often increases 133/147 style failures). Use the explicit Connect action.
    }

    public boolean connect(String deviceAddress) {
        System.out.println("[SHIMMER_DEBUG] ========== CONNECTION ATTEMPT ===========");
        System.out.println("[SHIMMER_DEBUG] Attempting connection to: " + deviceAddress);
        System.out.println("[SHIMMER_DEBUG] Expected MAC: " + TARGET_MAC);
        System.out.println("[SHIMMER_DEBUG] MAC match: " + (TARGET_MAC.equals(deviceAddress) ? "YES" : "NO"));

        if (deviceAddress == null || deviceAddress.trim().isEmpty()) {
            deviceAddress = TARGET_MAC;
        }

        requestedDeviceAddress = deviceAddress;
        userRequestedDisconnect = false;
        
        if (androidContext == null) {
            System.out.println("SHIMMER_REAL: connect failed - android Context is null (call initialize(activity) first)");
            return false;
        }
        if (adapter == null) {
            System.out.println("SHIMMER_REAL: connect failed - BluetoothAdapter is null");
            return false;
        }

        // Validate address early so Unity can get immediate feedback.
        try {
            adapter.getRemoteDevice(deviceAddress);
        } catch (IllegalArgumentException ex) {
            System.out.println("SHIMMER_REAL: connect failed - invalid device address: " + deviceAddress);
            return false;
        }

        // If we're already connected/connecting to this device (e.g., auto-connect on init),
        // do NOT reset the GATT. Resetting here can interrupt an active streaming session.
        BluetoothGatt currentGatt;
        synchronized (gattLock) {
            currentGatt = gatt;
        }
        String currentAddr = null;
        try {
            if (currentGatt != null && currentGatt.getDevice() != null) {
                currentAddr = currentGatt.getDevice().getAddress();
            }
        } catch (Exception ignored) {
        }

        if (currentGatt != null && currentAddr != null && currentAddr.equalsIgnoreCase(deviceAddress)) {
            System.out.println(
                    "SHIMMER_REAL: connect(): already have GATT for " + currentAddr
                            + " (isConnected=" + isConnected + ", isStreaming=" + isStreaming + ") - skipping reset");

            // If connected but not streaming yet, try to start streaming without reconnect.
            if (isConnected && hardwareDetected && !isStreaming && writeCharacteristic != null) {
                System.out.println("SHIMMER_REAL: connect(): starting streaming without reconnect");
                sendCommand(currentGatt, CMD_START_STREAMING);
            }
            return true;
        }

        // Stop any existing connections (close + null gatt), then delay reconnect to reduce GATT_ERROR(133).
        disconnectInternal(false);

        connectAttempt = 0;
        scheduleConnectAttempt(CONNECT_SETTLE_DELAY_MS, "initial");
        return true;
    }

    private void scheduleConnectAttempt(long delayMs, String reason) {
        final String addr = requestedDeviceAddress;
        if (addr == null) {
            System.out.println("SHIMMER_REAL: scheduleConnectAttempt skipped - no requested device address");
            return;
        }
        if (androidContext == null || adapter == null) {
            System.out.println("SHIMMER_REAL: scheduleConnectAttempt skipped - context/adapter not ready");
            return;
        }

        final int attemptNumber = connectAttempt + 1;
        final String maxStr = (MAX_CONNECT_RETRIES < 0) ? "inf" : String.valueOf(MAX_CONNECT_RETRIES);
        System.out.println("SHIMMER_REAL: scheduling connect attempt " + attemptNumber + "/" + maxStr + " in " + delayMs + "ms (reason=" + reason + ")");

        if (pendingConnectRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectRunnable);
        }
        pendingConnectRunnable = () -> {
            if (userRequestedDisconnect) {
                System.out.println("SHIMMER_REAL: connect attempt aborted - user requested disconnect");
                return;
            }
            connectAttempt++;
            startConnectGatt(addr);
        };
        mainHandler.postDelayed(pendingConnectRunnable, Math.max(0, delayMs));
    }

    private void startConnectGatt(String deviceAddress) {
        BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(deviceAddress);
        } catch (IllegalArgumentException ex) {
            System.out.println("SHIMMER_REAL: connect failed - invalid device address: " + deviceAddress);
            return;
        }

        BleConnectGate.runOrPost(mainHandler, GLOBAL_CONNECT_GAP_MS, () -> {
            if (userRequestedDisconnect) {
                System.out.println("SHIMMER_REAL: startConnectGatt aborted - user requested disconnect");
                return;
            }

            BluetoothGatt newGatt;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    newGatt = device.connectGatt(androidContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
                } else {
                    newGatt = device.connectGatt(androidContext, false, gattCallback);
                }
            } catch (SecurityException ex) {
                System.out.println("SHIMMER_REAL: connectGatt failed - missing Bluetooth permission: " + ex.getMessage());
                handleGattFailureAndMaybeRetry(null, "security_exception");
                return;
            } catch (Exception ex) {
                System.out.println("SHIMMER_REAL: connectGatt failed: " + ex.getMessage());
                handleGattFailureAndMaybeRetry(null, "connectGatt_exception");
                return;
            }

            lastConnectStartUptimeMs = SystemClock.uptimeMillis();

            synchronized (gattLock) {
                BluetoothGatt old = gatt;
                gatt = newGatt;
                connectTimeoutGeneration++;
                if (old != null && old != newGatt) {
                    closeGattQuietly(old, "replaced");
                }
            }

            System.out.println("SHIMMER_REAL: connectGatt started (attempt=" + connectAttempt + ")");
            armConnectTimeout(newGatt);
        });
    }

    private void armConnectTimeout(BluetoothGatt forGatt) {
        final int gen;
        synchronized (gattLock) {
            gen = connectTimeoutGeneration;
        }
        if (pendingConnectTimeoutRunnable != null) {
            mainHandler.removeCallbacks(pendingConnectTimeoutRunnable);
        }
        pendingConnectTimeoutRunnable = () -> {
            if (userRequestedDisconnect) {
                return;
            }
            BluetoothGatt current;
            synchronized (gattLock) {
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
            System.out.println("SHIMMER_REAL: connect timeout after " + sinceStart + "ms (attempt=" + connectAttempt + ")");
            handleGattFailureAndMaybeRetry(forGatt, "connect_timeout");
        };
        mainHandler.postDelayed(pendingConnectTimeoutRunnable, CONNECT_TIMEOUT_MS);
    }
    
    void onConnectionStateChangeInternal(BluetoothGatt gatt, int status, int newState) {
        synchronized (gattLock) {
            connectTimeoutGeneration++;
        }
        System.out.println("SHIMMER_REAL: onConnectionStateChange status=" + status + " newState=" + newState);

        if (status != BluetoothGatt.GATT_SUCCESS) {
            System.out.println("SHIMMER_REAL: GATT connection failure status=" + status + " (attempt=" + connectAttempt + ")");
            handleGattFailureAndMaybeRetry(gatt, "status=" + status);
            return;
        }

        if (newState == BluetoothProfile.STATE_CONNECTED) {
            isConnected = true;
            hardwareDetected = true;
            System.out.println("SHIMMER_REAL: GATT connected; discovering services");

            // Best-effort stability/throughput improvements.
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                }
            } catch (Exception ignored) {
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    gatt.requestMtu(185);
                }
            } catch (Exception ignored) {
            }

            try {
                gatt.discoverServices();
            } catch (SecurityException ex) {
                System.out.println("SHIMMER_REAL: discoverServices failed - missing Bluetooth permission: " + ex.getMessage());
            }
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            System.out.println("SHIMMER_REAL: GATT disconnected (attempt=" + connectAttempt + ")");
            handleGattFailureAndMaybeRetry(gatt, "disconnected");
        }
    }

    private void handleGattFailureAndMaybeRetry(BluetoothGatt failingGatt, String reason) {
        closeGattQuietly(failingGatt, reason);

        isConnected = false;
        isStreaming = false;
        hardwareDetected = false;
        notifyCharacteristic = null;
        writeCharacteristic = null;
        lastNotificationPayload = null;
        lastNotificationPayloadBase64 = "";

        if (userRequestedDisconnect) {
            System.out.println("SHIMMER_REAL: not retrying - user requested disconnect");
            return;
        }

        if (MAX_CONNECT_RETRIES >= 0 && connectAttempt >= MAX_CONNECT_RETRIES) {
            System.out.println("SHIMMER_REAL: giving up after " + connectAttempt + " attempts (lastReason=" + reason + ")");
            return;
        }

        long backoff = RETRY_BASE_DELAY_MS * (1L << Math.min(4, Math.max(0, connectAttempt - 1)));
        backoff = Math.min(backoff, MAX_RETRY_DELAY_MS);
        // Add small jitter to avoid resonating with the BLE stack/other connection attempts.
        backoff += (long) (Math.random() * 500);
        scheduleConnectAttempt(backoff, "retry:" + reason);
    }

    private void refreshGatt(BluetoothGatt g) {
        if (g == null) return;
        try {
            java.lang.reflect.Method m = g.getClass().getMethod("refresh");
            Object ok = m.invoke(g);
            System.out.println("SHIMMER_REAL: gatt refresh=" + ok);
        } catch (Exception ignored) {
        }
    }

    private void closeGattQuietly(BluetoothGatt gattToClose, String reason) {
        if (gattToClose == null) return;

        synchronized (gattLock) {
            if (gatt == gattToClose) {
                gatt = null;
            }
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

        System.out.println("SHIMMER_REAL: gatt closed (reason=" + reason + ")");
    }

    void onServicesDiscoveredInternal(BluetoothGatt gatt, int status) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            System.out.println("SHIMMER_REAL: onServicesDiscovered failed: status=" + status);
            return;
        }

        // Dump services for diagnostics.
        try {
            List<BluetoothGattService> services = gatt.getServices();
            int n = (services == null) ? 0 : services.size();
            System.out.println("SHIMMER_REAL: services discovered: " + n);
            if (services != null) {
                for (BluetoothGattService s : services) {
                    if (s == null) continue;
                    UUID su = s.getUuid();
                    int c = (s.getCharacteristics() == null) ? 0 : s.getCharacteristics().size();
                    System.out.println("SHIMMER_REAL: service uuid=" + su + " chars=" + c);
                }
            }
        } catch (Exception ignored) {
        }

        BluetoothGattService cyService = gatt.getService(UUID_CYSPP_SERVICE);
        BluetoothGattCharacteristic unack = null;
        BluetoothGattCharacteristic ack = null;
        BluetoothGattCharacteristic rxFlow = null;
        if (cyService == null) {
            System.out.println("SHIMMER_REAL: CYSPP service not found: " + UUID_CYSPP_SERVICE + " (will still subscribe to all notify characteristics)");
        } else {
            unack = cyService.getCharacteristic(UUID_CYSPP_UNACK_DATA);
            ack = cyService.getCharacteristic(UUID_CYSPP_ACK_DATA);
            rxFlow = cyService.getCharacteristic(UUID_CYSPP_RX_FLOW);
        }

        // Prefer notify on UNACK (0CA102). Some firmwares may instead notify/indicate on ACK.
        notifyCharacteristic = (unack != null) ? unack : ack;

        // Prefer writing commands to ACK (0CA101). Many Shimmer firmwares expect control writes there.
        writeCharacteristic = null;
        if (ack != null && ((ack.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                || (ack.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)) {
            writeCharacteristic = ack;
        } else if (unack != null && ((unack.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                || (unack.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)) {
            writeCharacteristic = unack;
        }

        System.out.println("SHIMMER_REAL: Found chars - ack=" + (ack != null) + " unack=" + (unack != null) + " rxFlow=" + (rxFlow != null));
        System.out.println("SHIMMER_REAL: notifyChar=" + (notifyCharacteristic != null ? notifyCharacteristic.getUuid() : "null")
                + " writeChar=" + (writeCharacteristic != null ? writeCharacteristic.getUuid() : "null"));

        // Keep RX_FLOW separately for possible credit-based flow control.
        flowCharacteristic = rxFlow;

        // Diagnostic: print characteristic properties for all CYSPP chars we know about.
        logCharProps("ack", ack);
        logCharProps("unack", unack);
        logCharProps("rxFlow", rxFlow);

        if (notifyCharacteristic == null) {
            System.out.println("SHIMMER_REAL: No notify-capable characteristic found (expected 0CA102)");
            return;
        }

        // Robustness + diagnostics:
        // Enable notifications/indications for every notifiable characteristic across ALL services.
        notifyEnableQueue.clear();
        try {
            List<BluetoothGattService> services = gatt.getServices();
            List<String> seen = new ArrayList<>();
            if (services != null) {
                for (BluetoothGattService s : services) {
                    if (s == null) continue;
                    UUID su = s.getUuid();
                    // Restrict notify/indicate enabling to the CYSPP service only to avoid
                    // attempting CCCD writes on unrelated services that may fail on some devices.
                    if (!UUID_CYSPP_SERVICE.equals(su)) continue;
                    List<BluetoothGattCharacteristic> chars = s.getCharacteristics();
                    if (chars == null) continue;
                    for (BluetoothGattCharacteristic ch : chars) {
                        if (ch == null) continue;
                        UUID cu = ch.getUuid();
                        if (su == null || cu == null) continue;
                        String key = su.toString() + "/" + cu.toString();
                        if (seen.contains(key)) continue;
                        seen.add(key);

                        int props = ch.getProperties();
                        boolean canNotify = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
                        boolean canIndicate = (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
                        if ((canNotify || canIndicate) && cccd != null) {
                            notifyEnableQueue.add(ch);
                        }
                    }
                }
            }
        } catch (Exception ex) {
            System.out.println("SHIMMER_REAL: Failed to enumerate services for notify enable: " + ex.getMessage());
        }

        // Fallback to known ordering if enumeration somehow produced nothing.
        if (notifyEnableQueue.isEmpty()) {
            if (unack != null) notifyEnableQueue.add(unack);
            if (ack != null) notifyEnableQueue.add(ack);
            if (rxFlow != null) notifyEnableQueue.add(rxFlow);
        }

        System.out.println("SHIMMER_REAL: Will enable notifications on " + notifyEnableQueue.size() + " characteristics");
        notifyEnableOrder = null;
        notifyEnableCursor = 0;
        if (!startEnableNotificationsQueueStep(gatt)) {
            System.out.println("SHIMMER_REAL: Failed to start notification enable queue");
        }
    }

    private void logCharProps(String name, BluetoothGattCharacteristic ch) {
        if (ch == null) {
            System.out.println("SHIMMER_REAL: char props: " + name + "=null");
            return;
        }
        int props = ch.getProperties();
        System.out.println(
                "SHIMMER_REAL: char props: " + name + " uuid=" + ch.getUuid()
                        + " props=0x" + Integer.toHexString(props)
                        + " (notify=" + ((props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                        + ", indicate=" + ((props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0)
                        + ", write=" + ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
                        + ", wnr=" + ((props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0)
                        + ")");
    }

    private boolean startEnableNotificationsQueueStep(BluetoothGatt gatt) {
        if (notifyEnableQueue.isEmpty()) return false;
        BluetoothGattCharacteristic ch = notifyEnableQueue.peekFirst();
        if (ch == null) {
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        }

        boolean notifSet = gatt.setCharacteristicNotification(ch, true);
        System.out.println("SHIMMER_REAL: setCharacteristicNotification(" + ch.getUuid() + ")=" + notifSet);

        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
        if (cccd == null) {
            System.out.println("SHIMMER_REAL: CCCD not found on characteristic: " + ch.getUuid() + " (skipping)");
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
            System.out.println("SHIMMER_REAL: writeDescriptor(CCCD) started=" + writeStarted + " (ch=" + ch.getUuid() + ")");
            return writeStarted;
        } catch (SecurityException ex) {
            System.out.println("SHIMMER_REAL: writeDescriptor failed - missing Bluetooth permission: " + ex.getMessage());
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        } catch (Exception ex) {
            System.out.println("SHIMMER_REAL: writeDescriptor failed: " + ex.getMessage());
            notifyEnableQueue.pollFirst();
            return startEnableNotificationsQueueStep(gatt);
        }
    }

    private boolean startEnableNotificationsStep(BluetoothGatt gatt) {
        if (notifyEnableOrder == null || notifyEnableOrder.length == 0) return false;
        if (notifyEnableCursor < 0 || notifyEnableCursor >= notifyEnableOrder.length) return false;

        BluetoothGattCharacteristic ch = notifyEnableOrder[notifyEnableCursor];
        if (ch == null) return false;

        boolean notifSet = gatt.setCharacteristicNotification(ch, true);
        System.out.println("SHIMMER_REAL: setCharacteristicNotification(" + ch.getUuid() + ")=" + notifSet);

        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
        if (cccd == null) {
            System.out.println("SHIMMER_REAL: CCCD not found on characteristic: " + ch.getUuid());
            return false;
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
            System.out.println("SHIMMER_REAL: writeDescriptor(CCCD) started=" + writeStarted + " (ch=" + ch.getUuid() + ")");
            return writeStarted;
        } catch (SecurityException ex) {
            System.out.println("SHIMMER_REAL: writeDescriptor failed - missing Bluetooth permission: " + ex.getMessage());
            return false;
        }
    }

    public long getPacketCounter() {
        return packetCounter;
    }

    public int getLastRawLen() {
        return lastPacketSize;
    }

    public String getLastRawBase64() {
        return lastNotificationPayloadBase64;
    }

    public String startRawCsvLogging(String sessionTag) {
        if (androidContext == null) return null;
        return RawCsvLogger.getInstance().start(androidContext, sessionTag);
    }

    public String stopRawCsvLogging() {
        return RawCsvLogger.getInstance().stop();
    }

    void onDescriptorWriteInternal(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        if (descriptor == null) return;
        if (!UUID_CCCD.equals(descriptor.getUuid())) return;

        if (status != BluetoothGatt.GATT_SUCCESS) {
            System.out.println("SHIMMER_REAL: CCCD write failed: status=" + status + " (continuing)");
            // If there is a notify queue, drop this failed item and continue with the next.
            try {
                if (!notifyEnableQueue.isEmpty()) {
                    notifyEnableQueue.pollFirst();
                    if (!notifyEnableQueue.isEmpty()) {
                        boolean started = startEnableNotificationsQueueStep(gatt);
                        if (started) return;
                    }
                }
            } catch (Exception ignored) {}

            // If queue is empty or next step didn't start, ensure we still attempt to start.
            startStreamingSequenceAfterNotifications(gatt, true);
            return;
        }

        // If we're using the queue-based enable logic, advance it until it completes.
        if (!notifyEnableQueue.isEmpty()) {
            // Drop the characteristic whose CCCD write just completed.
            notifyEnableQueue.pollFirst();
            if (!notifyEnableQueue.isEmpty()) {
                boolean started = startEnableNotificationsQueueStep(gatt);
                if (started) {
                    return;
                }
                System.out.println("SHIMMER_REAL: Next notify enable step failed; continuing to START_STREAMING");
                notifyEnableQueue.clear();
            }
        }

        // If we have another notification characteristic to enable, do that first.
        if (notifyEnableOrder != null && (notifyEnableCursor + 1) < notifyEnableOrder.length) {
            notifyEnableCursor++;
            boolean started = startEnableNotificationsStep(gatt);
            if (!started) {
                System.out.println("SHIMMER_REAL: Secondary notification enable failed; continuing to START_STREAMING");
            } else {
                return;
            }
        }

        // Start streaming after notifications are enabled (optionally with flow credits).
        startStreamingSequenceAfterNotifications(gatt, false);
    }

    private void startStreamingSequenceAfterNotifications(BluetoothGatt gatt, boolean hadCccdFailures) {
        if (gatt == null) return;

        // Many CYSPP/SPP-over-BLE firmwares require credits on RX_FLOW before any data will be emitted.
        if (flowCharacteristic != null && hasWriteProperty(flowCharacteristic)) {
            int credits = 50;
            System.out.println(
                    "SHIMMER_REAL: Notifications enabled" + (hadCccdFailures ? " (with CCCD failures)" : "")
                            + "; sending FLOW credits then START_STREAMING (credits=" + credits + ")");
            pendingStartStreamingAfterFlowCredits = true;
            if (!sendFlowCredits(gatt, credits)) {
                // If credit write couldn't start, fall back to sending the start command anyway.
                pendingStartStreamingAfterFlowCredits = false;
                System.out.println("SHIMMER_REAL: FLOW credit write did not start; sending START_STREAMING anyway");
                sendCommand(gatt, CMD_START_STREAMING);
            }
            return;
        }

        System.out.println(
                "SHIMMER_REAL: Notifications enabled" + (hadCccdFailures ? " (with CCCD failures)" : "")
                        + "; sending START_STREAMING (no flowCharacteristic)");
        sendCommand(gatt, CMD_START_STREAMING);
    }

    private static boolean hasWriteProperty(BluetoothGattCharacteristic ch) {
        if (ch == null) return false;
        int props = ch.getProperties();
        return (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                || (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
    }

    private boolean sendFlowCredits(BluetoothGatt gatt, int credits) {
        if (gatt == null || flowCharacteristic == null) {
            System.out.println("SHIMMER_REAL: sendFlowCredits skipped - flowCharacteristic not ready");
            return false;
        }

        try {
            int c = Math.max(1, Math.min(credits, 200));
            lastFlowCreditsSent = c;

            // Common pattern: 1-byte credit grant.
            byte[] payload = new byte[] { (byte) c };
            flowCharacteristic.setValue(payload);

            if ((flowCharacteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                flowCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            } else {
                flowCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }

            boolean started = gatt.writeCharacteristic(flowCharacteristic);
            System.out.println(
                    "SHIMMER_REAL: writeFlowCredits started=" + started
                            + " credits=" + c
                            + " (ch=" + flowCharacteristic.getUuid() + ")");
            return started;
        } catch (SecurityException ex) {
            System.out.println("SHIMMER_REAL: writeFlowCredits failed - missing Bluetooth permission: " + ex.getMessage());
            return false;
        } catch (Exception e) {
            System.out.println("SHIMMER_REAL: writeFlowCredits failed: " + e.getMessage());
            return false;
        }
    }

    void onCharacteristicChangedInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (characteristic == null) return;
        UUID uuid = characteristic.getUuid();
        // Log/record raw notifications for known CYSPP data characteristics.
        boolean isKnown = UUID_CYSPP_UNACK_DATA.equals(uuid) || UUID_CYSPP_ACK_DATA.equals(uuid) || UUID_CYSPP_RX_FLOW.equals(uuid);
        if (!isKnown) {
            // Keep diagnostic signal if firmware uses an unexpected notify UUID.
            byte[] v = characteristic.getValue();
            int len = (v == null) ? 0 : v.length;
            System.out.println("SHIMMER_REAL: notify rx (unknown uuid=" + uuid + ") len=" + len);
        }

        byte[] value = characteristic.getValue();
        lastPacketSize = (value == null) ? 0 : value.length;
        packetCounter++;
        lastUpdateTime = System.currentTimeMillis();

        // Pure/raw requirement: keep payload as-is; any decoded fields must come from the same payload.
        byte[] payloadCopy = storeRawPayloadAndReturnCopy(value);

        // If RX_FLOW is indicate-only (common), record its payload for diagnostics.
        if (UUID_CYSPP_RX_FLOW.equals(uuid)) {
            int credit = 0;
            if (value != null && value.length > 0) {
                credit = value[0] & 0xFF;
            }
            lastFlowCreditIndicated = credit;
            if (packetCounter == 1 || (packetCounter % 50) == 0) {
                System.out.println("SHIMMER_REAL: rxFlow indicate len=" + lastPacketSize + " head0=" + credit);
            }
        }

        // Lightweight diagnostics: log first packet and then every ~200 packets.
        if (packetCounter == 1 || (packetCounter % 200) == 0) {
            String head = (lastNotificationPayloadBase64 == null) ? "" : lastNotificationPayloadBase64;
            if (head.length() > 16) head = head.substring(0, 16);
            System.out.println(
            "SHIMMER_REAL: notify rx pc=" + packetCounter + " uuid=" + uuid + " len=" + lastPacketSize + " base64Head=" + head);
        }

        // IMPORTANT: Only treat UNACK (0x...a102) as the sensor data stream for framing/decoding.
        // ACK (0x...a101) can carry control/handshake traffic and must not be mixed into the frame reassembly.
        boolean isDataChar = UUID_CYSPP_UNACK_DATA.equals(uuid);
        DecodedFrame decoded = null;
        Integer frameLenCandidate = null;
        if (isDataChar && payloadCopy != null) {
            decoded = tryParseShimmerFrames(payloadCopy);
            frameLenCandidate = (decoded != null) ? decoded.frameLen : null;
            if (decoded != null) {
            haveDecodedFrame = true;
            lastDecodedAtMs = System.currentTimeMillis();
            lastDecodedCharUuid = uuid.toString();
                adc0 = decoded.w0;
                adc1 = decoded.w1;
                adc2 = decoded.w2;
                adc3 = decoded.w3;
                adc4 = decoded.w4;
                adc5 = decoded.w5;
                lastFrameLen = decoded.frameLen;
                lastFrameStatusByte = decoded.status;

                currentGsrRaw = decoded.w2;
                currentPpgRaw = decoded.w3;

                Double rs = computeGsrResistanceOhms(currentGsrRaw);
                Double gs = computeGsrConductanceMicroSiemens(rs);

                // Keep derived values honest: null means "not computable from this frame".
                currentGsrResistance = rs;
                currentGsrConductance = gs;
            }
        }

        RawCsvLogger logger = RawCsvLogger.getInstance();
        if (logger.isRunning()) {
            String addr = requestedDeviceAddress != null ? requestedDeviceAddress : TARGET_MAC;
            String serviceUuid = "";
            try {
                if (characteristic.getService() != null && characteristic.getService().getUuid() != null) {
                    serviceUuid = characteristic.getService().getUuid().toString();
                }
            } catch (Exception ignored) {
            }
            String charUuid = "";
            try {
                if (characteristic.getUuid() != null) {
                    charUuid = characteristic.getUuid().toString();
                }
            } catch (Exception ignored) {
            }
                Long shimmerFrameCounterToLog = (isDataChar && decoded != null) ? frameCounter : null;

                logger.logShimmer(
                    addr,
                    packetCounter,
                    lastPacketSize,
                    lastNotificationPayloadBase64,
                    decoded != null ? decoded.w2 : null,
                    decoded != null ? computeGsrResistanceOhms(decoded.w2) : null,
                    decoded != null ? computeGsrConductanceMicroSiemens(computeGsrResistanceOhms(decoded.w2)) : null,
                    decoded != null ? decoded.w3 : null,
                    // Mapping not confirmed yet.
                    null,
                    null,
                    decoded != null ? decoded.w0 : null,
                    decoded != null ? decoded.w1 : null,
                    decoded != null ? decoded.w2 : null,
                    decoded != null ? decoded.w3 : null,
                    decoded != null ? decoded.w4 : null,
                    decoded != null ? decoded.w5 : null,
                    frameLenCandidate,
                    decoded != null ? decoded.status : null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    shimmerFrameCounterToLog,
                    serviceUuid,
                    charUuid);
        }
    }

    private byte[] storeRawPayloadAndReturnCopy(byte[] value) {
        if (value == null) {
            lastNotificationPayload = null;
            lastNotificationPayloadBase64 = "";
            return null;
        }

        byte[] copy = new byte[value.length];
        System.arraycopy(value, 0, copy, 0, value.length);
        lastNotificationPayload = copy;
        lastNotificationPayloadBase64 = Base64.encodeToString(copy, Base64.NO_WRAP);

        // If we're receiving notifications, we have real hardware.
        hardwareDetected = true;

        return copy;
    }

    private static int readU16LE(byte[] b, int offset) {
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static int readS16LE(byte[] b, int offset) {
        int v = readU16LE(b, offset);
        return (v >= 0x8000) ? (v - 0x10000) : v;
    }

    private DecodedFrame tryParseShimmerFrames(byte[] chunk) {
        if (chunk == null || chunk.length == 0) return null;

        DecodedFrame lastDecoded = null;

        synchronized (shimmerParseLock) {
            try {
                shimmerRxBuffer.write(chunk);
            } catch (Exception e) {
                // If buffer write fails for any reason, drop state rather than producing wrong values.
                shimmerRxBuffer.reset();
                return null;
            }

            byte[] buf = shimmerRxBuffer.toByteArray();
            int start = 0;
            int consumedThrough = -1;

            for (int i = 0; i < buf.length; i++) {
                if ((buf[i] & 0xFF) != SHIMMER_FRAME_TERMINATOR) continue;

                int frameLen = i - start;
                if (frameLen > 0) {
                    // Count observed lengths between terminators.
                    try {
                        Long prev = frameLenHistogram.get(frameLen);
                        frameLenHistogram.put(frameLen, (prev == null ? 1L : (prev + 1L)));
                    } catch (Exception ignored) {
                    }

                    frameCounter++;
                    byte[] frame = Arrays.copyOfRange(buf, start, i);
                    DecodedFrame decoded = decodeCommonFrame(frame, frameLen);
                    if (decoded != null) {
                        lastDecoded = decoded;
                    }
                }
                consumedThrough = i;
                start = i + 1;
            }

            // Periodic framing diagnostics (logcat): helps validate whether "13 bytes" is actually dominant.
            if (frameCounter > 0 && (frameCounter % 200) == 0) {
                try {
                    String top = buildTopFrameLenSummaryLocked(5);
                    System.out.println("SHIMMER_REAL: frameLen histogram top=" + top);
                } catch (Exception ignored) {
                }
            }

            // Keep leftover bytes after the last terminator for the next notification.
            if (consumedThrough >= 0) {
                shimmerRxBuffer.reset();
                if (start < buf.length) {
                    try {
                        shimmerRxBuffer.write(buf, start, buf.length - start);
                    } catch (Exception ignored) {
                        shimmerRxBuffer.reset();
                    }
                }
            }
        }

        return lastDecoded;
    }

    private DecodedFrame decodeCommonFrame(byte[] frame, int frameLen) {
        if (frame == null) return null;
        if (frame.length != SHIMMER_COMMON_FRAME_LEN) {
            // Unknown/non-common frame. Keep raw logging only.
            return null;
        }
        try {
            // Observed common frame layout (13 bytes between 0xC3 terminators):
            // bytes[0..11] are 6 little-endian 16-bit words, byte[12] is a status/aux byte.
            int w0 = readU16LE(frame, 0);
            int w1 = readU16LE(frame, 2);
            int w2 = readU16LE(frame, 4);
            int w3 = readU16LE(frame, 6);
            int w4 = readU16LE(frame, 8);
            int w5 = readU16LE(frame, 10);
            int status = frame[12] & 0xFF;

            lastUpdateTime = System.currentTimeMillis();
            return new DecodedFrame(frameLen, status, w0, w1, w2, w3, w4, w5);
        } catch (Exception ignored) {
        }

        return null;
    }

    private static Double computeGsrResistanceOhms(int gsrRawU16) {
        int range = (gsrRawU16 >>> 14) & 0x03;
        int adc = gsrRawU16 & 0x0FFF;

        // Guard against obvious misalignment: valid packed range is 0..3 only.
        if (range < 0 || range > 3) return null;

        if (adc <= 0 || adc >= 4095) return null;

        double rf;
        switch (range) {
            case 0:
                rf = 40200.0;
                break;
            case 1:
                rf = 287000.0;
                break;
            case 2:
                rf = 1000000.0;
                break;
            case 3:
                rf = 3300000.0;
                break;
            default:
                return null;
        }

        double vref = 3.0;
        double vadc = adc * (vref / 4095.0);
        double denom = (vadc / 0.5) - 1.0;
        if (denom <= 0.0) return null;

        double rs = rf / denom;
        if (!Double.isFinite(rs) || rs <= 0.0) return null;
        return rs;
    }

    private static Double computeGsrConductanceMicroSiemens(Double resistanceOhms) {
        if (resistanceOhms == null) return null;
        if (!Double.isFinite(resistanceOhms) || resistanceOhms <= 0.0) return null;
        double uS = (1.0 / resistanceOhms) * 1_000_000.0;
        if (!Double.isFinite(uS) || uS <= 0.0) return null;
        return uS;
    }

    private String buildTopFrameLenSummaryLocked(int topK) {
        if (topK <= 0) topK = 5;
        int[] bestLens = new int[topK];
        long[] bestCounts = new long[topK];
        Arrays.fill(bestLens, Integer.MIN_VALUE);

        for (Map.Entry<Integer, Long> e : frameLenHistogram.entrySet()) {
            if (e == null) continue;
            Integer lenObj = e.getKey();
            Long cntObj = e.getValue();
            if (lenObj == null || cntObj == null) continue;
            int len = lenObj;
            long cnt = cntObj;

            // Insert into topK if bigger
            for (int i = 0; i < topK; i++) {
                if (cnt > bestCounts[i]) {
                    // shift down
                    for (int j = topK - 1; j > i; j--) {
                        bestCounts[j] = bestCounts[j - 1];
                        bestLens[j] = bestLens[j - 1];
                    }
                    bestCounts[i] = cnt;
                    bestLens[i] = len;
                    break;
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < topK; i++) {
            if (bestCounts[i] <= 0) continue;
            if (sb.length() > 0) sb.append(" ");
            sb.append(bestLens[i]).append(":").append(bestCounts[i]);
        }
        return sb.toString();
    }
    
    private boolean checkHardwareAvailable(String deviceAddress) {
        throw new UnsupportedOperationException("checkHardwareAvailable() was a simulation stub and must not be used");
    }

    private void startRealDataCollection() {
        if (sensorDataCollector == null || sensorDataCollector.isShutdown()) {
            sensorDataCollector = Executors.newSingleThreadScheduledExecutor();
        }
        
        isStreaming = true;
        System.out.println("[SHIMMER_DEBUG] ========== DATA COLLECTION START ===========");
        System.out.println("[SHIMMER_DEBUG] Starting real sensor data collection");
        System.out.println("[SHIMMER_DEBUG] Sampling rate: 50 Hz (20ms intervals)");
        System.out.println("[SHIMMER_DEBUG] Connection status: " + (isConnected ? "CONNECTED" : "DISCONNECTED"));
        System.out.println("[SHIMMER_DEBUG] Hardware detected: " + (hardwareDetected ? "YES" : "NO"));
        
        // Start collecting data from real hardware
        sensorDataCollector.scheduleAtFixedRate(() -> {
            collectRealHardwareData();
        }, 0, 20, TimeUnit.MILLISECONDS); // 50 Hz sampling rate
    }
    
    private void collectRealHardwareData() {
        // With a notify-driven GATT pipeline, values update in onCharacteristicChangedInternal.
        // Keep this collector lightweight to avoid spamming logs.
        if (!isConnected || !hardwareDetected) return;
    }
    
    private static class ShimmerData {
        int gsrRaw, ppgRaw, accelX, accelY, accelZ;
        double gsrResistance, gsrConductance;
    }
    
    private ShimmerData readShimmerDataFromBLE() {
        throw new UnsupportedOperationException("readShimmerDataFromBLE() was a stub and must not be used");
    }

    private void sendCommand(BluetoothGatt gatt, byte command) {
        if (gatt == null || writeCharacteristic == null) {
            System.out.println("SHIMMER_REAL: sendCommand skipped - writeCharacteristic not ready");
            return;
        }

        try {
            lastCommandSent = command;
            lastCommandSentAtMs = System.currentTimeMillis();
            writeCharacteristic.setValue(new byte[] { command });
            // Prefer no-response when supported.
            if ((writeCharacteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            } else {
                writeCharacteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }

            boolean started = gatt.writeCharacteristic(writeCharacteristic);
            System.out.println(
                    "SHIMMER_REAL: writeCommand 0x" + String.format("%02X", command)
                            + " started=" + started
                            + " (ch=" + writeCharacteristic.getUuid() + ")");
        } catch (SecurityException ex) {
            System.out.println("SHIMMER_REAL: writeCharacteristic failed - missing Bluetooth permission: " + ex.getMessage());
        } catch (Exception ex) {
            System.out.println("SHIMMER_REAL: writeCharacteristic failed: " + ex.getMessage());
        }
    }

    void onCharacteristicWriteInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        UUID uuid = (characteristic != null) ? characteristic.getUuid() : null;
        String uuidStr = (uuid != null) ? uuid.toString() : "null";
        System.out.println(
                "SHIMMER_REAL: onCharacteristicWrite uuid=" + uuidStr
                        + " status=" + status
                        + " (lastCmd=0x" + String.format("%02X", lastCommandSent)
                        + ", ageMs=" + (System.currentTimeMillis() - lastCommandSentAtMs) + ")");

        // If this was the flow-credit write, chain the START_STREAMING command next.
        try {
            if (pendingStartStreamingAfterFlowCredits
                    && flowCharacteristic != null
                    && characteristic != null
                    && flowCharacteristic.getUuid().equals(characteristic.getUuid())) {
                pendingStartStreamingAfterFlowCredits = false;
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    System.out.println("SHIMMER_REAL: FLOW credits accepted; sending START_STREAMING");
                } else {
                    System.out.println("SHIMMER_REAL: FLOW credits write failed (status=" + status + "); sending START_STREAMING anyway");
                }
                sendCommand(gatt, CMD_START_STREAMING);
                return;
            }
        } catch (Exception ignored) {
        }

        // Update streaming state only on successful command write.
        if (status == BluetoothGatt.GATT_SUCCESS) {
            if (lastCommandSent == CMD_START_STREAMING) {
                isStreaming = true;
            } else if (lastCommandSent == CMD_STOP_STREAMING) {
                isStreaming = false;
            }
        }
    }

    public Shimmer3Data getLatestData() {
        Shimmer3Data data = new Shimmer3Data();

        boolean decodedFresh = haveDecodedFrame && (System.currentTimeMillis() - lastDecodedAtMs) <= DECODE_FRESH_MS;

        // Return the latest decoded values if we have any payloads; do not gate on hardwareDetected.
        data.gsrRaw = currentGsrRaw;
        data.gsrRawAvailable = decodedFresh;
        data.gsrResistanceAvailable = decodedFresh && (currentGsrResistance != null);
        data.gsrConductanceAvailable = decodedFresh && (currentGsrConductance != null);
        data.gsrResistance = (currentGsrResistance != null) ? currentGsrResistance.doubleValue() : 0.0;
        data.gsrConductance = (currentGsrConductance != null) ? currentGsrConductance.doubleValue() : 0.0;
        data.ppgRaw = currentPpgRaw;
        data.ppgRawAvailable = decodedFresh;

        // IMPORTANT: intAdc/extAdc mapping is not confirmed; do not provide heuristic values.
        data.intAdc = 0;
        data.extAdc = 0;
        data.intAdcAvailable = false;
        data.extAdcAvailable = false;
        data.adc0 = adc0;
        data.adc1 = adc1;
        data.adc2 = adc2;
        data.adc3 = adc3;
        data.adc4 = adc4;
        data.adc5 = adc5;
        data.frameLen = lastFrameLen;
        data.frameStatus = lastFrameStatusByte;
        // accel/gyro are not decoded yet; keep placeholders but explicitly mark unavailable.
        data.accelX = currentAccelX;
        data.accelY = currentAccelY;
        data.accelZ = currentAccelZ;
        data.accelAvailable = false;
        data.gyroX = currentGyroX;
        data.gyroY = currentGyroY;
        data.gyroZ = currentGyroZ;
        data.gyroAvailable = false;
        
        data.isConnected = isConnected;
        data.timestamp = lastUpdateTime;
        
        return data;
    }
    
    public boolean isConnected() {
        // Report GATT connection state only. Presence of payload/stream is tracked separately.
        return isConnected;
    }

    public boolean hasPayload() {
        return packetCounter > 0 || lastPacketSize > 0;
    }
    
    public String getConnectionStatus() {
        if (isConnected && hardwareDetected && isStreaming) {
            return "Connected to REAL Shimmer3 hardware - streaming live data (packets=" + packetCounter + ", lastSize=" + lastPacketSize + ")";
        } else if (isConnected) {
            return "Connected (services pending)";
        } else {
            return "Disconnected - no Shimmer3 hardware found";
        }
    }
    
    public void forceConnect() {
        System.out.println("SHIMMER_REAL: Force connect requested - checking for real hardware...");
        
        // Prefer real GATT connection path.
        connect(TARGET_MAC);
    }

    public void stopStreaming() {
        if (gatt != null) {
            sendCommand(gatt, CMD_STOP_STREAMING);
        }
        if (sensorDataCollector != null && !sensorDataCollector.isShutdown()) {
            sensorDataCollector.shutdown();
            isStreaming = false;
            System.out.println("SHIMMER_REAL: Real data streaming stopped");
        }
    }

    public void disconnect() {
        disconnectInternal(true);
    }

    private void disconnectInternal(boolean isUserInitiated) {
        System.out.println("SHIMMER_REAL: Disconnecting from Shimmer3 hardware");
        if (isUserInitiated) {
            userRequestedDisconnect = true;
        }

        synchronized (gattLock) {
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

        stopStreaming();
        isConnected = false;
        isStreaming = false;
        hardwareDetected = false;
        notifyCharacteristic = null;
        writeCharacteristic = null;
        lastNotificationPayload = null;
        lastNotificationPayloadBase64 = "";

        BluetoothGatt localGatt;
        synchronized (gattLock) {
            localGatt = gatt;
            gatt = null;
        }
        closeGattQuietly(localGatt, isUserInitiated ? "user" : "reset");

        // Reset all sensor values
        currentGsrRaw = 0;
        currentGsrResistance = null;
        currentGsrConductance = null;
        currentPpgRaw = 0;
        currentAccelX = currentAccelY = currentAccelZ = 0;
        currentGyroX = currentGyroY = currentGyroZ = 0;

        System.out.println("SHIMMER_REAL: Shimmer3 disconnected");
    }

    public void cleanup() {
        System.out.println("SHIMMER_REAL: Cleaning up Shimmer3 bridge");
        disconnect();
        if (sensorDataCollector != null && !sensorDataCollector.isShutdown()) {
            sensorDataCollector.shutdownNow();
        }
    }
    
    // Unity에서 호출할 JSON 데이터 메서드 (추가됨)
    public String getLatestDataJson() {
        // NOTE:
        // Unity(C#) side parses this JSON via JsonUtility with fixed field names.
        // Therefore, the keys here MUST match the C# ShimmerJsonData fields
        // (gsrRaw, gsrResistance, gsrConductance, ppgRaw, accelX/Y/Z, ...).
        //
        // We still expose rawLen/rawBase64/packetCounter for lossless logging.

        Shimmer3Data data = getLatestData();
        long ts = data.timestamp;

        StringBuilder json = new StringBuilder();
        json.append("{");

        // --- core fields expected by Unity ---
        json.append("\"timestamp\":").append(ts).append(",");
        json.append("\"gsrRaw\":").append(data.gsrRaw).append(",");
        json.append("\"gsrRawAvailable\":").append(data.gsrRawAvailable).append(",");
        json.append("\"gsrResistance\":").append((float) data.gsrResistance).append(",");
        json.append("\"gsrConductance\":").append((float) data.gsrConductance).append(",");
        json.append("\"gsrResistanceAvailable\":").append(data.gsrResistanceAvailable).append(",");
        json.append("\"gsrConductanceAvailable\":").append(data.gsrConductanceAvailable).append(",");

        // Not implemented/decoded yet, keep placeholders but mark as unavailable.
        json.append("\"gsrBiasVoltage\":0,");
        json.append("\"gsrBiasVoltageAvailable\":false,");
        json.append("\"gsrBiasCurrent\":0,");
        json.append("\"gsrBiasCurrentAvailable\":false,");

        json.append("\"ppgRaw\":").append(data.ppgRaw).append(",");
        json.append("\"ppgRawAvailable\":").append(data.ppgRawAvailable).append(",");
        json.append("\"ppgAC\":0,");
        json.append("\"ppgACAvailable\":false,");

        json.append("\"pressure\":0,");
        json.append("\"pressureAvailable\":false,");
        json.append("\"temperature\":0,");
        json.append("\"temperatureAvailable\":false,");

        json.append("\"accelX\":").append(data.accelX).append(",");
        json.append("\"accelY\":").append(data.accelY).append(",");
        json.append("\"accelZ\":").append(data.accelZ).append(",");
        json.append("\"accelAvailable\":").append(data.accelAvailable).append(",");

        // Unconfirmed/undecoded fields: keep explicit availability so UI can't mistake zeros as real.
        json.append("\"intAdc\":").append(data.intAdc).append(",");
        json.append("\"intAdcAvailable\":").append(data.intAdcAvailable).append(",");
        json.append("\"extAdc\":").append(data.extAdc).append(",");
        json.append("\"extAdcAvailable\":").append(data.extAdcAvailable).append(",");
        json.append("\"gyroX\":").append(data.gyroX).append(",");
        json.append("\"gyroY\":").append(data.gyroY).append(",");
        json.append("\"gyroZ\":").append(data.gyroZ).append(",");
        json.append("\"gyroAvailable\":").append(data.gyroAvailable).append(",");
        json.append("\"frameLen\":").append(data.frameLen).append(",");
        json.append("\"frameStatus\":").append(data.frameStatus).append(",");
        json.append("\"lastDecodedCharUuid\":\"").append(lastDecodedCharUuid).append("\",");

        // --- diagnostics / lossless raw payload ---
        json.append("\"isConnected\":").append(isConnected).append(",");
        json.append("\"isStreaming\":").append(isStreaming).append(",");
        json.append("\"hasPayload\":").append(hasPayload()).append(",");
        json.append("\"flowCreditsLast\":").append(lastFlowCreditsSent).append(",");
        json.append("\"flowCreditIndicated\":").append(lastFlowCreditIndicated).append(",");
        json.append("\"packetCounter\":").append(packetCounter).append(",");
        json.append("\"rawLen\":").append(lastPacketSize).append(",");
        json.append("\"rawBase64\":\"").append(lastNotificationPayloadBase64).append("\"");

        json.append("}");
        return json.toString();
    }
    
    // 추가된 public 메서드들
    public void writeCharacteristic(String serviceUuid, String charUuid, byte[] data) {
        System.out.println("[SHIMMER_DEBUG] writeCharacteristic: " + serviceUuid + ", char: " + charUuid + ", data length: " + data.length);
        // BLE 특성 쓰기 구현
    }
    
    public void subscribeToNotification(String serviceUuid, String charUuid) {
        System.out.println("[SHIMMER_DEBUG] subscribeToNotification: " + serviceUuid + ", char: " + charUuid);
        // BLE 알림 구독 구현
    }
    
    public void shutdown() {
        System.out.println("[SHIMMER_DEBUG] Shutting down Shimmer3Bridge");
        cleanup();
    }
}