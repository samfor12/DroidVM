// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright DroidVM contributors
// Additional permissions apply; see ADDITIONAL-PERMISSIONS in the repository root.
package cn.classfun.droidvm.daemon.vm;

import android.content.Context;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.NonNull;

import cn.classfun.droidvm.daemon.display.DaemonSystemContext;
import cn.classfun.droidvm.lib.store.vm.VMState;

/**
 * Holds a wakelock while any VM is running, so the host does not power-collapse the GPU out from
 * under a guest that is still sending virtio-gpu commands.
 *
 * <p>On screen-off the Qualcomm GPU (kgsl) goes to slumber; the guest's next virtio-gpu command
 * then hangs, its scheduler fires a TDR and the guest bugchecks with 0x116 (VIDEO_TDR_FAILURE).
 * Keeping the device awake across that screen-off prevents the collapse without forcing the
 * screen to stay on.</p>
 *
 * <p>Mirrors {@link PeripheralForegroundControl}: driven from {@link VMInstance#setState}, the one
 * edge every VM state transition passes through, and recomputed over every instance in the store
 * so the lock is dropped exactly when the last VM stops.</p>
 */
final class GpuWakeLockControl {
    private static final String TAG = "GpuWakeLock";
    /** Arbitrary, stable tag; only visible in dumpsys power. */
    private static final String LOCK_TAG = "DroidVM:vgpu";

    /** Held while any VM is running; null or released otherwise. */
    private static PowerManager.WakeLock lock;

    private GpuWakeLockControl() {
    }

    /** Recomputes from every instance in {@code store} and acquires or releases the lock. */
    static synchronized void refresh(@NonNull VMInstanceStore store) {
        boolean anyRunning = false;
        try {
            final boolean[] running = {false};
            store.forEach((id, instance) -> {
                if (instance.getState() != VMState.STOPPED) running[0] = true;
            });
            anyRunning = running[0];
        } catch (Exception e) {
            Log.w(TAG, "could not determine running VMs", e);
            return;
        }

        try {
            if (anyRunning) {
                if (lock == null || !lock.isHeld()) acquire();
            } else if (lock != null && lock.isHeld()) {
                lock.release();
                Log.i(TAG, "wakelock released");
            }
        } catch (Exception e) {
            // A wakelock failure must never take a VM down.
            Log.w(TAG, "wakelock acquire/release failed", e);
        }
    }

    private static void acquire() {
        final Context context = DaemonSystemContext.get();
        if (context == null) {
            // No Context means no PowerManager; leave lock null so a later call retries.
            Log.w(TAG, "no system context; wakelock not acquired");
            return;
        }
        final PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG);
        // Held for the life of the VM(s), not a fixed timeout.
        lock.acquire();
        Log.i(TAG, "wakelock acquired");
    }
}
