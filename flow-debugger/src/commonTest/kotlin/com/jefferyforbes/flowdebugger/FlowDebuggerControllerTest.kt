package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.controller.PlatformLock
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.LayoutAuditReport
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.TimeSource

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
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        assertEquals(listOf("Step 1"), dispatchedSteps)
        dispatchedSteps.clear()

        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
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

    @Test
    fun testPlatformLockMutualExclusionAndExceptionRelease() = runTest {
        // Arrange
        val lock = PlatformLock()
        var sharedCounter = 0

        // Act
        withContext(Dispatchers.Default) {
            (1..8).map {
                async {
                    repeat(500) {
                        lock.withLock {
                            sharedCounter++
                        }
                    }
                }
            }.awaitAll()
        }

        // Assert
        assertEquals(4000, sharedCounter)

        // Sad path: exception inside lock rolls back mutation and releases lock
        var commitCount = 0
        var persistedValue = 10
        assertFailsWith<IllegalStateException> {
            lock.withLock {
                throw IllegalStateException("Expected test failure")
            }
        }
        assertEquals(0, commitCount)
        assertEquals(10, persistedValue)

        val postFailureValue = lock.withLock {
            persistedValue = 42
            commitCount++
            persistedValue
        }
        assertEquals(1, commitCount)
        assertEquals(42, postFailureValue)
    }

    @Test
    fun testInvalidManifestPreservesActivePresetAndEmitsZeroSteps() {
        // Arrange
        val validJson = """{"app_id":"com.example.app","flows":[{"id":"safe_flow","name":"Safe","steps":[{"name":"S1","type":"route","target":"home"}]}]}"""
        FlowDebuggerController.setTargetAppId("com.example.app")
        assertTrue(FlowDebuggerController.loadManifestJson(validJson))
        FlowDebuggerController.updateScenarioState(scenarioId = "active_scene")

        var dispatchedCount = 0
        FlowDebuggerController.setOnStepDispatchedListener { dispatchedCount++ }

        // Act: malformed JSON and mismatched app_id must fail cleanly without mutating state
        val malformedAccepted = FlowDebuggerController.loadManifestJson("{not-json")
        val mismatchedAccepted = FlowDebuggerController.loadManifestJson(
            """{"app_id":"com.evil.other","flows":[{"id":"bad","name":"Bad","steps":[]}]}"""
        )

        // Assert
        assertFalse(malformedAccepted)
        assertFalse(mismatchedAccepted)
        assertEquals(0, dispatchedCount)
        assertEquals("safe_flow", FlowDebuggerController.activePreset.value.id)
        assertEquals("active_scene", FlowDebuggerController.activeScenario.value)
    }

    @Test
    fun testShouldAutoReloadFileBoundaryCases() {
        // Arrange
        val path = "/data/local/tmp/flows.json"
        FlowDebuggerController.recordHotReloadFile(path, 1_000L)
        val boundaryCases = listOf(
            Triple(-1L, 0L, false),
            Triple(0L, 0L, false),
            Triple(999L, 0L, false),
            Triple(1_000L, 0L, false),
            Triple(1_001L, 1_001L, false),
            Triple(1_001L, 0L, true)
        )

        // Act & Assert
        for ((modifiedMs, rejectedMs, expected) in boundaryCases) {
            assertEquals(
                expected,
                FlowDebuggerController.shouldAutoReloadFile(path, modifiedMs, rejectedMs),
                "Expected shouldAutoReloadFile($modifiedMs, $rejectedMs) == $expected"
            )
        }
    }

    @Test
    fun testApplyInitialManifestIfUnmodifiedRespectsEpochsAndExplicitOverrides() {
        val initialEpoch = FlowDebuggerController.snapshotManifestEpoch()
        val bundledManifest = FlowManifest(
            version = 1,
            flows = listOf(FlowDefinition(id = "bundled_flow", name = "Bundled Flow", steps = emptyList()))
        )
        assertTrue(FlowDebuggerController.applyInitialManifestIfUnmodified(bundledManifest, initialEpoch))
        assertEquals("bundled_flow", FlowDebuggerController.activePreset.value.id)

        val postInitEpoch = FlowDebuggerController.snapshotManifestEpoch()
        assertTrue(postInitEpoch.version > initialEpoch.version)
        assertFalse(postInitEpoch.hasExplicitOverride)

        // Stale epoch is rejected even when no explicit override was recorded
        val staleManifest = FlowManifest(
            version = 1,
            flows = listOf(FlowDefinition(id = "stale_flow", name = "Stale Flow", steps = emptyList()))
        )
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, initialEpoch))
        assertEquals("bundled_flow", FlowDebuggerController.activePreset.value.id)

        // Explicit overrides (loadManifestJson, loadPreset, recordInlineHotReload, recordHotReloadFile) invalidate epoch
        val overrideJson = """{"flows":[{"id":"json_override","name":"JSON Override","steps":[]}]}"""
        assertTrue(FlowDebuggerController.loadManifestJson(overrideJson))
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, postInitEpoch))
        assertEquals("json_override", FlowDebuggerController.activePreset.value.id)

        val epochAfterJson = FlowDebuggerController.snapshotManifestEpoch()
        assertTrue(epochAfterJson.hasExplicitOverride)
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, epochAfterJson))

        FlowDebuggerController.resetForTesting()
        val epochAfterReset = FlowDebuggerController.snapshotManifestEpoch()
        assertTrue(epochAfterReset.version > epochAfterJson.version)
        assertFalse(epochAfterReset.hasExplicitOverride)
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, epochAfterJson))

        val manualPreset = FlowDefinition(id = "manual_preset", name = "Manual", steps = emptyList())
        FlowDebuggerController.loadPreset(manualPreset, autoExecuteFirstStep = false)
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, epochAfterReset))
        assertEquals("manual_preset", FlowDebuggerController.activePreset.value.id)

        FlowDebuggerController.resetForTesting()
        val epochBeforeHotReload = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.recordInlineHotReload()
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, epochBeforeHotReload))

        FlowDebuggerController.resetForTesting()
        val epochBeforeFileReload = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.recordHotReloadFile("/data/local/tmp/flows.json", 1234L)
        assertFalse(FlowDebuggerController.applyInitialManifestIfUnmodified(staleManifest, epochBeforeFileReload))
    }

    @Test
    fun testClearScenarioStateInternalAndReentrantSafeStepListener() {
        FlowDebuggerController.updateScenarioState(
            scenarioId = "checkout_promo",
            toggles = mapOf("vip" to true),
            extras = mapOf("tier" to "gold")
        )
        assertTrue(FlowDebuggerController.clearScenarioStateInternal())
        assertNull(FlowDebuggerController.activeScenario.value)
        assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())
        assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())
        assertFalse(FlowDebuggerController.clearScenarioStateInternal())

        // Verify listener callbacks run strictly outside manifestLock (safe against NSLock reentrancy)
        var listenerInvoked = false
        FlowDebuggerController.setOnStepDispatchedListener {
            listenerInvoked = true
            FlowDebuggerController.pause()
        }
        val preset = FlowDefinition(
            id = "reentrant_check",
            name = "Reentrant Check",
            steps = listOf(FlowStep(name = "Step 1", type = StepType.ROUTE, target = "home"))
        )
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = true)
        assertTrue(listenerInvoked)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)

        // applyManifest clears scenario state without holding manifestLock across broadcast
        FlowDebuggerController.updateScenarioState(scenarioId = "before_manifest")
        FlowDebuggerController.applyManifest(FlowManifest(version = 1, flows = listOf(preset)))
        assertNull(FlowDebuggerController.activeScenario.value)
    }

    @Test
    fun testConcurrentControllerManifestAndPlaybackMutationsRemainConsistent() = runTest {
        val manifestA = """{"flows":[{"id":"flow_a","name":"Flow A","steps":[{"name":"S1","type":"route","target":"a/1"}]}]}"""
        val manifestB = FlowManifest(
            version = 1,
            flows = listOf(
                FlowDefinition(
                    id = "flow_b",
                    name = "Flow B",
                    steps = listOf(FlowStep(name = "S2", type = StepType.ROUTE, target = "b/2"))
                )
            )
        )
        val presetC = FlowDefinition(id = "flow_c", name = "Flow C", steps = emptyList())

        withContext(Dispatchers.Default) {
            (1..6).map { worker ->
                async {
                    repeat(40) { iter ->
                        val epoch = FlowDebuggerController.snapshotManifestEpoch()
                        when ((worker + iter) % 5) {
                            0 -> FlowDebuggerController.loadManifestJson(manifestA)
                            1 -> FlowDebuggerController.applyInitialManifestIfUnmodified(manifestB, epoch)
                            2 -> FlowDebuggerController.loadPreset(presetC, autoExecuteFirstStep = false)
                            3 -> FlowDebuggerController.updateScenarioState(scenarioId = "s_$worker")
                            else -> FlowDebuggerController.clearScenarioState()
                        }
                    }
                }
            }.awaitAll()
        }

        assertNull(FlowDebuggerController.lastError.value)
        assertTrue(FlowDebuggerController.allPresets.value.isNotEmpty())
        assertTrue(FlowDebuggerController.snapshotManifestEpoch().version > 0L)
    }

    @Test
    fun `concurrent stepping and preset replacement keep current step index within active preset bounds`() =
        runTest {
            val largeSteps = (0 until 10).map { idx ->
                FlowStep(name = "large_$idx", type = StepType.BROADCAST, target = "")
            }
            val largePreset = FlowDefinition(id = "large", name = "Large", steps = largeSteps)
            val smallPreset = FlowDefinition(
                id = "small",
                name = "Small",
                steps = listOf(FlowStep(name = "small_0", type = StepType.BROADCAST, target = ""))
            )
            val smallManifest = FlowManifest(version = 1, flows = listOf(smallPreset))

            val lock = PlatformLock()
            val dispatched = mutableListOf<String>()
            FlowDebuggerController.setOnStepDispatchedListener { step ->
                lock.withLock { dispatched.add(step.name) }
            }

            repeat(80) { round ->
                FlowDebuggerController.loadPreset(largePreset, autoExecuteFirstStep = false)
                FlowDebuggerController.jumpToStep(5)
                val barrier = CompletableDeferred<Unit>()

                withContext(Dispatchers.Default) {
                    val jobs = listOf(
                        async {
                            barrier.await()
                            if (round % 2 == 0) {
                                FlowDebuggerController.loadPreset(smallPreset, autoExecuteFirstStep = false)
                            } else {
                                FlowDebuggerController.applyManifest(smallManifest)
                            }
                        },
                        async {
                            barrier.await()
                            FlowDebuggerController.stepNext()
                        },
                        async {
                            barrier.await()
                            FlowDebuggerController.stepPrevious()
                        },
                        async {
                            barrier.await()
                            FlowDebuggerController.jumpToStep(8)
                        }
                    )
                    barrier.complete(Unit)
                    jobs.awaitAll()
                }

                assertNull(FlowDebuggerController.lastError.value)
                assertEquals("small", FlowDebuggerController.activePreset.value.id)
                val steps = FlowDebuggerController.activePreset.value.steps
                assertTrue(FlowDebuggerController.currentStepIndex.value in steps.indices)

                lock.withLock { dispatched.clear() }
                FlowDebuggerController.stepPrevious()
                FlowDebuggerController.jumpToStep(8)
                FlowDebuggerController.stepNext()
                assertTrue(FlowDebuggerController.currentStepIndex.value in steps.indices)
                val postReplaceDispatched = lock.withLock { dispatched.toList() }
                assertFalse(postReplaceDispatched.any { it.startsWith("large_") })
            }
        }

    @Test
    fun `manifest replacement and preset load during playback stop loop and clear scenario state`() =
        runTest(testDispatcher) {
            FlowDebuggerController.playbackDispatcherOverride = testDispatcher
            val steps = (0..2).map { idx ->
                FlowStep(name = "Step $idx", type = StepType.ROUTE, target = "screen/$idx", delaySec = 1)
            }
            val initialPreset = FlowDefinition(id = "playing_flow", name = "Playing Flow", steps = steps)
            val replacementPreset = FlowDefinition(
                id = "replacement_flow",
                name = "Replacement Flow",
                steps = listOf(FlowStep(name = "Replaced 0", type = StepType.ROUTE, target = "replaced/0"))
            )
            val replacementManifest = FlowManifest(version = 1, flows = listOf(replacementPreset))

            val dispatched = mutableListOf<String>()
            FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }

            FlowDebuggerController.loadPreset(initialPreset, autoExecuteFirstStep = false)
            FlowDebuggerController.updateScenarioState(
                scenarioId = "checkout",
                toggles = mapOf("vip" to true),
                extras = mapOf("tier" to "gold")
            )
            FlowDebuggerController.play()
            testDispatcher.scheduler.runCurrent()
            assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)
            assertTrue(FlowDebuggerController.isEngaged.value)

            dispatched.clear()
            FlowDebuggerController.applyManifest(replacementManifest)
            assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
            assertFalse(FlowDebuggerController.isEngaged.value)
            assertNull(FlowDebuggerController.activeScenario.value)
            assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())
            assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())
            assertEquals("replacement_flow", FlowDebuggerController.activePreset.value.id)

            testDispatcher.scheduler.advanceTimeBy(5_000L)
            testDispatcher.scheduler.runCurrent()
            assertTrue(dispatched.isEmpty())

            FlowDebuggerController.loadPreset(initialPreset, autoExecuteFirstStep = false)
            FlowDebuggerController.play()
            testDispatcher.scheduler.runCurrent()
            assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)
            assertTrue(FlowDebuggerController.isEngaged.value)

            dispatched.clear()
            FlowDebuggerController.loadPreset(replacementPreset, autoExecuteFirstStep = false)
            assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
            assertFalse(FlowDebuggerController.isEngaged.value)

            testDispatcher.scheduler.advanceTimeBy(5_000L)
            testDispatcher.scheduler.runCurrent()
            assertTrue(dispatched.isEmpty())
        }

    @Test
    fun `pausing or replacing manifest during active countdown cancels pending countdown updates`() =
        runTest(testDispatcher) {
            FlowDebuggerController.playbackDispatcherOverride = testDispatcher
            val preset = FlowDefinition(
                id = "countdown_flow",
                name = "Countdown Flow",
                steps = listOf(FlowStep(name = "Step 0", type = StepType.ROUTE, target = "s0", delaySec = 5))
            )
            val replacementManifest = FlowManifest(
                version = 1,
                flows = listOf(
                    FlowDefinition(
                        id = "next_flow",
                        name = "Next Flow",
                        steps = listOf(FlowStep(name = "Next 0", type = StepType.ROUTE, target = "n0", delaySec = 5))
                    )
                )
            )

            FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
            FlowDebuggerController.play()
            testDispatcher.scheduler.advanceTimeBy(100L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(5, FlowDebuggerController.remainingCountdown.value)

            FlowDebuggerController.pause()
            assertEquals(0, FlowDebuggerController.remainingCountdown.value)
            testDispatcher.scheduler.advanceTimeBy(1_100L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(0, FlowDebuggerController.remainingCountdown.value)

            FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = false)
            FlowDebuggerController.play()
            testDispatcher.scheduler.advanceTimeBy(100L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(5, FlowDebuggerController.remainingCountdown.value)

            FlowDebuggerController.applyManifest(replacementManifest)
            assertEquals(0, FlowDebuggerController.remainingCountdown.value)
            testDispatcher.scheduler.advanceTimeBy(1_100L)
            testDispatcher.scheduler.runCurrent()
            assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        }

    @Test
    fun `concurrent play against stop pause and preset load never leaves orphan playback loop or engaged state`() =
        runTest(testDispatcher) {
            FlowDebuggerController.playbackDispatcherOverride = testDispatcher
            val largePreset = FlowDefinition(
                id = "large",
                name = "Large",
                steps = (0..2).map { idx ->
                    FlowStep(name = "large_$idx", type = StepType.BROADCAST, target = "", delaySec = 1)
                }
            )
            val smallPreset = FlowDefinition(
                id = "small",
                name = "Small",
                steps = listOf(FlowStep(name = "small_0", type = StepType.BROADCAST, target = "", delaySec = 1))
            )
            val lock = PlatformLock()
            val dispatched = mutableListOf<String>()
            FlowDebuggerController.setOnStepDispatchedListener { step ->
                lock.withLock { dispatched.add(step.name) }
            }

            repeat(120) { round ->
                FlowDebuggerController.loadPreset(largePreset, autoExecuteFirstStep = false)
                val barrier = CompletableDeferred<Unit>()
                withContext(Dispatchers.Default) {
                    val jobs = listOf(
                        async {
                            barrier.await()
                            FlowDebuggerController.play()
                        },
                        async {
                            barrier.await()
                            when (round % 3) {
                                0 -> FlowDebuggerController.stop()
                                1 -> FlowDebuggerController.pause()
                                else -> FlowDebuggerController.loadPreset(smallPreset, autoExecuteFirstStep = false)
                            }
                        }
                    )
                    barrier.complete(Unit)
                    jobs.awaitAll()
                }

                val postState = FlowDebuggerController.playbackState.value
                if (postState != PlaybackState.PLAYING) {
                    assertFalse(FlowDebuggerController.isEngaged.value)
                    lock.withLock { dispatched.clear() }
                    testDispatcher.scheduler.advanceTimeBy(5_000L)
                    testDispatcher.scheduler.runCurrent()
                    assertTrue(lock.withLock { dispatched.isEmpty() })
                    assertEquals(postState, FlowDebuggerController.playbackState.value)
                    assertFalse(FlowDebuggerController.isEngaged.value)
                } else {
                    assertTrue(FlowDebuggerController.isEngaged.value)
                    FlowDebuggerController.stop()
                    testDispatcher.scheduler.advanceTimeBy(5_000L)
                    testDispatcher.scheduler.runCurrent()
                    assertFalse(FlowDebuggerController.isEngaged.value)
                }
            }
        }

    @Test
    fun `loadExternalManifestJson enforces explicit appId when required and preserves fallback when optional`() {
        val noAppIdJson = """{"flows":[{"id":"ext_no_id","name":"No Id","steps":[]}]}"""
        val otherAppJson = """{"app_id":"com.other.app","flows":[{"id":"ext_other","name":"Other","steps":[]}]}"""
        val matchingAppJson = """{"app_id":"com.example.app","flows":[{"id":"ext_ok","name":"Match","steps":[]}]}"""
        val emptyFlowsJson = """{"app_id":"com.example.app","flows":[]}"""

        FlowDebuggerController.setTargetAppId(null)
        assertFalse(FlowDebuggerController.loadExternalManifestJson(matchingAppJson, requireExplicitAppId = true))
        FlowDebuggerController.setTargetAppId("")
        assertFalse(FlowDebuggerController.loadExternalManifestJson(matchingAppJson, requireExplicitAppId = true))

        FlowDebuggerController.setTargetAppId("com.example.app")
        assertFalse(FlowDebuggerController.loadExternalManifestJson(noAppIdJson, requireExplicitAppId = true))
        assertFalse(FlowDebuggerController.loadExternalManifestJson(otherAppJson, requireExplicitAppId = true))
        assertFalse(FlowDebuggerController.loadExternalManifestJson("{bad", requireExplicitAppId = true))
        assertFalse(FlowDebuggerController.loadExternalManifestJson(emptyFlowsJson, requireExplicitAppId = true))
        assertEquals("default_empty", FlowDebuggerController.activePreset.value.id)

        FlowDebuggerController.updateScenarioState("sc_1", mapOf("t1" to true), mapOf("e1" to "v1"))
        val beforeEpoch = FlowDebuggerController.snapshotManifestEpoch()
        assertTrue(FlowDebuggerController.loadExternalManifestJson(matchingAppJson, requireExplicitAppId = true))
        val afterEpoch = FlowDebuggerController.snapshotManifestEpoch()
        assertEquals(beforeEpoch.version + 1L, afterEpoch.version)
        assertTrue(afterEpoch.hasExplicitOverride)
        assertEquals("ext_ok", FlowDebuggerController.activePreset.value.id)
        assertNull(FlowDebuggerController.activeScenario.value)
        assertFalse(
            FlowDebuggerController.applyInitialManifestIfUnmodified(
                FlowManifest(flows = listOf(FlowDefinition("init_id", "Init", steps = emptyList()))),
                beforeEpoch
            )
        )

        assertTrue(FlowDebuggerController.loadExternalManifestJson(noAppIdJson, requireExplicitAppId = false))
        assertEquals("ext_no_id", FlowDebuggerController.activePreset.value.id)
        assertFalse(FlowDebuggerController.loadExternalManifestJson(otherAppJson, requireExplicitAppId = false))
        assertTrue(FlowDebuggerController.loadManifestJson("""{unknown_key: 1, flows: [{id: "len_id", name: "Len", steps: []}]}"""))
        assertEquals("len_id", FlowDebuggerController.activePreset.value.id)
    }

    @Test
    fun `resetForTesting hot reload boundaries and overlay toggles enforce edge semantics`() = runTest(testDispatcher) {
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        val steps = listOf(
            FlowStep("S0", StepType.ROUTE, "r0", delaySec = 2),
            FlowStep("S1", StepType.ROUTE, "r1", delaySec = 2)
        )
        FlowDebuggerController.loadPreset(FlowDefinition("p1", "P1", steps = steps), autoExecuteFirstStep = false)
        FlowDebuggerController.jumpToStep(1)
        FlowDebuggerController.setDelaySeconds(9)
        FlowDebuggerController.setTouchTargetOverlayEnabled(true, 44)
        FlowDebuggerController.setLayoutBoundsEnabled(true)
        FlowDebuggerController.updateActiveScreen("Checkout")
        FlowDebuggerController.updateLastAuditReport(
            LayoutAuditReport("Checkout", 2f, 400, 800, 48, 0, 1, 1)
        )
        FlowDebuggerController.recordHotReloadFile("/tmp/a.json", 123L)
        FlowDebuggerController.open()
        FlowDebuggerController.play()
        assertNotNull(FlowDebuggerController.playbackDispatcherOverride)
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(9, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.resetForTesting()
        assertNull(FlowDebuggerController.playbackDispatcherOverride)
        testDispatcher.scheduler.advanceTimeBy(5_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        assertEquals(-1L, FlowDebuggerController.lastHotReloadModifiedMs)
        assertNull(FlowDebuggerController.lastAuditReport.value)
        assertEquals("Unknown", FlowDebuggerController.activeScreenName.value)
        assertEquals(48, FlowDebuggerController.minTouchTargetDp.value)
        assertTrue(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 123L, -1L))

        val epochPre = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.recordHotReloadFile("/tmp/a.json", 100L)
        assertEquals(epochPre.version + 1L, FlowDebuggerController.snapshotManifestEpoch().version)
        FlowDebuggerController.recordHotReloadFile("/tmp/b.json", 200L)
        assertTrue(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 150L, -1L))
        assertFalse(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 100L, -1L))
        assertFalse(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 0L, -1L))
        assertTrue(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 101L, -1L))
        assertFalse(FlowDebuggerController.shouldAutoReloadFile("/tmp/a.json", 101L, 101L))
        FlowDebuggerController.resetForTesting()
        assertTrue(FlowDebuggerController.shouldAutoReloadFile("/tmp/c.json", 1L, -1L))
        val inlinePre = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.recordInlineHotReload()
        assertEquals(inlinePre.version + 1L, FlowDebuggerController.snapshotManifestEpoch().version)
        FlowDebuggerController.recordHotReloadFile("/tmp/a.json", 0L)
        assertFalse(FlowDebuggerController.shouldAutoReloadFile("/tmp/b.json", 10L, -1L))
        FlowDebuggerController.recordHotReloadFile("/tmp/a.json", 100L)
        assertFalse(FlowDebuggerController.shouldAutoReloadFile("/tmp/c.json", 100L, -1L))
        assertTrue(FlowDebuggerController.shouldAutoReloadFile("/tmp/c.json", 101L, -1L))

        FlowDebuggerController.setMinTouchTargetDp(0)
        FlowDebuggerController.setMinTouchTargetDp(-5)
        assertEquals(48, FlowDebuggerController.minTouchTargetDp.value)
        FlowDebuggerController.setTouchTargetOverlayEnabled(true, 0)
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        assertEquals(48, FlowDebuggerController.minTouchTargetDp.value)
        FlowDebuggerController.setTouchTargetOverlayEnabled(true, 36)
        assertEquals(36, FlowDebuggerController.minTouchTargetDp.value)
        FlowDebuggerController.toggleTouchTargetOverlay()
        assertFalse(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        FlowDebuggerController.toggleLayoutBounds()
        assertTrue(FlowDebuggerController.isLayoutBoundsEnabled.value)
        FlowDebuggerController.toggle()
        assertTrue(FlowDebuggerController.isOpen.value)
        FlowDebuggerController.toggle()
        assertFalse(FlowDebuggerController.isOpen.value)
    }

    @Test
    fun `playback countdown clamping boundary stepping and auditLayout errors behave deterministically`() = runTest(testDispatcher) {
        FlowDebuggerController.playbackDispatcherOverride = testDispatcher
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }
        val twoSteps = listOf(
            FlowStep("First", StepType.ACTIVITY, "com.example.CheckoutActivity", delaySec = 5),
            FlowStep("Second", StepType.ROUTE, "done", delaySec = 2)
        )
        FlowDebuggerController.play()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        val loadPre = FlowDebuggerController.snapshotManifestEpoch()
        FlowDebuggerController.loadPreset(FlowDefinition("p2", "P2", steps = twoSteps), autoExecuteFirstStep = false)
        assertEquals(loadPre.version + 1L, FlowDebuggerController.snapshotManifestEpoch().version)
        FlowDebuggerController.play()
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals("CheckoutActivity", FlowDebuggerController.activeScreenName.value)
        assertEquals(5, FlowDebuggerController.remainingCountdown.value)
        FlowDebuggerController.setDelaySeconds(2)
        assertEquals(2, FlowDebuggerController.remainingCountdown.value)
        FlowDebuggerController.setDelaySeconds(2)
        assertEquals(2, FlowDebuggerController.remainingCountdown.value)
        FlowDebuggerController.setDelaySeconds(1)
        assertEquals(1, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.stepPrevious()
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.jumpToStep(-1)
        FlowDebuggerController.jumpToStep(2)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        FlowDebuggerController.jumpToStep(1)
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        FlowDebuggerController.stepPrevious()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        FlowDebuggerController.resetDelayToDefault()

        // Playing interrupted by stop/stepNext/jumpToStep/loadPreset cancels loop job cleanly
        FlowDebuggerController.play()
        FlowDebuggerController.stop()
        FlowDebuggerController.play()
        FlowDebuggerController.stepNext()
        FlowDebuggerController.play()
        FlowDebuggerController.jumpToStep(0)
        FlowDebuggerController.play()
        FlowDebuggerController.loadPreset(FlowDefinition("p2b", "P2B", steps = twoSteps), autoExecuteFirstStep = false)
        dispatched.clear()
        testDispatcher.scheduler.advanceTimeBy(6_000L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(dispatched.isEmpty())

        FlowDebuggerController.updateActiveScreen("KeepScreen")
        FlowDebuggerController.dispatchStep(FlowStep("BlankTarget", StepType.ACTIVITY, "   "))
        assertEquals("KeepScreen", FlowDebuggerController.activeScreenName.value)

        val loopSteps = listOf(
            FlowStep("L0", StepType.ROUTE, "s0", delaySec = 2),
            FlowStep("L1", StepType.ROUTE, "s1", delaySec = 2)
        )
        dispatched.clear()
        FlowDebuggerController.loadPreset(FlowDefinition("loop", "Loop", steps = loopSteps), autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(2, FlowDebuggerController.remainingCountdown.value)
        FlowDebuggerController.pause()
        dispatched.clear()
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(dispatched.isEmpty())
        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, FlowDebuggerController.remainingCountdown.value)
        testDispatcher.scheduler.advanceTimeBy(1_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("L1"), dispatched)
        testDispatcher.scheduler.advanceTimeBy(2_100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        assertFalse(FlowDebuggerController.isEngaged.value)
        assertEquals(listOf("L1"), dispatched)

        val single = FlowDefinition("one", "One", steps = listOf(FlowStep("Only", StepType.ROUTE, "only")))
        FlowDebuggerController.loadPreset(single, autoExecuteFirstStep = true)
        FlowDebuggerController.stepNext()
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        dispatched.clear()
        FlowDebuggerController.loadPreset(FlowDefinition("p2r", "P2R", steps = twoSteps), autoExecuteFirstStep = false)
        FlowDebuggerController.stepNext()
        FlowDebuggerController.stepNext()
        FlowDebuggerController.stepNext()
        assertEquals(PlaybackState.COMPLETED, FlowDebuggerController.playbackState.value)
        dispatched.clear()
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("First"), dispatched)

        FlowDebuggerController.stop()
        FlowDebuggerController.clearError()
        var cancelDispatched = 0
        val cancelCollectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            FlowDebuggerController.dispatchedSteps.collect { cancelDispatched++ }
        }
        FlowDebuggerController.setOnStepDispatchedListener { throw CancellationException("abort") }
        assertFailsWith<CancellationException> {
            FlowDebuggerController.dispatchStep(FlowStep("Cancel", StepType.ROUTE, "cancel"))
        }
        cancelCollectJob.cancel()
        assertEquals(0, cancelDispatched)
        assertNull(FlowDebuggerController.lastError.value)

        FlowDebuggerController.auditLayout(0)
        assertEquals(48, FlowDebuggerController.minTouchTargetDp.value)
        FlowDebuggerController.auditLayout(32)
        assertEquals(32, FlowDebuggerController.minTouchTargetDp.value)
        assertNotNull(FlowDebuggerController.lastError.value)
    }

    @Test
    fun `manifest parsing accepts lenient syntax and unknown keys while rejecting zero-timestamp reload`() {
        assertTrue(
            FlowDebuggerController.loadManifestJson(
                """{"unknownKey":123,"flows":[{"id":"p_unknown","name":"Unknown","steps":[]}]}"""
            )
        )
        assertEquals(listOf("p_unknown"), FlowDebuggerController.allPresets.value.map { it.id })

        assertTrue(
            FlowDebuggerController.loadManifestJson(
                """{flows:[{id:"p_lenient",name:"Lenient",steps:[]}]}"""
            )
        )
        assertEquals(listOf("p_lenient"), FlowDebuggerController.allPresets.value.map { it.id })

        assertFalse(
            FlowDebuggerController.shouldAutoReloadFile(
                canonicalPath = "/tmp/a.json",
                modifiedMs = 0L,
                rejectedModifiedMs = 99L
            )
        )
    }

    @Test
    fun `resetForTesting clears step index overlay toggle target app id and cancels active playback`() {
        val steps = listOf(
            FlowStep("S0", StepType.ROUTE, "r0", delaySec = 3),
            FlowStep("S1", StepType.ROUTE, "r1", delaySec = 3)
        )
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }
        FlowDebuggerController.loadPreset(FlowDefinition("p_rst", "Reset", steps = steps), autoExecuteFirstStep = false)
        FlowDebuggerController.jumpToStep(1)
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)

        FlowDebuggerController.setTouchTargetOverlayEnabled(true)
        assertTrue(FlowDebuggerController.isTouchTargetOverlayEnabled.value)

        FlowDebuggerController.setTargetAppId("com.example.reset")
        assertEquals("com.example.reset", FlowDebuggerController.targetAppId.value)

        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(3, FlowDebuggerController.remainingCountdown.value)

        dispatched.clear()
        FlowDebuggerController.resetForTesting()
        testDispatcher.scheduler.advanceTimeBy(10_000L)
        testDispatcher.scheduler.runCurrent()

        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertFalse(FlowDebuggerController.isTouchTargetOverlayEnabled.value)
        assertNull(FlowDebuggerController.targetAppId.value)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        assertTrue(dispatched.isEmpty())
    }

    @Test
    fun `playback transitions reset countdown and enforce step index boundaries and error message propagation`() {
        assertTrue(FlowDebuggerController.auditLayout().startsWith("{"))

        val steps = listOf(
            FlowStep("Zero", StepType.ROUTE, "r0", delaySec = 4),
            FlowStep("One", StepType.ROUTE, "r1", delaySec = 4)
        )
        val altPreset = FlowDefinition("alt", "Alt", steps = listOf(FlowStep("Alt0", StepType.ROUTE, "a0", delaySec = 2)))
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }

        FlowDebuggerController.loadPreset(FlowDefinition("p_cnt", "Count", steps = steps), autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(FlowDebuggerController.remainingCountdown.value > 0)
        FlowDebuggerController.loadPreset(altPreset, autoExecuteFirstStep = false)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.loadPreset(FlowDefinition("p_cnt2", "Count2", steps = steps), autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(FlowDebuggerController.remainingCountdown.value > 0)
        FlowDebuggerController.stop()
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(FlowDebuggerController.remainingCountdown.value > 0)
        FlowDebuggerController.stepNext()
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.play()
        testDispatcher.scheduler.advanceTimeBy(100L)
        testDispatcher.scheduler.runCurrent()
        assertTrue(FlowDebuggerController.remainingCountdown.value > 0)
        FlowDebuggerController.jumpToStep(0)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)

        dispatched.clear()
        FlowDebuggerController.jumpToStep(1)
        assertEquals(listOf("One"), dispatched)
        FlowDebuggerController.stepPrevious()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("One", "Zero"), dispatched)

        dispatched.clear()
        FlowDebuggerController.jumpToStep(0)
        assertEquals(listOf("Zero"), dispatched)
        FlowDebuggerController.jumpToStep(steps.size)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Zero"), dispatched)

        FlowDebuggerController.setOnStepDispatchedListener { throw RuntimeException("step boom") }
        FlowDebuggerController.stepNext()
        assertEquals("step boom", FlowDebuggerController.lastError.value)
    }

    @Test
    fun `stale playback countdown does not overwrite remainingCountdown after pause or reset`() = runTest(testDispatcher) {
        val steps = listOf(
            FlowStep("Zero", StepType.ROUTE, "r0", delaySec = 3),
            FlowStep("One", StepType.ROUTE, "r1", delaySec = 3)
        )
        FlowDebuggerController.loadPreset(FlowDefinition("p_race", "Race", steps = steps), autoExecuteFirstStep = false)
        FlowDebuggerController.play()
        testDispatcher.scheduler.runCurrent()
        assertEquals(3, FlowDebuggerController.remainingCountdown.value)

        FlowDebuggerController.pause()
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        testDispatcher.scheduler.advanceTimeBy(5_000L)
        testDispatcher.scheduler.runCurrent()
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
    }

    @Test
    fun `manifest validation checks target app id and empty flow lists`() {
        FlowDebuggerController.setTargetAppId("com.example.host")
        val blankFlows = """{"version":1,"app_id":"com.example.host","flows":[]}"""
        assertFalse(FlowDebuggerController.loadManifestJson(blankFlows))

        val mismatched = """{"version":1,"app_id":"com.other.app","flows":[{"id":"f1","name":"F1","steps":[]}]}"""
        assertFalse(FlowDebuggerController.loadManifestJson(mismatched, validateAppId = true))
        assertTrue(FlowDebuggerController.loadManifestJson(mismatched, validateAppId = false))

        val blankAppId = """{"version":1,"app_id":"","flows":[{"id":"f2","name":"F2","steps":[]}]}"""
        assertTrue(FlowDebuggerController.loadManifestJson(blankAppId, validateAppId = true))
    }

    @Test
    fun `dispatchStep releases controller locks before UI callback preventing cross-thread deadlock and emits Navigation telemetry`() = runTest {
        TelemetryRingBuffer.clear()
        val enteredDispatch = CompletableDeferred<Unit>()
        val uiThreadMutated = CompletableDeferred<Unit>()
        var mutatedWhileInCallback = false

        FlowDebuggerController.setOnStepDispatchedListener {
            enteredDispatch.complete(Unit)
            val startMark = TimeSource.Monotonic.markNow()
            while (!uiThreadMutated.isCompleted && startMark.elapsedNow().inWholeMilliseconds < 1_000L) {
                // Wait for simulated UI thread mutations to complete while callback is still active
            }
            mutatedWhileInCallback = uiThreadMutated.isCompleted
        }

        withContext(Dispatchers.Default) {
            withTimeout(2_000L) {
                val bgJob = async {
                    FlowDebuggerController.dispatchStep(
                        FlowStep(name = "RoutePay", type = StepType.ROUTE, target = "/checkout/pay")
                    )
                }
                enteredDispatch.await()
                FlowDebuggerController.toggle()
                FlowDebuggerController.updateScenarioState(scenarioId = "no_deadlock")
                FlowDebuggerController.clearScenarioState()
                uiThreadMutated.complete(Unit)
                bgJob.await()
            }
        }
        assertTrue(mutatedWhileInCallback, "Expected UI-thread mutations to finish while dispatchStep callback was active")

        FlowDebuggerController.setOnStepDispatchedListener(null)
        FlowDebuggerController.dispatchStep(
            FlowStep(name = "OpenCart", type = StepType.ACTIVITY, target = "com.example.CartActivity")
        )
        assertEquals("CartActivity", FlowDebuggerController.activeScreenName.value)

        val navNames = TelemetryRingBuffer.query(kind = TelemetryEventKind.Navigation).map { it.name }
        assertTrue("/checkout/pay" in navNames, "Expected ROUTE step to emit Navigation telemetry, got: $navNames")
        assertTrue("CartActivity" in navNames, "Expected ACTIVITY step to emit Navigation telemetry, got: $navNames")
    }
}
