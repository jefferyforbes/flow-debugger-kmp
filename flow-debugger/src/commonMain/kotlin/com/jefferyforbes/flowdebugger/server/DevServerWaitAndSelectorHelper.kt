package com.jefferyforbes.flowdebugger.server

import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.inspector.CaptureFormat
import com.jefferyforbes.flowdebugger.inspector.PlatformSettlementMonitor
import com.jefferyforbes.flowdebugger.inspector.ScreenCaptureOptions
import com.jefferyforbes.flowdebugger.inspector.SemanticScreenSnapshotBuilder
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.PlatformAuditOutcome
import com.jefferyforbes.flowdebugger.model.SemanticScreenSnapshot
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Shared request parsing, `ref`/`element_id` resolution, and condition matching helpers for
 * [DevServerRouter] (`POST /v1/act`, `POST /v1/act/batch`, and `POST /v1/wait`).
 */
internal object DevServerWaitAndSelectorHelper {

    internal sealed interface StepResolution {
        data class Resolved(val step: FlowStep) : StepResolution
        data class MissingElement(val reason: String) : StepResolution
        data object InvalidPayload : StepResolution
    }

    internal data class WaitConditionSpec(
        val text: String?,
        val goneText: String?,
        val testTag: String?,
        val resourceId: String?,
        val contentDesc: String?,
        val activity: String?,
        val exactText: Boolean,
        val screenChanged: Boolean,
        val sinceFingerprint: String?,
        val settled: Boolean,
        val timeoutMs: Long,
        val pollIntervalMs: Long,
        val minTouch: Int,
        val interactiveOnly: Boolean,
        val includeScreenshot: Boolean,
        val captureOptions: ScreenCaptureOptions
    )

    fun resolveStepFromObject(
        obj: JsonObject,
        minTouch: Int,
        json: Json
    ): StepResolution {
        val stepEl = obj["step"]
        if (stepEl is JsonObject) {
            val decoded = runCatching { json.decodeFromJsonElement(FlowStep.serializer(), stepEl) }.getOrNull()
            return if (decoded != null) StepResolution.Resolved(decoded) else StepResolution.InvalidPayload
        }
        val ref = str(obj, "ref")
        val elementId = str(obj, "element_id")
        if (ref != null || elementId != null) {
            return resolveElementReference(obj, ref, elementId, minTouch)
        }
        val direct = runCatching { json.decodeFromJsonElement(FlowStep.serializer(), obj) }.getOrNull()
        return if (direct != null) StepResolution.Resolved(direct) else StepResolution.InvalidPayload
    }

    private fun resolveElementReference(
        obj: JsonObject,
        ref: String?,
        elementId: String?,
        minTouch: Int
    ): StepResolution {
        val stepType = parseActionType(str(obj, "action") ?: str(obj, "type")) ?: return StepResolution.InvalidPayload
        val matched = findActionableElement(ref, elementId, minTouch)
            ?: return StepResolution.MissingElement(
                "Element '${ref ?: elementId}' not found on current screen"
            )
        val inputVal = str(obj, "input_text") ?: str(obj, "text")
        return StepResolution.Resolved(
            FlowStep(
                name = "Act_${matched.id}",
                type = stepType,
                target = matched.id,
                selector = matched.selector,
                inputText = inputVal,
                direction = str(obj, "direction"),
                expectedText = str(obj, "expected_text"),
                expectedVisible = bool(obj, "expected_visible"),
                timeoutMs = long(obj, "timeout_ms")
            )
        )
    }

    private fun parseActionType(raw: String?): StepType? = when (raw?.trim()?.lowercase()) {
        null, "", "tap", "click" -> StepType.TAP
        "input", "type" -> StepType.INPUT
        "scroll" -> StepType.SCROLL
        "swipe" -> StepType.SWIPE
        "long_press", "long-press" -> StepType.LONG_PRESS
        "back" -> StepType.BACK
        "dismiss_keyboard", "dismiss-keyboard" -> StepType.DISMISS_KEYBOARD
        "assert" -> StepType.ASSERT
        "wait", "wait_for" -> StepType.WAIT_FOR
        else -> null
    }

    private fun findActionableElement(
        ref: String?,
        elementId: String?,
        minTouch: Int
    ): SemanticScreenSnapshot.ActionableElement? {
        val sig = PlatformSettlementMonitor.captureLayoutSignature()
        val screenName = FlowDebuggerController.activeScreenName.value
        val cached = FlowDebuggerController.getCachedScreenSnapshot(minTouch, screenName, sig)
        cached?.elements?.firstOrNull { matchesElementKey(it, ref, elementId) }?.let { return it }

        val outcome = PlatformDispatcher.auditLayoutOutcome(minTouch) as? PlatformAuditOutcome.Supported ?: return null
        val fresh = SemanticScreenSnapshotBuilder.fromReport(outcome.report)
        FlowDebuggerController.cacheScreenSnapshot(minTouch, screenName, fresh, sig)
        return fresh.elements.firstOrNull { matchesElementKey(it, ref, elementId) }
    }

    private fun matchesElementKey(
        element: SemanticScreenSnapshot.ActionableElement,
        ref: String?,
        elementId: String?
    ): Boolean {
        if (ref != null && element.ref.equals(ref, ignoreCase = true)) return true
        if (elementId != null) {
            return element.id == elementId || element.testTag == elementId
        }
        return false
    }

    fun parseWaitConditionSpec(obj: JsonObject, defaultMinTouch: Int): WaitConditionSpec {
        val minTouch = (int(obj, "min_touch") ?: defaultMinTouch).coerceAtLeast(1)
        return WaitConditionSpec(
            text = str(obj, "text"),
            goneText = str(obj, "gone_text"),
            testTag = str(obj, "test_tag"),
            resourceId = str(obj, "resource_id"),
            contentDesc = str(obj, "content_desc"),
            activity = str(obj, "activity"),
            exactText = bool(obj, "exact_text") ?: false,
            screenChanged = bool(obj, "screen_changed") ?: false,
            sinceFingerprint = str(obj, "since_fingerprint"),
            settled = bool(obj, "settled") ?: false,
            timeoutMs = (long(obj, "timeout_ms") ?: 5_000L).coerceIn(50L, 30_000L),
            pollIntervalMs = (long(obj, "poll_interval_ms") ?: 100L).coerceIn(16L, 1_000L),
            minTouch = minTouch,
            interactiveOnly = bool(obj, "interactive_only") ?: false,
            includeScreenshot = bool(obj, "include_screenshot") ?: false,
            captureOptions = parseCaptureOptionsFromObj(obj, emptyMap())
        )
    }

    fun hasPredicate(spec: WaitConditionSpec): Boolean = listOf(
        spec.text,
        spec.goneText,
        spec.testTag,
        spec.resourceId,
        spec.contentDesc,
        spec.activity
    ).any { !it.isNullOrBlank() } || spec.screenChanged || spec.settled

    fun matchesCondition(
        snapshot: SemanticScreenSnapshot,
        spec: WaitConditionSpec,
        baselineFingerprint: String?
    ): Boolean {
        if (!matchesActivity(snapshot.activityName, spec.activity, spec.exactText)) return false
        val referenceFp = spec.sinceFingerprint ?: baselineFingerprint
        if (spec.screenChanged && referenceFp != null && snapshot.screenFingerprint == referenceFp) return false
        if (spec.goneText != null && anyElementHasText(snapshot.elements, spec.goneText, spec.exactText)) return false
        val hasElementPredicate = spec.text != null || spec.testTag != null ||
            spec.resourceId != null || spec.contentDesc != null
        if (hasElementPredicate && snapshot.elements.none { elementMatches(it, spec) }) return false
        return true
    }

    private fun matchesActivity(actual: String, expected: String?, exact: Boolean): Boolean {
        if (expected == null) return true
        return if (exact) actual == expected else actual.contains(expected, ignoreCase = true)
    }

    private fun anyElementHasText(
        elements: List<SemanticScreenSnapshot.ActionableElement>,
        text: String,
        exact: Boolean
    ): Boolean = elements.any { matchesString(it.text, text, exact) || matchesString(it.contentDesc, text, exact) }

    private fun elementMatches(
        elem: SemanticScreenSnapshot.ActionableElement,
        spec: WaitConditionSpec
    ): Boolean {
        if (spec.testTag != null && elem.testTag != spec.testTag && elem.id != spec.testTag) return false
        if (spec.resourceId != null && elem.id != spec.resourceId) return false
        if (spec.contentDesc != null && !matchesString(elem.contentDesc, spec.contentDesc, spec.exactText)) return false
        if (spec.text != null && !matchesString(elem.text, spec.text, spec.exactText)) return false
        return true
    }

    private fun matchesString(actual: String?, expected: String, exact: Boolean): Boolean {
        if (actual == null) return false
        return if (exact) actual == expected else actual.contains(expected, ignoreCase = true)
    }

    fun parseCaptureOptionsFromObj(obj: JsonObject?, query: Map<String, String>): ScreenCaptureOptions = ScreenCaptureOptions(
        scale = float(obj, "scale") ?: query["scale"]?.toFloatOrNull() ?: 1.0f,
        format = CaptureFormat.fromWireName(str(obj, "format") ?: query["format"]),
        quality = int(obj, "quality") ?: query["quality"]?.toIntOrNull() ?: 85
    )

    private fun str(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun bool(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull

    private fun int(obj: JsonObject?, key: String): Int? =
        (obj?.get(key) as? JsonPrimitive)?.intOrNull

    private fun long(obj: JsonObject?, key: String): Long? =
        (obj?.get(key) as? JsonPrimitive)?.longOrNull

    private fun float(obj: JsonObject?, key: String): Float? =
        (obj?.get(key) as? JsonPrimitive)?.floatOrNull
}
