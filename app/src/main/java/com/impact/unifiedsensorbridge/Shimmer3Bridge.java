package com.impact.unifiedsensorbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.util.Base64;

import java.util.Arrays;
import java.util.UUID;

/**
 * Shimmer3Bridge (raw-only)
 *
 * Captures exact BLE notification payloads at the BluetoothGattCallback level.
 * - callback 1x = CSV 1 row
 * - payload bytes are copied verbatim and Base64-encoded
 * - no framing/reassembly/parsing
 *
 * Uses native BluetoothGatt only (no external Shimmer SDK dependency).
 */
public class Shimmer3Bridge {
    private static final String TAG = "Shimmer3Bridge";

    // Shimmer3R CYSPP UUIDs
    private static final UUID UUID_SHIMMER_SERVICE = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA100");
    // ACK/control (write)
    private static final UUID UUID_SHIMMER_ACK = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA101");
    // UNACK/data (notify)
    private static final UUID UUID_SHIMMER_UNACK = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA102");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Best-effort Shimmer protocol command bytes. Raw-only pipeline does not decode responses.
    private static final byte CMD_START_STREAMING = 0x07;
    private static final byte CMD_STOP_STREAMING = 0x20;

    private final Object gattLock = new Object();
    private final Object dataLock = new Object();

    private Context androidContext;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;

    private String requestedDeviceAddress;
    private volatile boolean userRequestedDisconnect;
    private volatile boolean isConnected;

    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic[] notifyEnableQueue = new BluetoothGattCharacteristic[0];
    private int notifyEnableIndex;
    private BluetoothGattCharacteristic writeCharacteristic;
    private volatile boolean pendingStartAfterNotifyEnable;

    private volatile long packetCounter;
    private volatile int lastRawLen;
    private volatile String lastRawBase64 = "";

    private final Shimmer3Data latestData = new Shimmer3Data();

    // Avoid anonymous inner-class patterns.
    private final ShimmerGattCallback gattCallback = new ShimmerGattCallback(this);

    public static class Shimmer3Data {
        public int gsrRaw = 0;
        public double gsrResistance = 0.0;
        public double gsrConductance = 0.0;
        public boolean gsrRawAvailable = false;
        public boolean gsrResistanceAvailable = false;
        public boolean gsrConductanceAvailable = false;
        public int ppgRaw = 0;
        public boolean ppgRawAvailable = false;
        public int intAdc = 0;
        public int extAdc = 0;
        public int intAdcChannelId = 0;
        public int extAdcChannelId = 0;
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

    public Shimmer3Bridge() {
        System.out.println("[SHIMMER_DEBUG] Shimmer3Bridge() ctor");
    }

    public void initialize(Object context) {
        if (context instanceof Context) {
            androidContext = (Context) context;
        } else {
            androidContext = null;
        }

        BluetoothManager bluetoothManager = null;
        try {
            if (androidContext != null) {
                bluetoothManager = (BluetoothManager) androidContext.getSystemService(Context.BLUETOOTH_SERVICE);
            }
        } catch (Throwable ignored) {
        }
        adapter = (bluetoothManager != null) ? bluetoothManager.getAdapter() : BluetoothAdapter.getDefaultAdapter();

        packetCounter = 0;
        lastRawLen = 0;
        lastRawBase64 = "";
        userRequestedDisconnect = false;
        isConnected = false;
        notifyCharacteristic = null;
        writeCharacteristic = null;
        pendingStartAfterNotifyEnable = false;

        synchronized (dataLock) {
            latestData.isConnected = false;
            latestData.timestamp = System.currentTimeMillis();
        }
    }

    public boolean connect(String bluetoothAddress) {
        requestedDeviceAddress = bluetoothAddress;
        userRequestedDisconnect = false;

        if (androidContext == null) {
            System.out.println(TAG + ": connect() failed - context is null (call initialize(activity) first)");
            return false;
        }
        if (adapter == null) {
            System.out.println(TAG + ": connect() failed - BluetoothAdapter is null");
            return false;
        }
        if (bluetoothAddress == null || bluetoothAddress.trim().isEmpty()) {
            System.out.println(TAG + ": connect() failed - address is empty");
            return false;
        }

        final BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(bluetoothAddress);
        } catch (IllegalArgumentException ex) {
            System.out.println(TAG + ": connect() failed - invalid device address: " + bluetoothAddress);
            return false;
        }

        closeGatt("reconnect");
        pendingStartAfterNotifyEnable = false;
        isConnected = false;
        notifyCharacteristic = null;
        writeCharacteristic = null;

        synchronized (dataLock) {
            latestData.isConnected = false;
            latestData.timestamp = System.currentTimeMillis();
        }

        try {
            BluetoothGatt newGatt;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                newGatt = device.connectGatt(androidContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                newGatt = device.connectGatt(androidContext, false, gattCallback);
            }
            synchronized (gattLock) {
                gatt = newGatt;
            }
            return true;
        } catch (SecurityException ex) {
            System.out.println(TAG + ": connectGatt failed - missing Bluetooth permission: " + ex.getMessage());
            return false;
        } catch (Exception ex) {
            System.out.println(TAG + ": connectGatt failed: " + ex.getMessage());
            return false;
        }
    }

    public void forceConnect() {
        if (requestedDeviceAddress != null) {
            disconnect();
            connect(requestedDeviceAddress);
        }
    }

    public boolean isConnected() {
        return isConnected;
    }

    public String getConnectionStatus() {
        return "connected=" + isConnected + (requestedDeviceAddress != null ? (" MAC=" + requestedDeviceAddress) : "");
    }

    public long getPacketCounter() {
        return packetCounter;
    }

    public int getLastRawLen() {
        return lastRawLen;
    }

    public String getLastRawBase64() {
        return lastRawBase64;
    }

    public Shimmer3Data getLatestData() {
        synchronized (dataLock) {
            Shimmer3Data copy = new Shimmer3Data();
            copy.gsrRaw = latestData.gsrRaw;
            copy.gsrResistance = latestData.gsrResistance;
            copy.gsrConductance = latestData.gsrConductance;
            copy.gsrRawAvailable = latestData.gsrRawAvailable;
            copy.gsrResistanceAvailable = latestData.gsrResistanceAvailable;
            copy.gsrConductanceAvailable = latestData.gsrConductanceAvailable;
            copy.ppgRaw = latestData.ppgRaw;
            copy.ppgRawAvailable = latestData.ppgRawAvailable;
            copy.intAdc = latestData.intAdc;
            copy.extAdc = latestData.extAdc;
            copy.intAdcChannelId = latestData.intAdcChannelId;
            copy.extAdcChannelId = latestData.extAdcChannelId;
            copy.intAdcAvailable = latestData.intAdcAvailable;
            copy.extAdcAvailable = latestData.extAdcAvailable;
            copy.adc0 = latestData.adc0;
            copy.adc1 = latestData.adc1;
            copy.adc2 = latestData.adc2;
            copy.adc3 = latestData.adc3;
            copy.adc4 = latestData.adc4;
            copy.adc5 = latestData.adc5;
            copy.frameLen = latestData.frameLen;
            copy.frameStatus = latestData.frameStatus;
            copy.accelX = latestData.accelX;
            copy.accelY = latestData.accelY;
            copy.accelZ = latestData.accelZ;
            copy.gyroX = latestData.gyroX;
            copy.gyroY = latestData.gyroY;
            copy.gyroZ = latestData.gyroZ;
            copy.accelAvailable = latestData.accelAvailable;
            copy.gyroAvailable = latestData.gyroAvailable;
            copy.isConnected = latestData.isConnected;
            copy.timestamp = latestData.timestamp;
            return copy;
        }
    }

    public void stopStreaming() {
        BluetoothGatt current;
        synchronized (gattLock) {
            current = gatt;
        }
        if (current == null) return;
        sendCommand(current, CMD_STOP_STREAMING);
    }

    public void disconnect() {
        userRequestedDisconnect = true;
        BluetoothGatt current;
        synchronized (gattLock) {
            current = gatt;
        }
        if (current != null) {
            try {
                current.disconnect();
            } catch (Exception ignored) {
            }
        }
        closeGatt("disconnect");
    }

    public void shutdown() {
        stopStreaming();
        disconnect();
    }

    // Called by ShimmerGattCallback
    void onConnectionStateChangeInternal(BluetoothGatt gatt, int status, int newState) {
        System.out.println(TAG + ": onConnectionStateChange status=" + status + " newState=" + newState);

        if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
            isConnected = true;
            synchronized (dataLock) {
                latestData.isConnected = true;
                latestData.timestamp = System.currentTimeMillis();
            }

            try {
                gatt.discoverServices();
            } catch (SecurityException ex) {
                System.out.println(TAG + ": discoverServices failed - missing Bluetooth permission: " + ex.getMessage());
            } catch (Exception ex) {
                System.out.println(TAG + ": discoverServices failed: " + ex.getMessage());
            }
            return;
        }

        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            isConnected = false;
            pendingStartAfterNotifyEnable = false;
            notifyCharacteristic = null;
            writeCharacteristic = null;
            synchronized (dataLock) {
                latestData.isConnected = false;
                latestData.timestamp = System.currentTimeMillis();
            }
            closeGattQuietly(gatt, "disconnected");
        }
    }

    // Called by ShimmerGattCallback
    void onServicesDiscoveredInternal(BluetoothGatt gatt, int status) {
        System.out.println(TAG + ": onServicesDiscovered status=" + status);
        if (status != BluetoothGatt.GATT_SUCCESS) {
            System.out.println(TAG + ": services discovery failed: status=" + status);
            return;
        }

        BluetoothGattService service = null;
        try {
            service = gatt.getService(UUID_SHIMMER_SERVICE);
        } catch (Exception ignored) {
        }

        if (service == null) {
            System.out.println(TAG + ": Shimmer service not found: " + UUID_SHIMMER_SERVICE);
            return;
        }

        BluetoothGattCharacteristic unack = service.getCharacteristic(UUID_SHIMMER_UNACK);
        BluetoothGattCharacteristic ack = service.getCharacteristic(UUID_SHIMMER_ACK);

        // Some firmwares deliver streaming data on 0CA101 (ACK) despite naming; subscribe to both when possible.
        BluetoothGattCharacteristic[] q = new BluetoothGattCharacteristic[2];
        int n = 0;
        if (supportsNotifyOrIndicate(unack)) {
            q[n++] = unack;
        }
        if (supportsNotifyOrIndicate(ack)) {
            // Avoid duplicates if both UUIDs resolved to the same object.
            if (n == 0 || q[0] != ack) {
                q[n++] = ack;
            }
        }
        notifyEnableQueue = Arrays.copyOf(q, n);
        notifyEnableIndex = 0;

        notifyCharacteristic = (notifyEnableQueue.length > 0) ? notifyEnableQueue[0] : null;

        // Prefer a writable characteristic for commands.
        writeCharacteristic = supportsWrite(ack) ? ack : (supportsWrite(unack) ? unack : ack);
        if (writeCharacteristic == null) {
            System.out.println(TAG + ": No write-capable characteristic found (expected " + UUID_SHIMMER_ACK + ")");
        }

        if (notifyEnableQueue.length == 0) {
            System.out.println(TAG + ": No notify/indicate characteristic found on Shimmer service (expected 0CA102 and/or 0CA101)");
            return;
        }

        pendingStartAfterNotifyEnable = true;
        enableNextNotificationLocked(gatt);
    }

    // Called by ShimmerGattCallback
    void onDescriptorWriteInternal(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        UUID du = descriptor != null ? descriptor.getUuid() : null;
        System.out.println(TAG + ": onDescriptorWrite uuid=" + du + " status=" + status);

        if (descriptor == null || !UUID_CCCD.equals(descriptor.getUuid())) {
            return;
        }

        if (!pendingStartAfterNotifyEnable) {
            return;
        }

        // Continue enabling CCCDs; once finished we'll send START_STREAMING.
        enableNextNotificationLocked(gatt);
    }

    private static boolean supportsNotifyOrIndicate(BluetoothGattCharacteristic ch) {
        if (ch == null) return false;
        int p;
        try {
            p = ch.getProperties();
        } catch (Exception ex) {
            return false;
        }
        return (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
    }

    private static boolean supportsWrite(BluetoothGattCharacteristic ch) {
        if (ch == null) return false;
        int p;
        try {
            p = ch.getProperties();
        } catch (Exception ex) {
            return false;
        }
        return (p & (BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
    }

    private void enableNextNotificationLocked(BluetoothGatt gatt) {
        while (notifyEnableIndex < notifyEnableQueue.length) {
            BluetoothGattCharacteristic ch = notifyEnableQueue[notifyEnableIndex++];
            if (ch == null) {
                continue;
            }

            boolean notifSet = false;
            try {
                notifSet = gatt.setCharacteristicNotification(ch, true);
            } catch (SecurityException ex) {
                System.out.println(TAG + ": setCharacteristicNotification failed - missing Bluetooth permission: " + ex.getMessage());
            } catch (Exception ex) {
                System.out.println(TAG + ": setCharacteristicNotification failed: " + ex.getMessage());
            }
            System.out.println(TAG + ": setCharacteristicNotification(" + ch.getUuid() + ")=" + notifSet);

            BluetoothGattDescriptor cccd = null;
            try {
                cccd = ch.getDescriptor(UUID_CCCD);
            } catch (Exception ignored) {
            }
            if (cccd == null) {
                System.out.println(TAG + ": CCCD not found on characteristic " + ch.getUuid() + " (skipping)");
                continue;
            }

            try {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean started = gatt.writeDescriptor(cccd);
                System.out.println(TAG + ": writeDescriptor(CCCD) started=" + started + " (ch=" + ch.getUuid() + ")");
                if (started) {
                    return; // wait for onDescriptorWriteInternal
                }
            } catch (SecurityException ex) {
                System.out.println(TAG + ": writeDescriptor failed - missing Bluetooth permission: " + ex.getMessage());
            } catch (Exception ex) {
                System.out.println(TAG + ": writeDescriptor failed: " + ex.getMessage());
            }
        }

        // Done enabling notifications.
        pendingStartAfterNotifyEnable = false;
        sendCommand(gatt, CMD_START_STREAMING);
    }

    // Called by ShimmerGattCallback
    void onCharacteristicChangedInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (characteristic == null) return;
        byte[] value;
        try {
            value = characteristic.getValue();
        } catch (Exception ex) {
            value = null;
        }
        if (value == null) value = new byte[0];

        byte[] copy = Arrays.copyOf(value, value.length);
        int rawLen = copy.length;
        String rawBase64 = Base64.encodeToString(copy, Base64.NO_WRAP);

        long counter = packetCounter + 1;
        packetCounter = counter;
        lastRawLen = rawLen;
        lastRawBase64 = rawBase64;

        String deviceAddress = (requestedDeviceAddress != null) ? requestedDeviceAddress : "";
        String serviceUuid = "";
        try {
            BluetoothGattService s = characteristic.getService();
            if (s != null && s.getUuid() != null) {
                serviceUuid = s.getUuid().toString();
            }
        } catch (Exception ignored) {
        }
        String charUuid = characteristic.getUuid() != null ? characteristic.getUuid().toString() : "";

        RawCsvLogger logger = RawCsvLogger.getInstance();
        logger.logShimmer(deviceAddress, counter, rawLen, rawBase64, serviceUuid, charUuid);

        synchronized (dataLock) {
            latestData.isConnected = isConnected;
            latestData.timestamp = System.currentTimeMillis();
        }
    }

    // Called by ShimmerGattCallback
    void onCharacteristicWriteInternal(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        UUID cu = characteristic != null ? characteristic.getUuid() : null;
        System.out.println(TAG + ": onCharacteristicWrite uuid=" + cu + " status=" + status);
    }

    private void sendCommand(BluetoothGatt gatt, byte commandByte) {
        BluetoothGattCharacteristic ch = writeCharacteristic;
        if (ch == null) {
            try {
                BluetoothGattService s = gatt.getService(UUID_SHIMMER_SERVICE);
                if (s != null) {
                    ch = s.getCharacteristic(UUID_SHIMMER_ACK);
                }
            } catch (Exception ignored) {
            }
        }
        if (ch == null) {
            System.out.println(TAG + ": sendCommand skipped - write characteristic not ready");
            return;
        }

        byte[] payload = new byte[]{commandByte};
        try {
            ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        } catch (Exception ignored) {
        }
        try {
            ch.setValue(payload);
            boolean started = gatt.writeCharacteristic(ch);
            System.out.println(TAG + ": writeCharacteristic(cmd=0x" + Integer.toHexString(commandByte & 0xFF) + ") started=" + started);
        } catch (SecurityException ex) {
            System.out.println(TAG + ": writeCharacteristic failed - missing Bluetooth permission: " + ex.getMessage());
        } catch (Exception ex) {
            System.out.println(TAG + ": writeCharacteristic failed: " + ex.getMessage());
        }
    }

    private void closeGatt(String reason) {
        BluetoothGatt old;
        synchronized (gattLock) {
            old = gatt;
            gatt = null;
        }
        closeGattQuietly(old, reason);
    }

    private void closeGattQuietly(BluetoothGatt gatt, String reason) {
        if (gatt == null) return;
        try {
            gatt.close();
        } catch (Exception ignored) {
        }
        System.out.println(TAG + ": gatt closed (reason=" + reason + ")");
    }
}
/* Disabled legacy duplicate content (kept only to avoid losing work during refactors)
package com.impact.unifiedsensorbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.util.Base64;

import java.util.Arrays;
import java.util.UUID;

/**
 * Shimmer3Bridge (raw-only)
 *
 * Captures exact BLE notification payloads at the BluetoothGattCallback level.
 * - callback 1x = CSV 1 row
 * - payload bytes are copied verbatim and Base64-encoded
 * - no framing/reassembly/parsing
 *
 * This implementation intentionally avoids the official Shimmer SDK so builds
 * are not blocked on external Maven artifacts.
 * /
public class Shimmer3Bridge {
    private static final String TAG = "Shimmer3Bridge";

    // Shimmer3R CYSPP UUIDs (from ShimmerAndroidInstrumentDriver sources)
    private static final UUID UUID_SHIMMER_SERVICE = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA100");
    // ACK/control (write)
    private static final UUID UUID_SHIMMER_ACK = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA101");
    // UNACK/data (notify)
    private static final UUID UUID_SHIMMER_UNACK = UUID.fromString("65333333-A115-11E2-9E9A-0800200CA102");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    // Shimmer protocol command bytes (best-effort; raw-only pipeline does not decode responses).
    private static final byte CMD_START_STREAMING = 0x07;
    private static final byte CMD_STOP_STREAMING = 0x20;

    private final Object gattLock = new Object();
    private final Object dataLock = new Object();

    private Context androidContext;
    private BluetoothAdapter adapter;
    private BluetoothGatt gatt;

    private String requestedDeviceAddress;
    private volatile boolean userRequestedDisconnect;
    private volatile boolean isConnected;

    private BluetoothGattCharacteristic notifyCharacteristic;
    private BluetoothGattCharacteristic writeCharacteristic;
    private volatile boolean pendingStartAfterNotifyEnable;

    private volatile long packetCounter;
    private volatile int lastRawLen;
    private volatile String lastRawBase64 = "";

    private final Shimmer3Data latestData = new Shimmer3Data();

    public static class Shimmer3Data {
        public int gsrRaw = 0;
        public double gsrResistance = 0.0;
        public double gsrConductance = 0.0;
        public boolean gsrRawAvailable = false;
        public boolean gsrResistanceAvailable = false;
        public boolean gsrConductanceAvailable = false;
        public int ppgRaw = 0;
        public boolean ppgRawAvailable = false;
        public int intAdc = 0;
        public int extAdc = 0;
        public int intAdcChannelId = 0;
        public int extAdcChannelId = 0;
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

    public Shimmer3Bridge() {
        System.out.println("[SHIMMER_DEBUG] Shimmer3Bridge() ctor");
    }

    public void initialize(Object context) {
        if (context instanceof Context) {
            androidContext = (Context) context;
        } else {
            androidContext = null;
        }

        BluetoothManager bluetoothManager = null;
        try {
            if (androidContext != null) {
                bluetoothManager = (BluetoothManager) androidContext.getSystemService(Context.BLUETOOTH_SERVICE);
            }
        } catch (Throwable ignored) {
        }
        adapter = (bluetoothManager != null) ? bluetoothManager.getAdapter() : BluetoothAdapter.getDefaultAdapter();

        packetCounter = 0;
        lastRawLen = 0;
        lastRawBase64 = "";
        userRequestedDisconnect = false;
        isConnected = false;
        notifyCharacteristic = null;
        writeCharacteristic = null;
        pendingStartAfterNotifyEnable = false;

        synchronized (dataLock) {
            latestData.isConnected = false;
            latestData.timestamp = System.currentTimeMillis();
        }
    }

    public boolean connect(String bluetoothAddress) {
        requestedDeviceAddress = bluetoothAddress;
        userRequestedDisconnect = false;

        if (androidContext == null) {
            System.out.println(TAG + ": connect() failed - context is null (call initialize(activity) first)");
            return false;
        }
        if (adapter == null) {
            System.out.println(TAG + ": connect() failed - BluetoothAdapter is null");
            return false;
        }
        if (bluetoothAddress == null || bluetoothAddress.trim().isEmpty()) {
            System.out.println(TAG + ": connect() failed - address is empty");
            return false;
        }

        final BluetoothDevice device;
        try {
            device = adapter.getRemoteDevice(bluetoothAddress);
        } catch (IllegalArgumentException ex) {
            System.out.println(TAG + ": connect() failed - invalid device address: " + bluetoothAddress);
            return false;
        }

        closeGatt("reconnect");
        pendingStartAfterNotifyEnable = false;
        isConnected = false;
        synchronized (dataLock) {
            latestData.isConnected = false;
            latestData.timestamp = System.currentTimeMillis();
        }

        try {
            BluetoothGatt newGatt;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                newGatt = device.connectGatt(androidContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            } else {
                newGatt = device.connectGatt(androidContext, false, gattCallback);
            }
            synchronized (gattLock) {
                gatt = newGatt;
            }
            return true;
        } catch (SecurityException ex) {
            System.out.println(TAG + ": connectGatt failed - missing Bluetooth permission: " + ex.getMessage());
            return false;
        } catch (Exception ex) {
            System.out.println(TAG + ": connectGatt failed: " + ex.getMessage());
            return false;
        }
    }

    public void forceConnect() {
        if (requestedDeviceAddress != null) {
            disconnect();
            connect(requestedDeviceAddress);
        }
    }

    public boolean isConnected() {
        return isConnected;
    }

    public String getConnectionStatus() {
        return "connected=" + isConnected + (requestedDeviceAddress != null ? (" MAC=" + requestedDeviceAddress) : "");
    }

    public Shimmer3Data getLatestData() {
        synchronized (dataLock) {
            Shimmer3Data copy = new Shimmer3Data();
            copy.gsrRaw = latestData.gsrRaw;
            copy.gsrResistance = latestData.gsrResistance;
            copy.gsrConductance = latestData.gsrConductance;
            copy.gsrRawAvailable = latestData.gsrRawAvailable;
            copy.gsrResistanceAvailable = latestData.gsrResistanceAvailable;
            copy.gsrConductanceAvailable = latestData.gsrConductanceAvailable;
            copy.ppgRaw = latestData.ppgRaw;
            copy.ppgRawAvailable = latestData.ppgRawAvailable;
            copy.intAdc = latestData.intAdc;
            copy.extAdc = latestData.extAdc;
            copy.intAdcChannelId = latestData.intAdcChannelId;
            copy.extAdcChannelId = latestData.extAdcChannelId;
            copy.intAdcAvailable = latestData.intAdcAvailable;
            copy.extAdcAvailable = latestData.extAdcAvailable;
            copy.adc0 = latestData.adc0;
            copy.adc1 = latestData.adc1;
            copy.adc2 = latestData.adc2;
            copy.adc3 = latestData.adc3;
            copy.adc4 = latestData.adc4;
            copy.adc5 = latestData.adc5;
            copy.frameLen = latestData.frameLen;
            copy.frameStatus = latestData.frameStatus;
            copy.accelX = latestData.accelX;
            copy.accelY = latestData.accelY;
            copy.accelZ = latestData.accelZ;
            copy.gyroX = latestData.gyroX;
            copy.gyroY = latestData.gyroY;
            copy.gyroZ = latestData.gyroZ;
            copy.accelAvailable = latestData.accelAvailable;
            copy.gyroAvailable = latestData.gyroAvailable;
            copy.isConnected = latestData.isConnected;
            copy.timestamp = latestData.timestamp;
            return copy;
        }
    }

    public void stopStreaming() {
        BluetoothGatt current;
        synchronized (gattLock) {
            current = gatt;
        }
        if (current == null) return;
        sendCommand(current, CMD_STOP_STREAMING);
    }

    public void disconnect() {
        userRequestedDisconnect = true;
        BluetoothGatt current;
        synchronized (gattLock) {
            current = gatt;
        }
        if (current != null) {
            try {
                current.disconnect();
            } catch (Exception ignored) {
            }
        }
        closeGatt("disconnect");
    }

    public void shutdown() {
        stopStreaming();
        disconnect();
        androidContext = null;
        adapter = null;
    }

    public long getPacketCounter() {
        return packetCounter;
    }

    public int getLastRawLen() {
        return lastRawLen;
    }

    public String getLastRawBase64() {
        return lastRawBase64;
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                System.out.println(TAG + ": GATT failure status=" + status + " newState=" + newState);
                closeGatt("connStatus=" + status);
                setConnected(false);
                return;
            }

            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setConnected(true);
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
                    System.out.println(TAG + ": discoverServices failed - missing Bluetooth permission: " + ex.getMessage());
                } catch (Exception ex) {
                    System.out.println(TAG + ": discoverServices failed: " + ex.getMessage());
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                setConnected(false);
                closeGatt("disconnected");
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                System.out.println(TAG + ": onServicesDiscovered failed: status=" + status);
                return;
            }

            BluetoothGattService s = gatt.getService(UUID_SHIMMER_SERVICE);
            if (s == null) {
                System.out.println(TAG + ": Shimmer service not found: " + UUID_SHIMMER_SERVICE);
                return;
            }

            BluetoothGattCharacteristic unack = s.getCharacteristic(UUID_SHIMMER_UNACK);
            BluetoothGattCharacteristic ack = s.getCharacteristic(UUID_SHIMMER_ACK);

            notifyCharacteristic = unack;
            writeCharacteristic = ack;

            if (notifyCharacteristic == null) {
                System.out.println(TAG + ": UNACK notify characteristic not found: " + UUID_SHIMMER_UNACK);
                return;
            }

            enableNotify(gatt, notifyCharacteristic);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            if (descriptor == null || descriptor.getUuid() == null) return;
            if (!UUID_CCCD.equals(descriptor.getUuid())) return;

            if (pendingStartAfterNotifyEnable) {
                pendingStartAfterNotifyEnable = false;
                sendCommand(gatt, CMD_START_STREAMING);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            if (characteristic == null) return;

            byte[] v = characteristic.getValue();
            byte[] copy = (v == null) ? new byte[0] : Arrays.copyOf(v, v.length);

            int rawLen = copy.length;
            String rawBase64 = (rawLen == 0) ? "" : Base64.encodeToString(copy, Base64.NO_WRAP);

            long counter = ++packetCounter;
            lastRawLen = rawLen;
            lastRawBase64 = rawBase64;

            String deviceAddress = requestedDeviceAddress;
            String serviceUuid = "";
            String charUuid = "";
            try {
                if (characteristic.getService() != null && characteristic.getService().getUuid() != null) {
                    serviceUuid = characteristic.getService().getUuid().toString();
                }
            } catch (Exception ignored) {
            }
            try {
                if (characteristic.getUuid() != null) {
                    charUuid = characteristic.getUuid().toString();
                }
            } catch (Exception ignored) {
            }

            RawCsvLogger logger = RawCsvLogger.getInstance();
            if (logger.isRunning()) {
                logger.logShimmer(deviceAddress, counter, rawLen, rawBase64, serviceUuid, charUuid);
            }
        }
    };

    private void setConnected(boolean connected) {
        isConnected = connected;
        synchronized (dataLock) {
            latestData.isConnected = connected;
            latestData.timestamp = System.currentTimeMillis();
        }
    }

    private void enableNotify(BluetoothGatt gatt, BluetoothGattCharacteristic ch) {
        try {
            boolean ok = gatt.setCharacteristicNotification(ch, true);
            System.out.println(TAG + ": setCharacteristicNotification(" + ch.getUuid() + ")=" + ok);
        } catch (SecurityException ex) {
            System.out.println(TAG + ": setCharacteristicNotification failed - missing Bluetooth permission: " + ex.getMessage());
            return;
        } catch (Exception ex) {
            System.out.println(TAG + ": setCharacteristicNotification failed: " + ex.getMessage());
            return;
        }

        BluetoothGattDescriptor cccd = ch.getDescriptor(UUID_CCCD);
        if (cccd == null) {
            System.out.println(TAG + ": CCCD not found on notify characteristic; sending START_STREAMING anyway");
            sendCommand(gatt, CMD_START_STREAMING);
            return;
        }

        try {
            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            pendingStartAfterNotifyEnable = true;
            boolean started = gatt.writeDescriptor(cccd);
            System.out.println(TAG + ": writeDescriptor(CCCD) started=" + started);
            if (!started) {
                pendingStartAfterNotifyEnable = false;
                sendCommand(gatt, CMD_START_STREAMING);
            }
        } catch (SecurityException ex) {
            pendingStartAfterNotifyEnable = false;
            System.out.println(TAG + ": writeDescriptor failed - missing Bluetooth permission: " + ex.getMessage());
        } catch (Exception ex) {
            pendingStartAfterNotifyEnable = false;
            System.out.println(TAG + ": writeDescriptor failed: " + ex.getMessage());
        }
    }

    private void sendCommand(BluetoothGatt gatt, byte cmd) {
        if (gatt == null) return;

        BluetoothGattCharacteristic ch = writeCharacteristic;
        if (ch == null) {
            BluetoothGattService s = gatt.getService(UUID_SHIMMER_SERVICE);
            if (s != null) {
                ch = s.getCharacteristic(UUID_SHIMMER_ACK);
                writeCharacteristic = ch;
            }
        }
        if (ch == null) {
            System.out.println(TAG + ": sendCommand skipped - write characteristic not ready");
            return;
        }

        try {
            ch.setValue(new byte[] { cmd });
            if ((ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
                ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            } else {
                ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            }
            boolean started = gatt.writeCharacteristic(ch);
            System.out.println(TAG + ": writeCharacteristic(started=" + started + ", cmd=0x" + Integer.toHexString(cmd & 0xFF) + ")");
        } catch (SecurityException ex) {
            System.out.println(TAG + ": writeCharacteristic failed - missing Bluetooth permission: " + ex.getMessage());
        } catch (Exception ex) {
            System.out.println(TAG + ": writeCharacteristic failed: " + ex.getMessage());
        }
    }

    private void closeGatt(String reason) {
        BluetoothGatt toClose;
        synchronized (gattLock) {
            toClose = gatt;
            gatt = null;
        }
        if (toClose == null) return;

        try {
            toClose.disconnect();
        } catch (Exception ignored) {
        }
        try {
            toClose.close();
        } catch (Exception ignored) {
        }

        notifyCharacteristic = null;
        writeCharacteristic = null;
        pendingStartAfterNotifyEnable = false;

        if (!userRequestedDisconnect) {
            System.out.println(TAG + ": gatt closed (reason=" + reason + ")");
        }
    }
}
/*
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

                // 기본 생성자 - Unity에서 AndroidJavaObject로 인스턴스화하기 위해 필요
                public Shimmer3Bridge() {
                    System.out.println("[SHIMMER_DEBUG] Shimmer3Bridge() ctor");
                }

                public void initialize(Object context) {
                    if (context instanceof Context) {
                        androidContext = (Context) context;
                    } else {
                        androidContext = null;
                    }

                    packetCounter = 0;
                    lastRawLen = 0;
                    lastRawBase64 = "";
                    userRequestedDisconnect = false;

                    synchronized (dataLock) {
                        latestData.isConnected = false;
                        latestData.timestamp = System.currentTimeMillis();
                    }

                    try {
                        if (androidContext != null) {
                            Context appCtx = androidContext.getApplicationContext();
                            if (appCtx instanceof Application) {
                                BleManager.getInstance().init((Application) appCtx);
                            }
                        }
                    } catch (Throwable t) {
                        System.out.println(TAG + ": FastBle init failed: " + t.getMessage());
                    }

                    try {
                        if (androidContext != null) {
                            btManager = new ShimmerBluetoothManagerAndroid(androidContext, shimmerHandler);
                        }
                    } catch (Exception e) {
                        btManager = null;
                        System.out.println(TAG + ": Failed to create ShimmerBluetoothManagerAndroid: " + e.getMessage());
                    }
                }

                public boolean connect(String bluetoothAddress) {
                    requestedDeviceAddress = bluetoothAddress;
                    userRequestedDisconnect = false;

                    if (btManager == null) {
                        System.out.println(TAG + ": connect() called but btManager is null (did initialize() get a Context?)");
                        return false;
                    }

                    try {
                        // Our existing custom implementation (and the Shimmer BLE driver) used the Shimmer3R UUID set.
                        // Passing a deviceName containing "SHIMMER3R" ensures the manager uses HW_ID.SHIMMER_3R.
                        btManager.connectShimmer3BLEThroughBTAddress(bluetoothAddress, "SHIMMER3R-", androidContext);
                        return true;
                    } catch (Exception e) {
                        System.out.println(TAG + ": connect() failed: " + e.getMessage());
                        return false;
                    }
                }

                public void forceConnect() {
                    if (requestedDeviceAddress != null) {
                        disconnect();
                        connect(requestedDeviceAddress);
                    }
                }

                public boolean isConnected() {
                    return btState == ShimmerBluetooth.BT_STATE.CONNECTED || btState == ShimmerBluetooth.BT_STATE.STREAMING
                            || btState == ShimmerBluetooth.BT_STATE.SDLOGGING || btState == ShimmerBluetooth.BT_STATE.STREAMING_AND_SDLOGGING;
                }

                public String getConnectionStatus() {
                    return "State=" + btState + (requestedDeviceAddress != null ? (" MAC=" + requestedDeviceAddress) : "");
                }

                public Shimmer3Data getLatestData() {
                    synchronized (dataLock) {
                        Shimmer3Data copy = new Shimmer3Data();
                        copy.gsrRaw = latestData.gsrRaw;
                        copy.gsrResistance = latestData.gsrResistance;
                        copy.gsrConductance = latestData.gsrConductance;
                        copy.gsrRawAvailable = latestData.gsrRawAvailable;
                        copy.gsrResistanceAvailable = latestData.gsrResistanceAvailable;
                        copy.gsrConductanceAvailable = latestData.gsrConductanceAvailable;
                        copy.ppgRaw = latestData.ppgRaw;
                        copy.ppgRawAvailable = latestData.ppgRawAvailable;
                        copy.intAdc = latestData.intAdc;
                        copy.extAdc = latestData.extAdc;
                        copy.intAdcChannelId = latestData.intAdcChannelId;
                        copy.extAdcChannelId = latestData.extAdcChannelId;
                        copy.intAdcAvailable = latestData.intAdcAvailable;
                        copy.extAdcAvailable = latestData.extAdcAvailable;
                        copy.adc0 = latestData.adc0;
                        copy.adc1 = latestData.adc1;
                        copy.adc2 = latestData.adc2;
                        copy.adc3 = latestData.adc3;
                        copy.adc4 = latestData.adc4;
                        copy.adc5 = latestData.adc5;
                        copy.frameLen = latestData.frameLen;
                        copy.frameStatus = latestData.frameStatus;
                        copy.accelX = latestData.accelX;
                        copy.accelY = latestData.accelY;
                        copy.accelZ = latestData.accelZ;
                        copy.gyroX = latestData.gyroX;
                        copy.gyroY = latestData.gyroY;
                        copy.gyroZ = latestData.gyroZ;
                        copy.accelAvailable = latestData.accelAvailable;
                        copy.gyroAvailable = latestData.gyroAvailable;
                        copy.isConnected = latestData.isConnected;
                        copy.timestamp = latestData.timestamp;
                        return copy;
                    }
                }

                public void stopStreaming() {
                    if (btManager == null || requestedDeviceAddress == null) {
                        return;
                    }
                    try {
                        btManager.stopStreaming(requestedDeviceAddress);
                    } catch (ShimmerException e) {
                        System.out.println(TAG + ": stopStreaming() failed: " + e.getMessage());
                    }
                }

                public void disconnect() {
                    userRequestedDisconnect = true;
                    if (btManager == null || requestedDeviceAddress == null) {
                        btState = ShimmerBluetooth.BT_STATE.DISCONNECTED;
                        synchronized (dataLock) {
                            latestData.isConnected = false;
                            latestData.timestamp = System.currentTimeMillis();
                        }
                        return;
                    }

                    ShimmerDevice device = btManager.getShimmer(requestedDeviceAddress);
                    if (device != null) {
                        try {
                            device.disconnect();
                        } catch (ShimmerException e) {
                            System.out.println(TAG + ": disconnect() failed: " + e.getMessage());
                        }
                    } else {
                        btManager.disconnectAllDevices();
                    }
                }

                public void shutdown() {
                    stopStreaming();
                    disconnect();
                    btManager = null;
                    androidContext = null;
                }

                public long getPacketCounter() {
                    return packetCounter;
                }

                public int getLastRawLen() {
                    return lastRawLen;
                }

                public String getLastRawBase64() {
                    return lastRawBase64;
                }

                private void handleStateChange(Object obj) {
                    ShimmerBluetooth.BT_STATE state = null;
                    if (obj instanceof ObjectCluster) {
                        state = ((ObjectCluster) obj).mState;
                    } else if (obj instanceof ShimmerBluetooth.BT_STATE) {
                        state = (ShimmerBluetooth.BT_STATE) obj;
                    }

                    if (state != null) {
                        btState = state;
                        synchronized (dataLock) {
                            latestData.isConnected = isConnected();
                            latestData.timestamp = System.currentTimeMillis();
                        }
                    }
                }

                private void handleNotificationMessage(Object obj) {
                    if (!(obj instanceof ShimmerMsg)) {
                        return;
                    }
                    ShimmerMsg shimmerMsg = (ShimmerMsg) obj;
                    if (requestedDeviceAddress == null || btManager == null) {
                        return;
                    }

                    if (shimmerMsg.mIdentifier == ShimmerMsg.NOTIFICATION_SHIMMER_FULLY_INITIALIZED) {
                        // Auto-start streaming once initialized.
                        try {
                            ShimmerDevice device = btManager.getShimmer(requestedDeviceAddress);
                            if (device != null) {
                                device.startStreaming();
                            }
                        } catch (ShimmerException e) {
                            System.out.println(TAG + ": startStreaming() failed: " + e.getMessage());
                        }
                    }
                }

                private void handleDataPacket(Object obj) {
                    if (!(obj instanceof ObjectCluster)) {
                        return;
                    }

                    ObjectCluster oc = (ObjectCluster) obj;
                    packetCounter++;

                    // The official SDK does not expose raw BLE notification bytes in this callback.
                    // Keep raw fields stable (0 / "") while still advancing packetCounter.
                    lastRawLen = 0;
                    lastRawBase64 = "";

                    Double gsrResistance = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.GSR_RESISTANCE);
                    Double gsrConductance = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.GSR_CONDUCTANCE);
                    Double ppg = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.INT_EXP_ADC_A13);
                    Double accelX = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.ACCEL_LN_X);
                    Double accelY = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.ACCEL_LN_Y);
                    Double accelZ = getCal(oc, Configuration.Shimmer3.ObjectClusterSensorName.ACCEL_LN_Z);

                    synchronized (dataLock) {
                        if (gsrResistance != null) {
                            latestData.gsrResistance = gsrResistance;
                            latestData.gsrResistanceAvailable = true;
                        } else {
                            latestData.gsrResistanceAvailable = false;
                        }

                        if (gsrConductance != null) {
                            latestData.gsrConductance = gsrConductance;
                            latestData.gsrConductanceAvailable = true;
                        } else if (gsrResistance != null && gsrResistance > 0) {
                            // fallback: conductance in microSiemens
                            latestData.gsrConductance = (1.0 / gsrResistance) * 1_000_000.0;
                            latestData.gsrConductanceAvailable = true;
                        } else {
                            latestData.gsrConductanceAvailable = false;
                        }

                        if (ppg != null) {
                            latestData.ppgRaw = (int) Math.round(ppg);
                            latestData.ppgRawAvailable = true;
                            latestData.intAdc = latestData.ppgRaw;
                            latestData.intAdcAvailable = true;
                            latestData.intAdcChannelId = 13;
                        } else {
                            latestData.ppgRawAvailable = false;
                            latestData.intAdcAvailable = false;
                        }

                        if (accelX != null && accelY != null && accelZ != null) {
                            latestData.accelX = (int) Math.round(accelX);
                            latestData.accelY = (int) Math.round(accelY);
                            latestData.accelZ = (int) Math.round(accelZ);
                            latestData.accelAvailable = true;
                        } else {
                            latestData.accelAvailable = false;
                        }

                        // Gyro/ADC frame fields are not mapped yet in this wrapper.
                        latestData.gyroAvailable = false;
                        latestData.frameLen = 0;
                        latestData.frameStatus = 0;

                        latestData.isConnected = isConnected();
                        latestData.timestamp = System.currentTimeMillis();
                    }
                }

                private static Double getCal(ObjectCluster oc, String channelName) {
                    try {
                        Collection<FormatCluster> formats = oc.getCollectionOfFormatClusters(channelName);
                        if (formats == null) {
                            return null;
                        }
                        FormatCluster fc = (FormatCluster) ObjectCluster.returnFormatCluster(formats, "CAL");
                        if (fc == null) {
                            return null;
                        }
                        return fc.mData;
                    } catch (Throwable t) {
                        return null;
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
                scheduleInquiryRetry();
            }
            return;
        }

        System.out.println(
                "SHIMMER_REAL: Notifications enabled" + (hadCccdFailures ? " (with CCCD failures)" : "")
                        + "; sending START_STREAMING (no flowCharacteristic)");
        sendCommand(gatt, CMD_START_STREAMING);

        // Request channel list (best-effort) so we can map streamed words without heuristics.
        scheduleInquiryRetry();
    }

    private void scheduleInquiryRetry() {
        // Retry a few times after streaming starts; do not spam indefinitely.
        if (haveInquiryChannels) return;
        if (inquiryAttempts >= 3) return;
        inquiryAttempts++;

        mainHandler.postDelayed(() -> {
            if (haveInquiryChannels) return;
            BluetoothGatt currentGatt;
            synchronized (gattLock) {
                currentGatt = gatt;
            }
            if (currentGatt == null || !isConnected) return;
            System.out.println("SHIMMER_REAL: sending INQUIRY (attempt=" + inquiryAttempts + ")");
            lastInquirySentAtMs = System.currentTimeMillis();
            inquiryDebugFramesLogged = 0;
            sendCommand(currentGatt, CMD_INQUIRY);
        }, 600L * inquiryAttempts);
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

        // CSV logging policy (raw-only): do not parse/decode notifications here.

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

        // No frame parsing / inquiry parsing: raw payload only.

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
                logger.logShimmer(
                    addr,
                    packetCounter,
                    lastPacketSize,
                    lastNotificationPayloadBase64,
                    serviceUuid,
                    charUuid);
        }
    }

    private static final int[] INTERNAL_ADC_CHANNEL_PREF = new int[] { 1, 12, 13, 14 };
    private static final int[] EXTERNAL_ADC_CHANNEL_PREF = new int[] { 6, 7, 15 };

    // Shimmer GSR+ User Guide (Rev 1.13): GSR signal is connected to ADC1 (P6.1).
    // We only claim GSR raw when INQUIRY channel mapping proves that ADC1 is present in the stream.
    private static final int GSR_INTERNAL_ADC_CHANNEL_ID = 1;

    private static int bytesPerChannelOrUnknown(int channelId) {
        // Hard guard: only declare bytes for channels we are confident about.
        // ADC channels (as requested) are treated as 16-bit words in the common 13-byte frame.
        if (contains(INTERNAL_ADC_CHANNEL_PREF, channelId) || contains(EXTERNAL_ADC_CHANNEL_PREF, channelId)) {
            return 2;
        }
        return -1;
    }

    private static boolean contains(int[] arr, int v) {
        if (arr == null) return false;
        for (int x : arr) {
            if (x == v) return true;
        }
        return false;
    }

    private void applyInquiryChannelMapping(DecodedFrame decoded) {
        if (decoded == null) return;
        if (!haveInquiryChannels) {
            currentIntAdcAvailable = false;
            currentExtAdcAvailable = false;
            currentIntAdcChannelId = 0;
            currentExtAdcChannelId = 0;
            return;
        }

        List<Integer> ch;
        synchronized (shimmerChannelLock) {
            ch = inquiryChannelsOrdered;
        }
        if (ch == null || ch.isEmpty()) {
            currentIntAdcAvailable = false;
            currentExtAdcAvailable = false;
            currentIntAdcChannelId = 0;
            currentExtAdcChannelId = 0;
            return;
        }

        // Hard guard (B): only allow mapping when the channel list's declared byte sizes match the decoded frame.
        // This project currently only decodes the 13-byte common frame (6 * u16 + 1 status byte).
        int expectedPayloadBytes = 0;
        int nToCheck = Math.min(ch.size(), 6);
        for (int i = 0; i < nToCheck; i++) {
            Integer chanIdObj = ch.get(i);
            if (chanIdObj == null) {
                expectedPayloadBytes = -1;
                break;
            }
            int b = bytesPerChannelOrUnknown(chanIdObj);
            if (b <= 0) {
                expectedPayloadBytes = -1;
                break;
            }
            expectedPayloadBytes += b;
        }
        // Must be exactly 12 payload bytes for the known common frame.
        if (expectedPayloadBytes != 12 || decoded.frameLen != SHIMMER_COMMON_FRAME_LEN) {
            currentIntAdcAvailable = false;
            currentExtAdcAvailable = false;
            currentIntAdcChannelId = 0;
            currentExtAdcChannelId = 0;
            return;
        }

        // Only the common 6-word frame is decoded today.
        // Map w0..w5 in the order reported by INQUIRY.
        int[] wordsU16 = new int[] { decoded.w0, decoded.w1, decoded.w2, decoded.w3, decoded.w4, decoded.w5 };

        Integer pickedInt = null;
        Integer pickedExt = null;
        Integer pickedIntChan = null;
        Integer pickedExtChan = null;

        Integer pickedGsr = null;

        int n = Math.min(ch.size(), wordsU16.length);
        for (int i = 0; i < n; i++) {
            Integer chanIdObj = ch.get(i);
            if (chanIdObj == null) continue;
            int chanId = chanIdObj.intValue();
            int valueU16 = wordsU16[i];

            // Deterministic GSR mapping: only ADC1 is treated as GSR raw (packed 16-bit ADCValue).
            if (pickedGsr == null && chanId == GSR_INTERNAL_ADC_CHANNEL_ID) {
                pickedGsr = valueU16;
            }

            // User-defined ADC mapping:
            // - Internal ADC channels: 1,12,13,14
            // - External ADC channels: 6,7,15
            if (pickedInt == null && contains(INTERNAL_ADC_CHANNEL_PREF, chanId)) {
                pickedInt = valueU16;
                pickedIntChan = chanId;
            }
            if (pickedExt == null && contains(EXTERNAL_ADC_CHANNEL_PREF, chanId)) {
                pickedExt = valueU16;
                pickedExtChan = chanId;
            }
        }

        if (pickedInt != null) {
            currentIntAdc = pickedInt;
            currentIntAdcAvailable = true;
            currentIntAdcChannelId = (pickedIntChan != null) ? pickedIntChan : 0;
        } else {
            currentIntAdcAvailable = false;
            currentIntAdcChannelId = 0;
        }
        if (pickedExt != null) {
            currentExtAdc = pickedExt;
            currentExtAdcAvailable = true;
            currentExtAdcChannelId = (pickedExtChan != null) ? pickedExtChan : 0;
        } else {
            currentExtAdcAvailable = false;
            currentExtAdcChannelId = 0;
        }

        // If (and only if) ADC1 is present in the INQUIRY channel list, compute GSR fields using
        // the document-defined packed format and fixed feedback resistors.
        if (pickedGsr != null) {
            currentGsrRaw = pickedGsr;
            Double rs = computeGsrResistanceOhms(pickedGsr);
            currentGsrResistance = rs;
            currentGsrConductance = computeGsrConductanceMicroSiemens(rs);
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

    private DecodedFrame tryParseShimmerFrames(UUID sourceCharUuid, byte[] chunk) {
        if (chunk == null || chunk.length == 0) return null;

        DecodedFrame lastDecoded = null;

        ByteArrayOutputStream rxBuffer = shimmerRxBufferUnack;
        if (UUID_CYSPP_ACK_DATA.equals(sourceCharUuid)) {
            rxBuffer = shimmerRxBufferAck;
        } else if (UUID_CYSPP_UNACK_DATA.equals(sourceCharUuid)) {
            rxBuffer = shimmerRxBufferUnack;
        }

        synchronized (shimmerParseLock) {
            try {
                rxBuffer.write(chunk);
            } catch (Exception e) {
                // If buffer write fails for any reason, drop state rather than producing wrong values.
                rxBuffer.reset();
                return null;
            }

            byte[] buf = rxBuffer.toByteArray();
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

                    // Diagnostic: during the INQUIRY window, log any frame that starts with 0x01/0x81.
                    // This helps pin down the actual response format without guessing.
                    maybeLogInquiryFrame(frame);

                    // Attempt to parse INQUIRY responses from ANY frame length.
                    // (Some firmwares may pack INQUIRY replies into the same 0xC3 framing length.)
                    tryParseInquiryChannels(frame);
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
                rxBuffer.reset();
                if (start < buf.length) {
                    try {
                        rxBuffer.write(buf, start, buf.length - start);
                    } catch (Exception ignored) {
                        rxBuffer.reset();
                    }
                }
            }
        }

        return lastDecoded;
    }

    private void maybeLogInquiryFrame(byte[] frame) {
        if (frame == null || frame.length == 0) return;
        if (haveInquiryChannels) return;
        long now = System.currentTimeMillis();
        if (lastInquirySentAtMs <= 0L || (now - lastInquirySentAtMs) > 5000L) return;

        int type = frame[0] & 0xFF;
        if (type != (CMD_INQUIRY & 0xFF) && type != ((CMD_INQUIRY | (byte) 0x80) & 0xFF)) return;

        if (inquiryDebugFramesLogged >= 5) return;
        inquiryDebugFramesLogged++;

        int cap = Math.min(frame.length, 64);
        StringBuilder sb = new StringBuilder(cap * 2);
        for (int i = 0; i < cap; i++) {
            sb.append(String.format("%02X", frame[i] & 0xFF));
        }
        System.out.println(
                "SHIMMER_REAL: INQUIRY frameCandidate len=" + frame.length
                        + " hexCap=" + sb
                        + (frame.length > cap ? "..." : ""));
    }

    private void tryParseInquiryChannelsFromChunk(byte[] payload) {
        if (payload == null || payload.length < 2) return;

        // Only attempt within the INQUIRY response window.
        long now = System.currentTimeMillis();
        if (lastInquirySentAtMs <= 0L || (now - lastInquirySentAtMs) > 5000L) {
            return;
        }
        if (haveInquiryChannels) return;

        // Fast path: if the chunk itself starts with an INQUIRY response.
        if (tryParseInquiryChannelsAtOffset(payload, 0)) return;

        // Robust path: scan within the chunk for a valid header.
        // This is still strict: we only accept the exact [type][N][N ids...] structure.
        for (int off = 1; off <= payload.length - 2; off++) {
            int b0 = payload[off] & 0xFF;
            if (b0 != (CMD_INQUIRY & 0xFF) && b0 != ((CMD_INQUIRY | (byte) 0x80) & 0xFF)) continue;
            if (tryParseInquiryChannelsAtOffset(payload, off)) return;
        }
    }

    private void logInquiryWindowPayload(UUID uuid, byte[] payload) {
        if (payload == null) return;
        long now = System.currentTimeMillis();
        if (lastInquirySentAtMs <= 0L) return;
        long ageMs = now - lastInquirySentAtMs;
        if (ageMs < 0L || ageMs > 5000L) return;
        if (haveInquiryChannels) return;

        int firstMatch = -1;
        for (int i = 0; i < payload.length; i++) {
            int b = payload[i] & 0xFF;
            if (b == (CMD_INQUIRY & 0xFF) || b == ((CMD_INQUIRY | (byte) 0x80) & 0xFF)) {
                firstMatch = i;
                break;
            }
        }

        int headN = Math.min(payload.length, 16);
        StringBuilder sb = new StringBuilder(headN * 2);
        for (int i = 0; i < headN; i++) {
            sb.append(String.format("%02X", payload[i] & 0xFF));
        }

        System.out.println(
                "SHIMMER_REAL: inquiryWindow payload uuid=" + uuid
                        + " ageMs=" + ageMs
                        + " len=" + payload.length
                        + " headHex=" + sb
                        + (firstMatch >= 0 ? (" matchAt=" + firstMatch) : ""));
    }

    private boolean tryParseInquiryChannelsAtOffset(byte[] bytes, int offset) {
        if (bytes == null) return false;
        if (offset < 0 || offset + 2 > bytes.length) return false;

        int type = bytes[offset] & 0xFF;
        if (type != (CMD_INQUIRY & 0xFF) && type != ((CMD_INQUIRY | (byte) 0x80) & 0xFF)) {
            return false;
        }
        int n = bytes[offset + 1] & 0xFF;
        if (n <= 0 || n > 32) return false;
        int need = 2 + n;
        if (offset + need > bytes.length) return false;

        ArrayList<Integer> parsed = new ArrayList<>();
        boolean hasGsrAdc1 = false;
        for (int i = 0; i < n; i++) {
            int v = bytes[offset + 2 + i] & 0xFF;
            if (v <= 0 || v > 255) return false;
            if (v == GSR_INTERNAL_ADC_CHANNEL_ID) hasGsrAdc1 = true;
            parsed.add(v);
        }

        // We only accept channel lists that explicitly include ADC1 (the GSR input per doc).
        // This prevents accidental matches in raw sensor streams.
        if (!hasGsrAdc1) return false;

        synchronized (shimmerChannelLock) {
            inquiryChannelsOrdered = parsed;
            haveInquiryChannels = true;
            lastInquiryDecodedAtMs = System.currentTimeMillis();
        }
        System.out.println(
                "SHIMMER_REAL: INQUIRY channels(n=" + n + ")=" + parsed + " (source=chunk@" + offset + ")");
        return true;
    }

    private void tryParseInquiryChannels(byte[] frame) {
        if (frame == null || frame.length == 0) return;

        // Avoid false positives: only accept INQUIRY responses shortly after an INQUIRY request.
        long now = System.currentTimeMillis();
        if (lastInquirySentAtMs <= 0L || (now - lastInquirySentAtMs) > 5000L) {
            return;
        }

        // Hard guard (A): require an explicit response type byte + length-consistent channel list.
        // Expected candidate formats (best-effort):
        //   [type=0x01 or 0x81][N][chanId x N][...optional trailer]
        // We do NOT accept "random bytes that look like channel ids".
        int type = frame[0] & 0xFF;
        if (type != (CMD_INQUIRY & 0xFF) && type != ((CMD_INQUIRY | (byte) 0x80) & 0xFF)) {
            return;
        }
        if (frame.length < 2) return;
        int n = frame[1] & 0xFF;
        if (n <= 0 || n > 32) return;
        int need = 2 + n;
        if (frame.length < need) return;

        ArrayList<Integer> parsed = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int v = frame[2 + i] & 0xFF;
            if (v <= 0 || v > 255) {
                return;
            }
            parsed.add(v);
        }
        synchronized (shimmerChannelLock) {
            inquiryChannelsOrdered = parsed;
            haveInquiryChannels = true;
            lastInquiryDecodedAtMs = System.currentTimeMillis();
        }
        System.out.println(
                "SHIMMER_REAL: INQUIRY channels(n=" + n + ")=" + parsed + " (frameLen=" + frame.length + ")");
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
        System.out.println("[SHIMMER_DEBUG] UI tick: 128 Hz (~7.813ms intervals)");
        System.out.println("[SHIMMER_DEBUG] Connection status: " + (isConnected ? "CONNECTED" : "DISCONNECTED"));
        System.out.println("[SHIMMER_DEBUG] Hardware detected: " + (hardwareDetected ? "YES" : "NO"));
        
        // Start collecting data from real hardware
        // UI/polling tick only. Actual BLE streaming rate is configured on the Shimmer device.
        sensorDataCollector.scheduleAtFixedRate(() -> {
            collectRealHardwareData();
        }, 0, 7813, TimeUnit.MICROSECONDS); // ~128 Hz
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
        // In strict raw-only mode, all decoded numeric fields must remain unavailable.
        data.gsrRaw = (currentGsrRaw != null) ? currentGsrRaw.intValue() : 0;
        data.gsrRawAvailable = decodedFresh && (currentGsrRaw != null);
        data.gsrResistanceAvailable = decodedFresh && (currentGsrResistance != null);
        data.gsrConductanceAvailable = decodedFresh && (currentGsrConductance != null);
        data.gsrResistance = (currentGsrResistance != null) ? currentGsrResistance.doubleValue() : 0.0;
        data.gsrConductance = (currentGsrConductance != null) ? currentGsrConductance.doubleValue() : 0.0;
        data.ppgRaw = (currentPpgRaw != null) ? currentPpgRaw.intValue() : 0;
        data.ppgRawAvailable = !StrictMode.STRICT_RAW_ONLY && decodedFresh && (currentPpgRaw != null);

        // intAdc/extAdc come ONLY from INQUIRY-defined channel mapping.
        data.intAdc = currentIntAdc;
        data.extAdc = currentExtAdc;
        data.intAdcAvailable = decodedFresh && currentIntAdcAvailable;
        data.extAdcAvailable = decodedFresh && currentExtAdcAvailable;
        data.intAdcChannelId = currentIntAdcChannelId;
        data.extAdcChannelId = currentExtAdcChannelId;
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
        currentGsrRaw = null;
        currentGsrResistance = null;
        currentGsrConductance = null;
        currentPpgRaw = null;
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

        final boolean strictNulls = StrictMode.STRICT_RAW_ONLY;

        // --- core fields expected by Unity ---
        json.append("\"timestamp\":").append(ts).append(",");
        if (strictNulls && !data.gsrRawAvailable) {
            json.append("\"gsrRaw\":null,");
        } else {
            json.append("\"gsrRaw\":").append(data.gsrRaw).append(",");
        }
        json.append("\"gsrRawAvailable\":").append(data.gsrRawAvailable).append(",");
        if (strictNulls && !data.gsrResistanceAvailable) {
            json.append("\"gsrResistance\":null,");
        } else {
            json.append("\"gsrResistance\":").append((float) data.gsrResistance).append(",");
        }
        if (strictNulls && !data.gsrConductanceAvailable) {
            json.append("\"gsrConductance\":null,");
        } else {
            json.append("\"gsrConductance\":").append((float) data.gsrConductance).append(",");
        }
        json.append("\"gsrResistanceAvailable\":").append(data.gsrResistanceAvailable).append(",");
        json.append("\"gsrConductanceAvailable\":").append(data.gsrConductanceAvailable).append(",");

        // Not implemented/decoded yet, keep placeholders but mark as unavailable.
        json.append("\"gsrBiasVoltage\":").append(strictNulls ? "null" : "0").append(",");
        json.append("\"gsrBiasVoltageAvailable\":false,");
        json.append("\"gsrBiasCurrent\":").append(strictNulls ? "null" : "0").append(",");
        json.append("\"gsrBiasCurrentAvailable\":false,");

        if (strictNulls && !data.ppgRawAvailable) {
            json.append("\"ppgRaw\":null,");
        } else {
            json.append("\"ppgRaw\":").append(data.ppgRaw).append(",");
        }
        json.append("\"ppgRawAvailable\":").append(data.ppgRawAvailable).append(",");
        json.append("\"ppgAC\":").append(strictNulls ? "null" : "0").append(",");
        json.append("\"ppgACAvailable\":false,");

        json.append("\"pressure\":").append(strictNulls ? "null" : "0").append(",");
        json.append("\"pressureAvailable\":false,");
        json.append("\"temperature\":").append(strictNulls ? "null" : "0").append(",");
        json.append("\"temperatureAvailable\":false,");

        if (strictNulls && !data.accelAvailable) {
            json.append("\"accelX\":null,");
            json.append("\"accelY\":null,");
            json.append("\"accelZ\":null,");
        } else {
            json.append("\"accelX\":").append(data.accelX).append(",");
            json.append("\"accelY\":").append(data.accelY).append(",");
            json.append("\"accelZ\":").append(data.accelZ).append(",");
        }
        json.append("\"accelAvailable\":").append(data.accelAvailable).append(",");

        // Unconfirmed/undecoded fields: keep explicit availability so UI can't mistake zeros as real.
        if (strictNulls && !data.intAdcAvailable) {
            json.append("\"intAdc\":null,");
        } else {
            json.append("\"intAdc\":").append(data.intAdc).append(",");
        }
        json.append("\"intAdcAvailable\":").append(data.intAdcAvailable).append(",");
        if (strictNulls && !data.intAdcAvailable) {
            json.append("\"intAdcChannelId\":null,");
        } else {
            json.append("\"intAdcChannelId\":").append(data.intAdcChannelId).append(",");
        }
        if (strictNulls && !data.extAdcAvailable) {
            json.append("\"extAdc\":null,");
        } else {
            json.append("\"extAdc\":").append(data.extAdc).append(",");
        }
        json.append("\"extAdcAvailable\":").append(data.extAdcAvailable).append(",");
        if (strictNulls && !data.extAdcAvailable) {
            json.append("\"extAdcChannelId\":null,");
        } else {
            json.append("\"extAdcChannelId\":").append(data.extAdcChannelId).append(",");
        }
        if (strictNulls && !data.gyroAvailable) {
            json.append("\"gyroX\":null,");
            json.append("\"gyroY\":null,");
            json.append("\"gyroZ\":null,");
        } else {
            json.append("\"gyroX\":").append(data.gyroX).append(",");
            json.append("\"gyroY\":").append(data.gyroY).append(",");
            json.append("\"gyroZ\":").append(data.gyroZ).append(",");
        }
        json.append("\"gyroAvailable\":").append(data.gyroAvailable).append(",");
        json.append("\"frameLen\":").append(data.frameLen).append(",");
        json.append("\"frameStatus\":").append(data.frameStatus).append(",");
        json.append("\"lastDecodedCharUuid\":\"").append(lastDecodedCharUuid).append("\",");

        // INQUIRY diagnostics (safe: Unity JsonUtility ignores unknown keys)
        json.append("\"inquiryChannelsKnown\":").append(haveInquiryChannels).append(",");
        json.append("\"inquiryChannels\":\"").append(buildInquiryChannelsCsv()).append("\",");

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

    private String buildInquiryChannelsCsv() {
        if (!haveInquiryChannels) return "";
        List<Integer> ch;
        synchronized (shimmerChannelLock) {
            ch = inquiryChannelsOrdered;
        }
        if (ch == null || ch.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ch.size(); i++) {
            Integer v = ch.get(i);
            if (v == null) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(v.intValue());
        }
        return sb.toString();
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
*/