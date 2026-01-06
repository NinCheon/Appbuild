package com.impact.unifiedsensorbridge;

import android.os.Handler;
import android.os.SystemClock;

/**
 * Serializes BLE connectGatt() starts across the whole process.
 *
 * Quest/Android BLE stack can become unstable when multiple connectGatt() calls
 * are initiated very close together (e.g., concurrent connects to Polar + Shimmer),
 * sometimes resulting in missing callbacks or stuck connections.
 */
final class BleConnectGate {

    private static final Object LOCK = new Object();
    private static long nextAvailableUptimeMs = 0L;

    private BleConnectGate() {
    }

    static void runOrPost(Handler handler, long minGapMs, Runnable action) {
        if (handler == null || action == null) {
            return;
        }

        final long now = SystemClock.uptimeMillis();
        final long delayMs;
        synchronized (LOCK) {
            delayMs = Math.max(0L, nextAvailableUptimeMs - now);
            long base = Math.max(nextAvailableUptimeMs, now);
            nextAvailableUptimeMs = base + Math.max(0L, minGapMs);
        }

        if (delayMs <= 0L) {
            action.run();
        } else {
            handler.postDelayed(action, delayMs);
        }
    }
}
