package com.impact.unifiedsensorbridge;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;

/**
 * Isolated callback class to avoid anonymous inner-class bytecode patterns that
 * can trigger dexing issues in some Unity/Gradle toolchains.
 */
final class ShimmerGattCallback extends BluetoothGattCallback {
    private final Shimmer3Bridge owner;

    ShimmerGattCallback(Shimmer3Bridge owner) {
        this.owner = owner;
    }

    @Override
    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
        owner.onConnectionStateChangeInternal(gatt, status, newState);
    }

    @Override
    public void onServicesDiscovered(BluetoothGatt gatt, int status) {
        owner.onServicesDiscoveredInternal(gatt, status);
    }

    @Override
    public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
        owner.onDescriptorWriteInternal(gatt, descriptor, status);
    }

    @Override
    public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        owner.onCharacteristicChangedInternal(gatt, characteristic);
    }

    @Override
    public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
        owner.onCharacteristicWriteInternal(gatt, characteristic, status);
    }
}
