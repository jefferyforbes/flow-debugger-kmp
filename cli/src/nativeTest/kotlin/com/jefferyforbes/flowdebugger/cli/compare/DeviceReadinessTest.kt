package com.jefferyforbes.flowdebugger.cli.compare

import com.jefferyforbes.flowdebugger.cli.compare.record.AdbResult
import com.jefferyforbes.flowdebugger.cli.compare.record.CaptureSanity
import com.jefferyforbes.flowdebugger.cli.compare.record.DeviceReadiness
import com.jefferyforbes.flowdebugger.cli.compare.record.Proc
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeviceReadinessTest {
    @AfterTest
    fun tearDown() {
        Proc.sleeper = { }
    }

    @Test
    fun lockedDeviceAborts() {
        Proc.sleeper = { }
        val adb = FakeAdbRunner(responses = mapOf("dumpsys window" to AdbResult(0, "isKeyguardShowing=true")))
        val e = assertFailsWith<IllegalStateException> { DeviceReadiness.ensureReady(adb) }
        assertTrue(e.message!!.contains("device locked"))
        assertEquals(1, adb.count("wm dismiss-keyguard"))
    }

    @Test
    fun asleepDeviceGetsWakeup() {
        Proc.sleeper = { }
        val adb = FakeAdbRunner(responses = mapOf("dumpsys power" to AdbResult(0, "mWakefulness=Asleep")))
        DeviceReadiness.ensureReady(adb)
        assertEquals(1, adb.count("input keyevent 224"))
    }

    @Test
    fun tinyPngIsSuspicious() {
        assertTrue(CaptureSanity.isSuspicious(5_000))
        assertTrue(!CaptureSanity.isSuspicious(200_000))
    }
}
