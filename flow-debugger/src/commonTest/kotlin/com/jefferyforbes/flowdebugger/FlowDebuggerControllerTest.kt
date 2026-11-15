package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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

    @Test
    fun testLoadManifestJsonWithMatchingAppId() {
        FlowDebuggerController.setTargetAppId("com.jefferyforbes.relay")

        val relayManifest = """
            {
              "app_id": "com.jefferyforbes.relay",
              "flows": [
                {
                  "id": "relay_journey",
                  "name": "Relay Journey",
                  "steps": [{"name": "Step 1", "type": "route", "target": "voice"}]
                }
              ]
            }
        """.trimIndent()

        val accepted = FlowDebuggerController.loadManifestJson(relayManifest)
        assertTrue(accepted)
        assertEquals("relay_journey", FlowDebuggerController.activePreset.value.id)
    }

    @Test
    fun testLoadManifestJsonRejectsMismatchedAppId() {
        FlowDebuggerController.setTargetAppId("com.jefferyforbes.relay")

        val initialPreset = FlowDebuggerController.activePreset.value

        val reflectManifest = """
            {
              "app_id": "com.jefferyforbes.reflect",
              "flows": [
                {
                  "id": "reflect_soap_journey",
                  "name": "Reflect SOAP Journey",
                  "steps": [{"name": "Step 1", "type": "route", "target": "SoapReview"}]
                }
              ]
            }
        """.trimIndent()

        val accepted = FlowDebuggerController.loadManifestJson(reflectManifest, validateAppId = true)
        assertFalse(accepted)
        // Active preset must not be replaced with Reflect preset
        assertEquals(initialPreset.id, FlowDebuggerController.activePreset.value.id)
    }

    @Test
    fun testLoadManifestJsonAllowsBlankAppIdForCompatibility() {
        FlowDebuggerController.setTargetAppId("com.jefferyforbes.relay")

        val genericManifest = """
            {
              "app_id": "",
              "flows": [
                {
                  "id": "generic_flow",
                  "name": "Generic Flow",
                  "steps": [{"name": "Generic Step", "type": "route", "target": "home"}]
                }
              ]
            }
        """.trimIndent()

        val accepted = FlowDebuggerController.loadManifestJson(genericManifest, validateAppId = true)
        assertTrue(accepted)
        assertEquals("generic_flow", FlowDebuggerController.activePreset.value.id)
    }

    @Test
    fun testLoadManifestJsonAllowsBypassValidation() {
        FlowDebuggerController.setTargetAppId("com.jefferyforbes.relay")

        val reflectManifest = """
            {
              "app_id": "com.jefferyforbes.reflect",
              "flows": [
                {
                  "id": "forced_flow",
                  "name": "Forced Flow",
                  "steps": [{"name": "Step 1", "type": "route", "target": "forced"}]
                }
              ]
            }
        """.trimIndent()

        val accepted = FlowDebuggerController.loadManifestJson(reflectManifest, validateAppId = false)
        assertTrue(accepted)
        assertEquals("forced_flow", FlowDebuggerController.activePreset.value.id)
    }

    @Test
    fun testPlayResumingFromPausedAtFinalStepCompletesWithoutResettingToZero() = runTest(testDispatcher) {
        val dispatchedSteps = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedSteps.add(it.name) }

        val step0 = FlowStep(name = "Step 0", type = StepType.ROUTE, target = "s0", delaySec = 1)
        val step1 = FlowStep(name = "Step 1", type = StepType.ROUTE, target = "s1", delaySec = 1)
        val preset = FlowDefinition(id = "two_steps", name = "Two Steps", steps = listOf(step0, step1))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.jumpToStep(1)
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(com.jefferyforbes.flowdebugger.model.PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        dispatchedSteps.clear()

        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(com.jefferyforbes.flowdebugger.model.PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        assertTrue(dispatchedSteps.isEmpty())
    }

    @Test
    fun testShouldAutoReloadFileRespectsExplicitHotReloadAndPerPathModifiedTimestamps() {
        val customPath = "/data/local/tmp/custom_flows.json"
        val defaultPath = FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH

        assertTrue(FlowDebuggerController.shouldAutoReloadFile(defaultPath, 1000L, -1L))

        FlowDebuggerController.recordHotReloadFile(customPath, 2000L)
        assertFalse(FlowDebuggerController.shouldAutoReloadFile(customPath, 2000L, -1L))
        assertFalse(FlowDebuggerController.shouldAutoReloadFile(defaultPath, 1500L, -1L))
        assertTrue(FlowDebuggerController.shouldAutoReloadFile(defaultPath, 2500L, -1L))
    }

    @Test
    fun testIsEngagedFollowsDrawerOpenAndClose() {
        assertFalse(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.open()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.close()
        assertFalse(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.toggle()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.toggle()
        assertFalse(FlowDebuggerController.isEngaged.value)
    }

    @Test
    fun testIsEngagedFollowsPlaybackStateWhenDrawerIsClosed() = runTest(testDispatcher) {
        val step1 = FlowStep(name = "Step 1", type = StepType.ROUTE, target = "s1", delaySec = 1)
        val step2 = FlowStep(name = "Step 2", type = StepType.ROUTE, target = "s2", delaySec = 1)
        val preset = FlowDefinition(id = "flow_test", name = "Flow Test", steps = listOf(step1, step2))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        assertFalse(FlowDebuggerController.isOpen.value)
        assertFalse(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.play()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.pause()
        assertFalse(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.play()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.stop()
        assertFalse(FlowDebuggerController.isEngaged.value)
    }

    @Test
    fun testIsEngagedRemainsTrueWhenDrawerIsOpenEvenIfPlaybackStops() {
        val step1 = FlowStep(name = "Step 1", type = StepType.ROUTE, target = "s1", delaySec = 1)
        val preset = FlowDefinition(id = "flow_test", name = "Flow Test", steps = listOf(step1))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.open()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.play()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.pause()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.stop()
        assertTrue(FlowDebuggerController.isEngaged.value)

        FlowDebuggerController.close()
        assertFalse(FlowDebuggerController.isEngaged.value)
    }

    @Test
    fun testIsEngagedTransitionsToFalseWhenPlaybackCompletesWithDrawerClosed() = runTest(testDispatcher) {
        val step1 = FlowStep(name = "Step 1", type = StepType.ROUTE, target = "s1", delaySec = 1)
        val preset = FlowDefinition(id = "flow_test", name = "Flow Test", steps = listOf(step1))

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        assertFalse(FlowDebuggerController.isOpen.value)

        FlowDebuggerController.play()
        assertTrue(FlowDebuggerController.isEngaged.value)

        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(com.jefferyforbes.flowdebugger.model.PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        assertFalse(FlowDebuggerController.isEngaged.value)
    }

    @Test
    fun testUpdateScenarioStateAndClearScenarioStateWithoutEmittingSteps() = runTest(testDispatcher) {
        val dispatchedViaListener = mutableListOf<FlowStep>()
        val dispatchedViaFlow = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedViaListener.add(it) }
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            FlowDebuggerController.dispatchedSteps.collect { dispatchedViaFlow.add(it) }
        }

        assertNull(FlowDebuggerController.activeScenario.value)
        assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())
        assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())

        FlowDebuggerController.updateScenarioState(
            scenarioId = "checkout_empty",
            toggles = mapOf("loyalty_active" to true),
            extras = mapOf("network" to "offline")
        )

        assertEquals("checkout_empty", FlowDebuggerController.activeScenario.value)
        assertEquals(mapOf("loyalty_active" to true), FlowDebuggerController.stateToggles.value)
        assertEquals(mapOf("network" to "offline"), FlowDebuggerController.stateExtras.value)
        assertNull(FlowDebuggerController.lastError.value)
        assertTrue(dispatchedViaListener.isEmpty())
        assertTrue(dispatchedViaFlow.isEmpty())

        // Incremental merge preserves activeScenario and existing keys
        FlowDebuggerController.updateScenarioState(
            toggles = mapOf("promo_banner" to false),
            extras = mapOf("currency" to "GBP")
        )
        assertEquals("checkout_empty", FlowDebuggerController.activeScenario.value)
        assertEquals(
            mapOf("loyalty_active" to true, "promo_banner" to false),
            FlowDebuggerController.stateToggles.value
        )
        assertEquals(
            mapOf("network" to "offline", "currency" to "GBP"),
            FlowDebuggerController.stateExtras.value
        )

        // resetExisting replaces prior state atomically
        FlowDebuggerController.updateScenarioState(
            scenarioId = "fresh_scenario",
            toggles = mapOf("vip_only" to true),
            resetExisting = true
        )
        assertEquals("fresh_scenario", FlowDebuggerController.activeScenario.value)
        assertEquals(mapOf("vip_only" to true), FlowDebuggerController.stateToggles.value)
        assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())

        FlowDebuggerController.clearScenarioState()
        assertNull(FlowDebuggerController.activeScenario.value)
        assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())
        assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())
        assertTrue(dispatchedViaListener.isEmpty())
        assertTrue(dispatchedViaFlow.isEmpty())

        collectJob.cancel()
    }

    @Test
    fun testDispatchStepSynchronizesStateWithoutAlteringPlaybackCursor() {
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }

        val preset = FlowDefinition(
            id = "main_flow",
            name = "Main Flow",
            steps = listOf(
                FlowStep(name = "Preset Step 0", type = StepType.ROUTE, target = "home"),
                FlowStep(name = "Preset Step 1", type = StepType.ROUTE, target = "cart")
            )
        )
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)

        val adHocStep = FlowStep(
            name = "Ad-hoc Promo",
            type = StepType.ROUTE,
            target = "promo/banner",
            scenarioId = "promo_applied",
            stateToggles = mapOf("loyalty_active" to true),
            extras = mapOf("tier" to "gold")
        )
        FlowDebuggerController.dispatchStep(adHocStep)

        assertEquals(listOf("Ad-hoc Promo"), dispatched)
        assertEquals("promo/banner", FlowDebuggerController.activeScreenName.value)
        assertEquals("promo_applied", FlowDebuggerController.activeScenario.value)
        assertEquals(mapOf("loyalty_active" to true), FlowDebuggerController.stateToggles.value)
        assertEquals(mapOf("tier" to "gold"), FlowDebuggerController.stateExtras.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        // Preset playback cursor and stepDispatchedOnLoad remain untouched
        FlowDebuggerController.stepNext()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Ad-hoc Promo", "Preset Step 0"), dispatched)
    }

    @Test
    fun testLoadPresetTransitionsDirectlyToIdleWithoutPausedEmission() = runTest(testDispatcher) {
        val observedStates = mutableListOf<PlaybackState>()
        val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            FlowDebuggerController.playbackState.collect { observedStates.add(it) }
        }

        val preset = FlowDefinition(
            id = "idle_check",
            name = "Idle Check",
            steps = listOf(FlowStep(name = "Step 0", type = StepType.ROUTE, target = "screen0"))
        )

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = true)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        assertFalse(observedStates.contains(PlaybackState.PAUSED))
        collectJob.cancel()
    }

    @Test
    fun testPlayResolvesDispatcherOverrideAndFallsBackToDefaultWithoutSetMain() {
        Dispatchers.resetMain()

        val overrideDispatcher = StandardTestDispatcher()
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }
        FlowDebuggerController.playbackDispatcherOverride = overrideDispatcher

        val preset = FlowDefinition(
            id = "fallback_flow",
            name = "Fallback Flow",
            steps = listOf(FlowStep(name = "Only Step", type = StepType.ROUTE, target = "s1", delaySec = 1))
        )
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.play()

        overrideDispatcher.scheduler.advanceUntilIdle()
        assertEquals(listOf("Only Step"), dispatched)
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)

        // Without override and without Dispatchers.setMain, play() falls back to Dispatchers.Default cleanly
        FlowDebuggerController.clearError()
        FlowDebuggerController.playbackDispatcherOverride = null
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)
        assertEquals(false, FlowDebuggerController.lastError.value?.contains("Main dispatcher") == true)

        FlowDebuggerController.stop()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
    }

    @Test
    fun testGenerationGuardPreventsStalePauseOverrideAndStepPreviousAtZeroNoOps() {
        val overrideDispatcher = StandardTestDispatcher()
        FlowDebuggerController.playbackDispatcherOverride = overrideDispatcher

        val preset = FlowDefinition(
            id = "race_guard",
            name = "Race Guard",
            steps = listOf(FlowStep(name = "Step 0", type = StepType.ROUTE, target = "s0", delaySec = 1))
        )
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)

        // stepPrevious at index 0 while IDLE should remain IDLE (no spurious PAUSED transition)
        FlowDebuggerController.stepPrevious()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        // Play, immediately pause, then advance dispatcher: state must remain PAUSED
        FlowDebuggerController.play()
        FlowDebuggerController.pause()
        overrideDispatcher.scheduler.advanceUntilIdle()
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
    }
}
