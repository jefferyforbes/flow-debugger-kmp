package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FlowManifestTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.resetForTesting()
    }

    @AfterTest
    fun tearDown() {
        FlowDebuggerController.resetForTesting()
        Dispatchers.resetMain()
    }

    @Test
    fun testSerializationAndDeserialization() {
        val step1 = FlowStep(
            name = "Welcome Screen",
            type = StepType.ACTIVITY,
            target = "com.example.WelcomeActivity",
            extras = mapOf("source" to "notification"),
            delaySec = 2,
            scenarioId = "basket_populated",
            stateToggles = mapOf("coupons_empty" to true)
        )
        val step2 = FlowStep(
            name = "Dashboard Route",
            type = StepType.ROUTE,
            target = "dashboard/home",
            delaySec = 3
        )
        val flow = FlowDefinition(
            id = "onboarding",
            name = "Onboarding Journey",
            description = "Initial onboarding tutorial",
            steps = listOf(step1, step2)
        )
        val manifest = FlowManifest(
            version = 1,
            appId = "com.example.app",
            flows = listOf(flow)
        )

        val jsonString = json.encodeToString(manifest)
        val parsed = json.decodeFromString<FlowManifest>(jsonString)

        assertEquals(1, parsed.version)
        assertEquals("com.example.app", parsed.appId)
        assertEquals(1, parsed.flows.size)
        assertEquals("onboarding", parsed.flows[0].id)
        assertEquals(2, parsed.flows[0].steps.size)
        assertEquals(StepType.ROUTE, parsed.flows[0].steps[1].type)
        assertEquals("basket_populated", parsed.flows[0].steps[0].scenarioId)
        assertEquals(true, parsed.flows[0].steps[0].stateToggles["coupons_empty"])
        assertEquals(null, parsed.flows[0].steps[1].scenarioId)
        assertTrue(parsed.flows[0].steps[1].stateToggles.isEmpty())
    }

    @Test
    fun testControllerStateTransitions() {
        assertFalse(FlowDebuggerController.isOpen.value)
        FlowDebuggerController.open()
        assertTrue(FlowDebuggerController.isOpen.value)
        FlowDebuggerController.close()
        assertFalse(FlowDebuggerController.isOpen.value)

        val dispatched = mutableListOf<FlowStep>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it) }

        val flow = FlowDefinition(
            id = "test_flow",
            name = "Test Flow",
            steps = listOf(
                FlowStep(name = "Step 1", target = "Screen1"),
                FlowStep(name = "Step 2", target = "Screen2")
            )
        )
        FlowDebuggerController.loadPreset(flow)
        assertEquals("test_flow", FlowDebuggerController.activePreset.value.id)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Step 1"), dispatched.map { it.name })

        FlowDebuggerController.stepNext()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Step 1", "Step 2"), dispatched.map { it.name })

        FlowDebuggerController.stepPrevious()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Step 1", "Step 2", "Step 1"), dispatched.map { it.name })
    }

    @Test
    fun testLoadManifestJsonSelectsFirstPresetInIdleState() {
        val manifest = FlowManifest(
            version = 1,
            appId = "com.jefferyforbes.relay",
            flows = listOf(
                FlowDefinition(
                    id = "journey_1",
                    name = "Journey 1",
                    steps = listOf(
                        FlowStep(name = "Step A", target = "onboarding"),
                        FlowStep(name = "Step B", target = "voice")
                    )
                ),
                FlowDefinition(
                    id = "journey_2",
                    name = "Journey 2",
                    steps = listOf(
                        FlowStep(name = "Step C", target = "task_list")
                    )
                )
            )
        )
        FlowDebuggerController.loadManifestJson(json.encodeToString(manifest))
        assertEquals(2, FlowDebuggerController.allPresets.value.size)
        assertEquals("journey_1", FlowDebuggerController.activePreset.value.id)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        // First stepNext() from IDLE executes Step 0 without skipping to index 1
        FlowDebuggerController.stepNext()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)

        // Subsequent stepNext() advances to index 1
        FlowDebuggerController.stepNext()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
    }

    @Test
    fun testEmptyPresetGuardsPlayAndStepping() {
        // Default preset has 0 steps
        assertTrue(FlowDebuggerController.activePreset.value.steps.isEmpty())
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        FlowDebuggerController.play()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        FlowDebuggerController.stepNext()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)

        FlowDebuggerController.stepPrevious()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
    }

    @Test
    fun testResumingPlayFromPausedAtStepZeroDoesNotDoubleDispatchStepZero() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)

        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { step ->
            dispatched.add(step.name)
        }

        val manifest = FlowManifest(
            version = 1,
            appId = "com.example.app",
            flows = listOf(
                FlowDefinition(
                    id = "resume_flow",
                    name = "Resume Flow",
                    steps = listOf(
                        FlowStep(name = "Step 0", target = "screen0", delaySec = 2),
                        FlowStep(name = "Step 1", target = "screen1", delaySec = 2)
                    )
                )
            )
        )
        FlowDebuggerController.loadManifestJson(json.encodeToString(manifest))

        // StepNext from IDLE dispatches Step 0 once and enters PAUSED at index 0
        FlowDebuggerController.stepNext()
        assertEquals(listOf("Step 0"), dispatched)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)

        // Calling play() from PAUSED at index 0 must wait for the countdown before advancing to Step 1
        FlowDebuggerController.play()
        testScheduler.runCurrent()
        assertEquals(listOf("Step 0"), dispatched)

        // Advance 2 seconds -> Step 1 is dispatched
        advanceTimeBy(2000L)
        testScheduler.runCurrent()
        assertEquals(listOf("Step 0", "Step 1"), dispatched)
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
    }

    @Test
    fun testDelayConfigurationAndStepDefaults() {
        val stepWithoutDelay = FlowStep(name = "No Delay Step", target = "home")
        assertEquals(null, stepWithoutDelay.delaySec)

        FlowDebuggerController.resetDelayToDefault()
        assertEquals(3, FlowDebuggerController.delaySeconds.value)

        FlowDebuggerController.setDelaySeconds(5)
        assertEquals(5, FlowDebuggerController.delaySeconds.value)

        // Coerces to at least 1s
        FlowDebuggerController.setDelaySeconds(0)
        assertEquals(1, FlowDebuggerController.delaySeconds.value)

        FlowDebuggerController.setDelaySeconds(-10)
        assertEquals(1, FlowDebuggerController.delaySeconds.value)

        FlowDebuggerController.resetDelayToDefault()
        assertEquals(3, FlowDebuggerController.delaySeconds.value)
    }

    @Test
    fun testStopResetsPlaybackToIdleAndStepZero() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(testDispatcher)

        val flow = FlowDefinition(
            id = "stop_flow",
            name = "Stop Flow",
            steps = listOf(
                FlowStep(name = "Step 0", target = "screen0", delaySec = 2),
                FlowStep(name = "Step 1", target = "screen1", delaySec = 2)
            )
        )
        FlowDebuggerController.loadPreset(flow)
        FlowDebuggerController.stepNext()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)

        FlowDebuggerController.play()
        assertEquals(PlaybackState.PLAYING, FlowDebuggerController.playbackState.value)

        FlowDebuggerController.stop()
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(0, FlowDebuggerController.remainingCountdown.value)
    }

    @Test
    fun testStepTypeAlternativeJsonNames() {
        val jsonPayload = """
            {
                "version": 1,
                "app_id": "com.test.app",
                "flows": [
                    {
                        "id": "alt_types_flow",
                        "name": "Alt Types",
                        "steps": [
                            { "name": "S1", "type": "deep_link", "target": "app://link" },
                            { "name": "S2", "type": "action", "target": "do_action" },
                            { "name": "S3", "type": "scenario", "target": "run_scenario" },
                            { "name": "S4", "type": "state_toggle", "target": "toggle_state" },
                            { "name": "S5", "type": "deep-link", "target": "app://link2" },
                            { "name": "S6", "type": "state-toggle", "target": "toggle2" },
                            { "name": "S7", "type": "ACTION", "target": "do_action2" },
                            { "name": "S8", "type": "DEEPLINK", "target": "app://link3" }
                        ]
                    }
                ]
            }
        """.trimIndent()
        val manifest = json.decodeFromString<FlowManifest>(jsonPayload)
        val steps = manifest.flows.first().steps
        assertEquals(StepType.DEEPLINK, steps[0].type)
        assertEquals(StepType.BROADCAST, steps[1].type)
        assertEquals(StepType.BROADCAST, steps[2].type)
        assertEquals(StepType.BROADCAST, steps[3].type)
        assertEquals(StepType.DEEPLINK, steps[4].type)
        assertEquals(StepType.BROADCAST, steps[5].type)
        assertEquals(StepType.BROADCAST, steps[6].type)
        assertEquals(StepType.DEEPLINK, steps[7].type)
    }

    @Test
    fun testApplyManifestResetsStepDispatchedOnLoadScenarioStateAndGuardsEmptyFlows() {
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }

        val initialPreset = FlowDefinition(
            id = "initial",
            name = "Initial",
            steps = listOf(
                FlowStep(name = "Init 0", target = "i0"),
                FlowStep(name = "Init 1", target = "i1")
            )
        )
        FlowDebuggerController.loadPreset(initialPreset, autoExecuteFirstStep = true)
        FlowDebuggerController.updateScenarioState(
            scenarioId = "old_scenario",
            toggles = mapOf("old_flag" to true),
            extras = mapOf("network" to "offline")
        )
        dispatched.clear()

        val freshManifest = FlowManifest(
            version = 1,
            appId = "com.example.app",
            flows = listOf(
                FlowDefinition(
                    id = "fresh",
                    name = "Fresh",
                    steps = listOf(
                        FlowStep(name = "Fresh 0", target = "f0"),
                        FlowStep(name = "Fresh 1", target = "f1")
                    )
                )
            )
        )
        assertTrue(FlowDebuggerController.loadManifestJson(json.encodeToString(freshManifest)))
        assertNull(FlowDebuggerController.activeScenario.value)
        assertTrue(FlowDebuggerController.stateToggles.value.isEmpty())
        assertTrue(FlowDebuggerController.stateExtras.value.isEmpty())
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)

        // stepDispatchedOnLoad must have been cleared by applyManifest so first stepNext runs Fresh 0
        FlowDebuggerController.stepNext()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Fresh 0"), dispatched)

        // Empty flows manifest does not throw IndexOutOfBoundsException
        FlowDebuggerController.applyManifest(FlowManifest(version = 1, appId = "com.example.app", flows = emptyList()))
        assertEquals("default_empty", FlowDebuggerController.activePreset.value.id)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
    }

    @Test
    fun testLoadPresetWithAutoExecuteTrueAdvancesToStepOneOnStepNext() {
        val dispatched = mutableListOf<String>()
        FlowDebuggerController.setOnStepDispatchedListener { dispatched.add(it.name) }

        val twoStepFlow = FlowDefinition(
            id = "two_steps",
            name = "Two Steps",
            steps = listOf(
                FlowStep(name = "Step 0", target = "s0"),
                FlowStep(name = "Step 1", target = "s1")
            )
        )
        FlowDebuggerController.loadPreset(twoStepFlow, autoExecuteFirstStep = true)
        assertEquals(PlaybackState.IDLE, FlowDebuggerController.playbackState.value)
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
        assertEquals(listOf("Step 0"), dispatched)

        // Even though loadPreset stayed IDLE, stepNext advances to index 1 because step 0 already dispatched
        FlowDebuggerController.stepNext()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)
        assertEquals(PlaybackState.PAUSED, FlowDebuggerController.playbackState.value)
        assertEquals(listOf("Step 0", "Step 1"), dispatched)
    }
}
