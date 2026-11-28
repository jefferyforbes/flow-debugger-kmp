package com.jefferyforbes.flowdebugger.receiver

import android.content.Intent
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import com.jefferyforbes.flowdebugger.model.FlowStep
import com.jefferyforbes.flowdebugger.model.StepType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Parses and validates intent extras for state mutations, ad-hoc step dispatches,
 * and layout/overlay thresholds received by [FlowDebuggerBroadcastReceiver].
 */
internal object ReceiverIntentParser {

    private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
    private const val MAX_TOGGLE_ENTRIES = 64
    private const val MAX_VALUE_LENGTH = 256
    private const val MAX_COLLECTION_PAYLOAD_LEN = 16_384

    private val KEY_REGEX = Regex("^[a-zA-Z0-9_.-]{1,64}$")
    private val SCENARIO_REGEX = Regex("^[a-zA-Z0-9_.:/-]{1,128}$")
    private val REQ_ID_REGEX = Regex("^[a-zA-Z0-9_-]{8,64}$")
    private val CONTROL_CHAR_REGEX = Regex("[\\r\\n\\u0000-\\u001F\\u007F]")

    private val STATE_MUTATION_INTENT_KEYS = listOf(
        "scenario", "scenario_id", "state_toggles", "toggles",
        "toggle_key", "state_key", "state_extras", "extras",
        "clear_toggles", "reset_existing", "reset"
    )

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    internal class StateMutationBuilder(
        var scenarioId: String? = null,
        val toggles: MutableMap<String, Boolean> = LinkedHashMap(),
        val extras: MutableMap<String, String> = LinkedHashMap(),
        var resetExisting: Boolean = false,
        var hasMutation: Boolean = false
    )

    private class CollectionSpec<V>(
        val keys: List<String>,
        val label: String,
        val dest: MutableMap<String, V>,
        val fromJson: (String, JsonElement) -> V?,
        val fromCsv: (String, String) -> V?
    )

    fun <T> optExtraOrDefault(default: T, read: () -> T): T = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        default
    }

    fun optString(intent: Intent, name: String): String? =
        optExtraOrDefault(null) { intent.getStringExtra(name) }

    fun optInt(intent: Intent, name: String, default: Int = -1): Int =
        optExtraOrDefault(default) { intent.getIntExtra(name, default) }

    fun optLong(intent: Intent, name: String, default: Long = -1L): Long =
        optExtraOrDefault(default) { intent.getLongExtra(name, default) }

    fun optReqId(intent: Intent): String? {
        val raw = optString(intent, "req_id")?.trim() ?: return null
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) return null
        return raw.takeIf { REQ_ID_REGEX.matchEntire(it) != null }
    }

    fun optHasExtra(intent: Intent, name: String): Boolean =
        optExtraOrDefault(false) { intent.hasExtra(name) }

    fun hasExtraKey(intent: Intent, name: String): Boolean =
        optString(intent, name) != null || optHasExtra(intent, name)

    fun optBooleanOrNull(intent: Intent, name: String): Boolean? {
        optString(intent, name)?.let { return parseStrictBoolean(it) }
        if (!optHasExtra(intent, name)) return null
        val f = optExtraOrDefault<Boolean?>(null) { intent.getBooleanExtra(name, false) }
        val t = optExtraOrDefault<Boolean?>(null) { intent.getBooleanExtra(name, true) }
        return resolveNativeBooleanPair(intent, name, f, t)
    }

    private fun resolveNativeBooleanPair(intent: Intent, name: String, f: Boolean?, t: Boolean?): Boolean? {
        if (f == null || t == null) return f ?: t
        if (f == t) return f
        return when (optInt(intent, name, Int.MIN_VALUE)) {
            1 -> true
            0 -> false
            else -> null
        }
    }

    fun hasAnyStateMutationExtra(intent: Intent): Boolean =
        STATE_MUTATION_INTENT_KEYS.any { hasExtraKey(intent, it) }

    fun parseStateMutation(intent: Intent): StateMutationBuilder? {
        val b = StateMutationBuilder()
        if (!parseResetFlags(intent, b) || !parseScenarioExtras(intent, b) || !parseSingleToggleExtras(intent, b)) {
            return null
        }
        val toggleSpec = CollectionSpec(
            listOf("state_toggles", "toggles"), "state_toggles", b.toggles,
            { k, el -> extractJsonBoolean(el) ?: run { reportSanitizedError("Invalid boolean value for toggle '${k.take(64)}'"); null } },
            { k, v -> parseStrictBoolean(v) ?: run { reportSanitizedError("Invalid boolean value for toggle '${k.take(64)}'"); null } }
        )
        val extraSpec = CollectionSpec(
            listOf("state_extras", "extras"), "state_extras", b.extras,
            ::extractValidatedJsonString,
            { k, v -> if (v.isEmpty() || !isValidExtraValue(v)) { reportSanitizedError("Invalid extra '${k.take(64)}'"); null } else v }
        )
        if (!parseCollectionExtra(intent, b, toggleSpec) || !parseCollectionExtra(intent, b, extraSpec)) return null
        if (!validateStateMaps(b.toggles, b.extras, b.resetExisting)) return null
        return b
    }

    fun parseDispatchStep(intent: Intent): FlowStep? {
        val rawStepJson = optString(intent, "step")
        val step = (if (rawStepJson != null) parseDispatchStepFromJson(rawStepJson) else parseDispatchStepFromExtras(intent))
            ?: return null
        if (!validateStepHeader(step) || !validateStateMaps(step.stateToggles, step.extras, resetExisting = false)) {
            return null
        }
        return step
    }

    fun resolveMinTouchTargetOrNull(intent: Intent): Int? {
        val minTargetExtra = optInt(intent, "min_touch_target", -1)
        if (minTargetExtra > 0) return minTargetExtra

        val targetDpExtra = optInt(intent, "target_dp", -1)
        if (targetDpExtra > 0) return targetDpExtra

        val platform = (optString(intent, "platform") ?: optString(intent, "target_platform"))
            ?.trim()
            ?.lowercase()
        return when (platform) {
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            "android" -> 48
            else -> null
        }
    }

    fun reportSanitizedError(message: String) =
        FlowDebuggerController.reportError(CONTROL_CHAR_REGEX.replace(message, " "))

    private fun trimSpaces(value: String): String = value.trim(' ')

    private fun withCheckedStringExtra(intent: Intent, key: String, block: (String) -> Boolean): Boolean {
        if (!hasExtraKey(intent, key)) return true
        val raw = optString(intent, key) ?: run { reportSanitizedError("Invalid '$key' extra"); return false }
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) {
            reportSanitizedError("Invalid control characters in '$key'")
            return false
        }
        return block(raw)
    }

    private fun parseResetFlags(intent: Intent, builder: StateMutationBuilder): Boolean {
        for (flag in listOf("clear_toggles", "reset_existing", "reset")) {
            if (!hasExtraKey(intent, flag)) continue
            optString(intent, flag)?.let {
                if (CONTROL_CHAR_REGEX.containsMatchIn(it)) {
                    reportSanitizedError("Invalid control characters in '$flag'")
                    return false
                }
            }
            val v = optBooleanOrNull(intent, flag)
                ?: run { reportSanitizedError("Invalid boolean for '$flag'"); return false }
            if (v) {
                builder.resetExisting = true
                builder.hasMutation = true
            }
        }
        return true
    }

    private fun parseScenarioExtras(intent: Intent, builder: StateMutationBuilder): Boolean {
        if (!withCheckedStringExtra(intent, "scenario_id") { raw ->
                builder.scenarioId = validateScenarioId(raw, "scenario_id") ?: return@withCheckedStringExtra false
                builder.hasMutation = true
                true
            }
        ) return false
        return withCheckedStringExtra(intent, "scenario") { raw ->
            val eq = raw.indexOf('=')
            if (eq >= 0) {
                applyKeyValueToBuilder(trimSpaces(raw.substring(0, eq)), trimSpaces(raw.substring(eq + 1)), builder)
            } else {
                val id = validateScenarioId(raw, "scenario") ?: return@withCheckedStringExtra false
                if (builder.scenarioId == null) builder.scenarioId = id
                builder.hasMutation = true
                true
            }
        }
    }

    private fun applyKeyValueToBuilder(key: String, value: String, builder: StateMutationBuilder): Boolean {
        if (!isValidKey(key)) { reportSanitizedError("Invalid toggle key '${key.take(64)}'"); return false }
        if (value.isEmpty() || value.length > MAX_VALUE_LENGTH) {
            reportSanitizedError("Invalid value length for '${key.take(64)}'")
            return false
        }
        val boolVal = parseStrictBoolean(value)
        if (boolVal != null) builder.toggles[key] = boolVal else builder.extras[key] = value
        builder.hasMutation = true
        return true
    }

    private fun parseSingleToggleExtras(intent: Intent, builder: StateMutationBuilder): Boolean {
        val toggleKey = optString(intent, "toggle_key")
        val rawKey = toggleKey ?: optString(intent, "state_key")
        if (rawKey == null && !optHasExtra(intent, "toggle_key") && !optHasExtra(intent, "state_key")) return true
        val key = rawKey?.let(::trimSpaces)?.takeIf(::isValidKey)
            ?: return failSanitized("Invalid toggle key '${rawKey.orEmpty().take(64)}'")
        val strictKey = listOf("toggle_value", "enabled").firstOrNull { hasExtraKey(intent, it) }
        if (strictKey != null) return parseStrictToggleExtra(intent, key, strictKey, builder)
        val flexKey = listOf("state_value", "value").firstOrNull { hasExtraKey(intent, it) }
            ?: return failSanitized("Missing value for toggle key '${key.take(64)}'")
        return parseFlexibleToggleExtra(intent, key, flexKey, toggleKey == null, builder)
    }

    private fun parseStrictToggleExtra(
        intent: Intent,
        key: String,
        strictKey: String,
        builder: StateMutationBuilder
    ): Boolean {
        val raw = optString(intent, strictKey)
        if (raw != null && CONTROL_CHAR_REGEX.containsMatchIn(raw)) {
            return failSanitized("Invalid control characters in '$strictKey'")
        }
        val parsed = optBooleanOrNull(intent, strictKey)
            ?: return failSanitized("Invalid boolean for '$strictKey'")
        builder.toggles[key] = parsed
        builder.hasMutation = true
        return true
    }

    private fun parseFlexibleToggleExtra(
        intent: Intent,
        key: String,
        flexKey: String,
        allowStringExtra: Boolean,
        builder: StateMutationBuilder
    ): Boolean {
        val rawFlex = optString(intent, flexKey)
        if (rawFlex != null && CONTROL_CHAR_REGEX.containsMatchIn(rawFlex)) {
            return failSanitized("Invalid control characters in '$flexKey'")
        }
        optBooleanOrNull(intent, flexKey)?.let {
            builder.toggles[key] = it
            builder.hasMutation = true
            return true
        }
        if (allowStringExtra && rawFlex != null) {
            val v = trimSpaces(rawFlex)
            if (v.isEmpty() || v.length > MAX_VALUE_LENGTH) {
                return failSanitized("Invalid value length for '${key.take(64)}'")
            }
            builder.extras[key] = v
            builder.hasMutation = true
            return true
        }
        return failSanitized("Invalid boolean for '$flexKey'")
    }

    private fun failSanitized(message: String): Boolean {
        reportSanitizedError(message)
        return false
    }

    private fun <V> parseCollectionExtra(intent: Intent, builder: StateMutationBuilder, spec: CollectionSpec<V>): Boolean {
        val key = spec.keys.firstOrNull { hasExtraKey(intent, it) } ?: return true
        return withCheckedStringExtra(intent, key) { raw ->
            if (raw.isBlank() || raw.length > MAX_COLLECTION_PAYLOAD_LEN) {
                reportSanitizedError("Invalid '${spec.label}' payload")
                return@withCheckedStringExtra false
            }
            val parsed = if (raw.trimStart().startsWith("{")) {
                val root = parseJsonObjectRoot(raw, spec.label) ?: return@withCheckedStringExtra false
                collectValidatedMap(root.entries.map { it.key to it.value }, spec.fromJson)
            } else {
                collectValidatedMap(parseCsvPairs(raw, spec.label) ?: return@withCheckedStringExtra false, spec.fromCsv)
            } ?: return@withCheckedStringExtra false
            if (parsed.isNotEmpty()) {
                spec.dest.putAll(parsed)
                builder.hasMutation = true
            }
            true
        }
    }

    private fun <T, V> collectValidatedMap(
        entries: List<Pair<String, T>>,
        transform: (String, T) -> V?
    ): Map<String, V>? {
        val out = LinkedHashMap<String, V>(entries.size)
        for ((k, rawVal) in entries) {
            if (!isValidKey(k)) {
                reportSanitizedError("Invalid key '${k.take(64)}'")
                return null
            }
            out[k] = transform(k, rawVal) ?: return null
        }
        return out
    }

    private fun <T> parseJsonSafe(errorMessage: String, parse: () -> T): T? = try {
        parse()
    } catch (_: SerializationException) {
        reportSanitizedError(errorMessage); null
    } catch (_: IllegalArgumentException) {
        reportSanitizedError(errorMessage); null
    }

    private fun parseJsonObjectRoot(raw: String, fieldName: String): JsonObject? {
        val root = parseJsonSafe("Malformed JSON in '$fieldName'") { lenientJson.parseToJsonElement(raw) } ?: return null
        if (root !is JsonObject) { reportSanitizedError("'$fieldName' must be a JSON object"); return null }
        if (root.size > MAX_TOGGLE_ENTRIES) { reportSanitizedError("'$fieldName' exceeds $MAX_TOGGLE_ENTRIES entries"); return null }
        return root
    }

    private fun parseCsvPairs(raw: String, fieldName: String): List<Pair<String, String>>? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw) || raw.isBlank()) {
            reportSanitizedError("Empty or invalid '$fieldName' payload")
            return null
        }
        val pairs = ArrayList<Pair<String, String>>()
        var start = 0
        while (start <= raw.length) {
            val comma = raw.indexOf(',', start).let { if (it < 0) raw.length else it }
            if (pairs.size >= MAX_TOGGLE_ENTRIES) {
                reportSanitizedError("'$fieldName' exceeds $MAX_TOGGLE_ENTRIES entries")
                return null
            }
            val entry = trimSpaces(raw.substring(start, comma))
            val eq = entry.indexOf('=')
            if (entry.isEmpty() || eq <= 0) {
                reportSanitizedError("Malformed entry '${entry.take(64)}' in '$fieldName'")
                return null
            }
            pairs.add(trimSpaces(entry.substring(0, eq)) to trimSpaces(entry.substring(eq + 1)))
            start = comma + 1
        }
        return pairs
    }

    private fun extractValidatedJsonString(key: String, elem: JsonElement): String? {
        if (elem !is JsonPrimitive || !elem.isString) {
            reportSanitizedError("Extra '${key.take(64)}' value must be a string")
            return null
        }
        return elem.content.takeIf(::isValidExtraValue)
            ?: run { reportSanitizedError("Invalid value for extra '${key.take(64)}'"); null }
    }

    private fun validateStateMaps(toggles: Map<String, Boolean>, extras: Map<String, String>, resetExisting: Boolean): Boolean {
        if (toggles.size > MAX_TOGGLE_ENTRIES || extras.size > MAX_TOGGLE_ENTRIES) {
            reportSanitizedError("State payload exceeds $MAX_TOGGLE_ENTRIES entries")
            return false
        }
        toggles.keys.firstOrNull { !isValidKey(it) }?.let {
            reportSanitizedError("Invalid toggle key '${it.take(64)}'")
            return false
        }
        extras.entries.firstOrNull { (k, v) -> !isValidKey(k) || !isValidExtraValue(v) }?.let {
            reportSanitizedError("Invalid extra '${it.key.take(64)}'")
            return false
        }
        if (!resetExisting) {
            val mergedToggles = (FlowDebuggerController.stateToggles.value + toggles).size
            val mergedExtras = (FlowDebuggerController.stateExtras.value + extras).size
            if (mergedToggles > MAX_TOGGLE_ENTRIES || mergedExtras > MAX_TOGGLE_ENTRIES) {
                reportSanitizedError("Combined state exceeds $MAX_TOGGLE_ENTRIES entries")
                return false
            }
        }
        return true
    }

    private fun parseDispatchStepFromJson(rawStepJson: String): FlowStep? {
        if (rawStepJson.isBlank() || rawStepJson.length > MAX_COLLECTION_PAYLOAD_LEN) {
            reportSanitizedError("Empty or oversized 'step' JSON payload")
            return null
        }
        return parseJsonSafe("Malformed 'step' JSON payload") {
            lenientJson.decodeFromString(FlowStep.serializer(), rawStepJson)
        }
    }

    private fun parseDispatchStepFromExtras(intent: Intent): FlowStep? {
        val rawType = optString(intent, "step_type") ?: optString(intent, "type")
            ?: return failDispatchStep("Missing 'step_type'")
        if (CONTROL_CHAR_REGEX.containsMatchIn(rawType)) return failDispatchStep("Invalid 'step_type'")
        val stepType = parseStepType(rawType)
            ?: return failDispatchStep("Unknown step_type '${rawType.take(64)}'")
        val rawTarget = readCleanDispatchExtra(intent, "target") ?: return null
        val rawName = readCleanDispatchExtra(intent, "name") ?: return null
        val stateBuilder = parseStateMutation(intent) ?: return null
        return FlowStep(
            name = rawName.ifEmpty { "dispatch_step" },
            type = stepType,
            target = rawTarget,
            extras = stateBuilder.extras.toMap(),
            scenarioId = stateBuilder.scenarioId,
            stateToggles = stateBuilder.toggles.toMap()
        )
    }

    private fun readCleanDispatchExtra(intent: Intent, key: String): String? {
        val raw = optString(intent, key) ?: return ""
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) return failDispatchStep("Invalid control characters in '$key'")
        return trimSpaces(raw)
    }

    private fun <T> failDispatchStep(message: String): T? {
        reportSanitizedError(message)
        return null
    }

    private fun validateStepHeader(step: FlowStep): Boolean {
        if (!hasValidStepText(step.name, allowBlank = false)) {
            reportSanitizedError("Invalid step name"); return false
        }
        if (!hasValidStepText(step.target, allowBlank = true)) {
            reportSanitizedError("Invalid step target"); return false
        }
        if (isMissingTargetAndSelector(step)) {
            reportSanitizedError("Target or selector is required for step type '${step.type}'"); return false
        }
        if (isReservedBroadcastTarget(step)) {
            reportSanitizedError("Broadcast target '${step.target.take(64)}' cannot invoke receiver actions")
            return false
        }
        if (step.scenarioId?.let(::isValidScenario) == false) {
            reportSanitizedError("Invalid scenario_id in step"); return false
        }
        return true
    }

    private fun hasValidStepText(value: String, allowBlank: Boolean): Boolean {
        if (!allowBlank && value.isBlank()) return false
        return !CONTROL_CHAR_REGEX.containsMatchIn(value) && value.length <= MAX_VALUE_LENGTH
    }

    private fun isMissingTargetAndSelector(step: FlowStep): Boolean {
        if (step.type == StepType.BROADCAST || step.type == StepType.SCROLL) return false
        return step.target.isBlank() && step.selector == null
    }

    private fun isReservedBroadcastTarget(step: FlowStep): Boolean {
        return step.type == StepType.BROADCAST &&
            step.target.startsWith(ACTION_PREFIX) &&
            step.target != PlatformDispatcher.APPLY_STATE_ACTION
    }

    private fun validateScenarioId(raw: String, fieldName: String): String? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) {
            reportSanitizedError("Invalid control characters in '$fieldName'")
            return null
        }
        return trimSpaces(raw).takeIf(::isValidScenario)
            ?: run { reportSanitizedError("Invalid '$fieldName' value"); null }
    }

    private fun isValidKey(key: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(key) && KEY_REGEX.matchEntire(key) != null
    private fun isValidScenario(value: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(value) && SCENARIO_REGEX.matchEntire(value) != null
    private fun isValidExtraValue(value: String): Boolean = !CONTROL_CHAR_REGEX.containsMatchIn(value) && value.length <= MAX_VALUE_LENGTH

    private fun extractJsonBoolean(element: JsonElement): Boolean? {
        if (element !is JsonPrimitive) return null
        return if (element.isString) parseStrictBoolean(element.content) else element.booleanOrNull
    }

    private fun parseStrictBoolean(raw: String): Boolean? {
        if (CONTROL_CHAR_REGEX.containsMatchIn(raw)) return null
        return when (trimSpaces(raw).lowercase()) { "true" -> true; "false" -> false; else -> null }
    }

    private fun parseStepType(rawType: String): StepType? = when (trimSpaces(rawType).lowercase()) {
        "activity" -> StepType.ACTIVITY
        "route" -> StepType.ROUTE
        "deeplink", "deep_link", "deep-link" -> StepType.DEEPLINK
        "broadcast", "action", "scenario", "state_toggle", "state-toggle" -> StepType.BROADCAST
        "tap" -> StepType.TAP
        "input" -> StepType.INPUT
        "scroll" -> StepType.SCROLL
        "wait_for", "wait-for" -> StepType.WAIT_FOR
        "assert" -> StepType.ASSERT
        else -> null
    }
}
