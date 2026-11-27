package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.AdbRunner
import com.jefferyforbes.flowdebugger.cli.CliRuntime

/** Ensures the device is awake and unlocked before any capture; never capture a lock screen. */
internal object DeviceReadiness {
    private fun asleep(adb: AdbRunner): Boolean {
        val out = adb.run(listOf("shell", "dumpsys", "power")).stdout
        return out.contains("mWakefulness=Asleep") || out.contains("mWakefulness=Dozing")
    }

    private fun keyguardShowing(adb: AdbRunner): Boolean {
        val out = adb.run(listOf("shell", "dumpsys", "window")).stdout
        return out.contains("isKeyguardShowing=true") || out.contains("mDreamingLockscreen=true")
    }

    fun ensureReady(adb: AdbRunner) {
        if (asleep(adb)) {
            adb.run(listOf("shell", "input", "keyevent", "224"))
            CliRuntime.sleepMs(500)
        }
        if (keyguardShowing(adb)) {
            adb.run(listOf("shell", "wm", "dismiss-keyguard"))
            CliRuntime.sleepMs(500)
            if (keyguardShowing(adb)) error("device locked: unlock and retry")
        }
    }
}
