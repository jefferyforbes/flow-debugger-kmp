package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FlowDebuggerControllerTest {

    private val testDispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        Dispatchers.resetMain()
    }

    @Test
    fun testDelayOverrideAndResetToDefault() {
        assertFalse(FlowDebuggerController.isUserDelayOverride.value)
        assertEquals(3, FlowDebuggerController.delaySeconds.value)

        FlowDebuggerController.setDelaySeconds(7)
        assertTrue(FlowDebuggerController.isUserDelayOverride.value)
        assertEquals(7, FlowDebuggerController.delaySeconds.value)

        FlowDebuggerController.resetDelayToDefault()
        assertFalse(FlowDebuggerController.isUserDelayOverride.value)
        assertEquals(3, FlowDebuggerController.delaySeconds.value)
    }

    @Test
    fun testLastErrorStateAndClearError() {
        assertNull(FlowDebuggerController.lastError.value)

        FlowDebuggerController.setOnStepDispatchedListener {
            throw IllegalStateException("Simulated step failure")
        }

        val step = FlowStep(name = "Failing Step", type = StepType.ROUTE, target = "test/route")
        val preset = FlowDefinition(id = "fail_flow", name = "Fail Flow", steps = listOf(step))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = true)

        assertNotNull(FlowDebuggerController.lastError.value)
        assertTrue(FlowDebuggerController.lastError.value!!.contains("Simulated step failure"))

        FlowDebuggerController.clearError()
        assertNull(FlowDebuggerController.lastError.value)
    }

    @Test
    fun testPlaybackCoroutineExceptionHandlerCatchesPlaybackErrors() = runTest(testDispatcher) {
        assertNull(FlowDebuggerController.lastError.value)

        var throwInPlayback = false
        FlowDebuggerController.setOnStepDispatchedListener {
            if (throwInPlayback) {
                throw RuntimeException("Fatal playback loop exception")
            }
        }

        val step1 = FlowStep(name = "Step 1", type = StepType.ROUTE, target = "screen1", delaySec = 1)
        val step2 = FlowStep(name = "Step 2", type = StepType.ROUTE, target = "screen2", delaySec = 1)
        val preset = FlowDefinition(id = "multi_flow", name = "Multi Flow", steps = listOf(step1, step2))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)

        throwInPlayback = true
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceUntilIdle()

        assertNotNull(FlowDebuggerController.lastError.value)
        assertTrue(FlowDebuggerController.lastError.value!!.contains("Fatal playback loop exception"))
    }
}
