package com.jefferyforbes.flowdebugger

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.model.FlowDefinition
import com.jefferyforbes.flowdebugger.model.FlowManifest
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlaybackState
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FlowManifestTest {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    @BeforeTest
    fun setUp() {
        FlowDebuggerController.close()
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

        FlowDebuggerController.stepNext()
        assertEquals(1, FlowDebuggerController.currentStepIndex.value)

        FlowDebuggerController.stepPrevious()
        assertEquals(0, FlowDebuggerController.currentStepIndex.value)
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
}

