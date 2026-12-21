package com.roman.obdcompanion

import android.app.Activity
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle

/**
 * Transparent activity for Tasker / Automate / shortcuts. Starts/stops
 * background tracking, no UI.
 *
 * Exported by necessity: Tasker/Automate are different apps, so a
 * signature permission would break the feature Roman uses. Mitigation
 * (review 1.3.2): only the two exact documented actions do anything,
 * demo can no longer be requested externally, and every external start
 * is recorded in the auto-start diagnostics. Any app on the phone can
 * still start/stop tracking — documented in APP.md as an accepted
 * tradeoff of external automation.
 */
class TrampolineActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        when (intent?.action) {
            "com.roman.obdcompanion.STOP_BACKGROUND" -> ObdService.stop(this)
            "com.roman.obdcompanion.START_BACKGROUND" -> {
                val ok = ObdService.start(this)
                Profile(this).recordAutoStartAttempt(if (ok) "started" else "fgs_blocked", "external")
            }
            else -> { /* unknown action: ignore */ }
        }
        finish()
    }
}

/** Broadcast control for Tasker "Send Intent" (broadcast). Activity method is more reliable on Android 12+. */
class ControlReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "com.roman.obdcompanion.action.STOP" -> ObdService.stop(context)
            "com.roman.obdcompanion.action.START" -> {
                val ok = ObdService.start(context)
                Profile(context).recordAutoStartAttempt(if (ok) "started" else "fgs_blocked", "external")
            }
        }
    }
}

/**
 * Auto-start when the chosen adapter connects over Bluetooth.
 * Every ACL event is recorded in the persistent diagnostics (time +
 * outcome, never the MAC) so the main screen can explain why tracking
 * did or did not start by itself.
 */
class BtAclReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val profile = Profile(context)
        profile.diagLastAclAtMs = System.currentTimeMillis()
        if (!profile.autoStartOnBt) {
            profile.recordAutoStartAttempt("disabled", "acl")
            return
        }
        if (profile.adapterMac.isEmpty()) {
            profile.recordAutoStartAttempt("no_adapter", "acl")
            return
        }
        val device: BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        val addr = try { device?.address } catch (e: SecurityException) { null }
        if (addr == null || !addr.equals(profile.adapterMac, ignoreCase = true)) {
            profile.recordAutoStartAttempt("adapter_mismatch", "acl")
            return
        }
        val ok = ObdService.start(context)
        profile.recordAutoStartAttempt(if (ok) "started" else "fgs_blocked", "acl")
        LiveState.addLog("ACL connected (chosen adapter) -> auto-start ${if (ok) "started" else "BLOCKED"}")
    }
}
