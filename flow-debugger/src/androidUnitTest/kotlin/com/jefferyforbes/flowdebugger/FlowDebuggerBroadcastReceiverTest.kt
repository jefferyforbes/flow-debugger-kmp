package com.jefferyforbes.flowdebugger

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.receiver.FlowDebuggerBroadcastReceiver
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test

class FlowDebuggerBroadcastReceiverTest {

    private val receiver = FlowDebuggerBroadcastReceiver()

    @Before
    fun setUp() {
        mockkObject(FlowDebuggerController)
    }

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `ignores broadcast when application is not debuggable`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = 0 // not debuggable
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 0) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `handles toggle broadcast when application is debuggable`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.TOGGLE"

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.toggle() }
    }

    @Test
    fun `handles layout bounds broadcasts`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intentOn = mockk<Intent>()
        every { intentOn.action } returns "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON"
        receiver.onReceive(context, intentOn)
        verify(exactly = 1) { FlowDebuggerController.setLayoutBoundsEnabled(true) }

        val intentOff = mockk<Intent>()
        every { intentOff.action } returns "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF"
        receiver.onReceive(context, intentOff)
        verify(exactly = 1) { FlowDebuggerController.setLayoutBoundsEnabled(false) }
    }

    @Test
    fun `hot reload rejects paths outside data local tmp`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        // Path traversal attack targeting /etc/hosts or arbitrary private app paths
        val maliciousIntent = mockk<Intent>()
        every { maliciousIntent.action } returns "com.jefferyforbes.flowdebugger.HOT_RELOAD"
        every { maliciousIntent.getStringExtra("file") } returns "/etc/hosts"

        receiver.onReceive(context, maliciousIntent)

        verify(exactly = 0) { FlowDebuggerController.loadManifestJson(any()) }
    }

    @Test
    fun `handles set delay broadcast`() {
        val context = mockk<Context>()
        val appInfo = ApplicationInfo().apply {
            flags = ApplicationInfo.FLAG_DEBUGGABLE
        }
        every { context.applicationInfo } returns appInfo

        val intent = mockk<Intent>()
        every { intent.action } returns "com.jefferyforbes.flowdebugger.SET_DELAY"
        every { intent.getIntExtra("delay", -1) } returns 5

        receiver.onReceive(context, intent)

        verify(exactly = 1) { FlowDebuggerController.setDelaySeconds(5) }
    }
}
