package com.jefferyforbes.flowdebugger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Looper
import android.util.Log
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * BroadcastReceiver that processes ADB and in-app intents for controlling Flow Debugger playback,
 * overlays, layout audits, and dynamic manifest hot-reloading.
 */
class FlowDebuggerBroadcastReceiver @JvmOverloads constructor(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = defaultMainDispatcher()
) : BroadcastReceiver() {

    companion object {
        private const val ACTION_PREFIX = "com.jefferyforbes.flowdebugger."
        private const val DEFAULT_ALLOWED_TMP_DIR = "/data/local/tmp"

        private val simpleActionCommands: Map<String, () -> Unit> = mapOf(
            "TOGGLE" to { FlowDebuggerController.toggle() },
            "PLAY" to { FlowDebuggerController.play() },
            "PAUSE" to { FlowDebuggerController.pause() },
            "STOP" to { FlowDebuggerController.stop() },
            "TOGGLE_TOUCH_BOUNDS" to { FlowDebuggerController.toggleTouchTargetOverlay() },
            "TOUCH_BOUNDS_ON" to { FlowDebuggerController.setTouchTargetOverlayEnabled(true) },
            "TOUCH_BOUNDS_OFF" to { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "TOGGLE_LAYOUT_BOUNDS" to { FlowDebuggerController.toggleLayoutBounds() },
            "LAYOUT_BOUNDS_ON" to { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "LAYOUT_BOUNDS_OFF" to { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "STEP_NEXT" to { FlowDebuggerController.stepNext() },
            "STEP_PREV" to { FlowDebuggerController.stepPrevious() },
            "AUDIT_LAYOUT" to { FlowDebuggerController.auditLayout() }
        )

        private val compositeSubActionCommands: Map<String, () -> Unit> = mapOf(
            "open" to { FlowDebuggerController.open() },
            "open_drawer" to { FlowDebuggerController.open() },
            "close" to { FlowDebuggerController.close() },
            "close_drawer" to { FlowDebuggerController.close() },
            "toggle" to { FlowDebuggerController.toggle() },
            "play" to { FlowDebuggerController.play() },
            "pause" to { FlowDebuggerController.pause() },
            "stop" to { FlowDebuggerController.stop() },
            "next" to { FlowDebuggerController.stepNext() },
            "step_next" to { FlowDebuggerController.stepNext() },
            "prev" to { FlowDebuggerController.stepPrevious() },
            "step_prev" to { FlowDebuggerController.stepPrevious() },
            "touch_bounds_on" to { FlowDebuggerController.setTouchTargetOverlayEnabled(true) },
            "touch_bounds_off" to { FlowDebuggerController.setTouchTargetOverlayEnabled(false) },
            "toggle_touch_bounds" to { FlowDebuggerController.toggleTouchTargetOverlay() },
            "layout_bounds_on" to { FlowDebuggerController.setLayoutBoundsEnabled(true) },
            "layout_bounds_off" to { FlowDebuggerController.setLayoutBoundsEnabled(false) },
            "toggle_layout_bounds" to { FlowDebuggerController.toggleLayoutBounds() },
            "audit_layout" to { FlowDebuggerController.auditLayout() }
        )

        private fun defaultMainDispatcher(): CoroutineDispatcher {
            return try {
                if (Looper.getMainLooper() != null) {
                    Dispatchers.Main.immediate
                } else {
                    Dispatchers.Unconfined
                }
            } catch (_: Throwable) {
                Dispatchers.Unconfined
            }
        }

        internal fun isPathWithinAllowedDirectory(
            candidateFile: File,
            allowedDirectory: File = File(DEFAULT_ALLOWED_TMP_DIR)
        ): Boolean {
            return try {
                val canonicalCandidate = candidateFile.canonicalFile
                val canonicalBase = allowedDirectory.canonicalFile
                val basePrefix = "${canonicalBase.path}${File.separator}"
                canonicalCandidate.parentFile == canonicalBase ||
                    canonicalCandidate.path.startsWith(basePrefix)
            } catch (_: Exception) {
                false
            }
        }

        private val statusJsonEncoder = Json { encodeDefaults = true }
        private val hotReloadIoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Serializable
        internal data class ActivePresetStatusPayload(
            val id: String,
            val name: String,
            val currentStep: Int,
            val totalSteps: Int
        )

        @Serializable
        internal data class StatusPayload(
            val isOpen: Boolean,
            val playbackState: String,
            val activePreset: ActivePresetStatusPayload,
            val delaySeconds: Int,
            val activeScreen: String,
            val touchBoundsOverlay: Boolean,
            val layoutBoundsOverlay: Boolean,
            val lastAuditViolations: Int,
            val lastError: String?,
            val isKeepScreenOn: Boolean = false
        )

        internal fun buildStatusJson(): String {
            val preset = FlowDebuggerController.activePreset.value
            val violations = FlowDebuggerController.lastAuditReport.value?.touchTargetViolationsCount ?: -1
            val payload = StatusPayload(
                isOpen = FlowDebuggerController.isOpen.value,
                playbackState = FlowDebuggerController.playbackState.value.name,
                activePreset = ActivePresetStatusPayload(
                    id = preset.id,
                    name = preset.name,
                    currentStep = FlowDebuggerController.currentStepIndex.value,
                    totalSteps = preset.steps.size
                ),
                delaySeconds = FlowDebuggerController.delaySeconds.value,
                activeScreen = FlowDebuggerController.activeScreenName.value,
                touchBoundsOverlay = FlowDebuggerController.isTouchTargetOverlayEnabled.value,
                layoutBoundsOverlay = FlowDebuggerController.isLayoutBoundsEnabled.value,
                lastAuditViolations = violations,
                lastError = FlowDebuggerController.lastError.value,
                isKeepScreenOn = FlowDebuggerController.isEngaged.value
            )
            return statusJsonEncoder.encodeToString(StatusPayload.serializer(), payload)
        }
    }

    private fun Intent.optString(name: String): String? {
        return try {
            getStringExtra(name)
        } catch (_: Throwable) {
            null
        }
    }

    private fun Intent.optInt(name: String, default: Int = -1): Int {
        return try {
            getIntExtra(name, default)
        } catch (_: Throwable) {
            default
        }
    }

    private fun Intent.optHasExtra(name: String): Boolean {
        return try {
            hasExtra(name)
        } catch (_: Throwable) {
            false
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val rawAction = intent?.action ?: return
        if (!rawAction.startsWith(ACTION_PREFIX) || !isAllowedToProcess(context)) return

        val command = rawAction.removePrefix(ACTION_PREFIX)
        when (command) {
            "SET_DELAY" -> applyPositiveDelay(intent)
            "STATUS" -> logStatusJson()
            "HOT_RELOAD" -> handleHotReload(context, intent)
            "ACTION" -> handleCompositeAction(intent)
            "AUDIT_LAYOUT" -> FlowDebuggerController.auditLayout(resolveMinTouchTarget(intent))
            else -> simpleActionCommands[command]?.invoke()
        }
    }

    private fun isAllowedToProcess(context: Context): Boolean {
        if (!FlowDebugger.isInitialized) return false
        val appInfo = context.applicationInfo ?: return false
        val isDebuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        return isDebuggable || FlowDebugger.isEnabledInRelease
    }

    private fun applyPositiveDelay(intent: Intent) {
        val delaySec = intent.getIntExtra("delay", -1)
        if (delaySec > 0) {
            FlowDebuggerController.setDelaySeconds(delaySec)
        }
    }

    private fun logStatusJson() {
        val statusJson = buildStatusJson()
        try {
            Log.i("FLOW_DEBUGGER_STATUS", statusJson)
        } catch (_: Throwable) {
            println(statusJson)
        }
    }

    private fun handleHotReload(context: Context, intent: Intent) {
        val directManifest = intent.optString("manifest") ?: intent.optString("json")
        if (!directManifest.isNullOrBlank()) {
            val accepted = FlowDebuggerController.loadManifestJson(directManifest, validateAppId = true)
            if (accepted) {
                FlowDebuggerController.recordInlineHotReload()
            }
            return
        }
        val explicitFileExtra = intent.optString("file")
        val pkgName = try { context.packageName } catch (_: Throwable) { null }
        val pendingResult = try { goAsync() } catch (_: Throwable) { null }
        hotReloadIoScope.launch(ioDispatcher) {
            try {
                val rawPath = explicitFileExtra ?: resolveDefaultHotReloadPath(pkgName)
                readAndApplyHotReloadFile(rawPath)
            } catch (_: Exception) {
                // Best effort
            } finally {
                try {
                    pendingResult?.finish()
                } catch (_: Throwable) {
                    // Best effort
                }
            }
        }
    }

    private fun resolveDefaultHotReloadPath(pkgName: String?): String {
        val pkgFile = if (!pkgName.isNullOrBlank()) File("/data/local/tmp/flows_${pkgName}.json") else null
        return if (pkgFile != null && pkgFile.exists() && pkgFile.isFile) {
            pkgFile.path
        } else {
            FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH
        }
    }

    private suspend fun readAndApplyHotReloadFile(rawPath: String) {
        val file = File(rawPath).canonicalFile
        val allowedBase = File(DEFAULT_ALLOWED_TMP_DIR).canonicalFile
        if (!isPathWithinAllowedDirectory(file, allowedBase) || !file.exists() || !file.isFile) return
        val modified = file.lastModified()
        val content = file.readText()
        withContext(mainDispatcher) {
            val accepted = FlowDebuggerController.loadManifestJson(content, validateAppId = true)
            if (accepted) {
                FlowDebuggerController.recordHotReloadFile(file.path, modified)
            }
        }
    }

    private fun handleCompositeAction(intent: Intent) {
        val directManifest = intent.optString("manifest") ?: intent.optString("json")
        if (!directManifest.isNullOrBlank()) {
            val accepted = FlowDebuggerController.loadManifestJson(directManifest, validateAppId = true)
            if (accepted) {
                FlowDebuggerController.recordInlineHotReload()
            }
        }

        val action = (intent.optString("action") ?: "toggle").trim().lowercase()
        if (!resolveAndLoadPreset(intent, isPlayAction = action == "play")) {
            return
        }

        applyOverlayAndDelayExtras(intent)
        if (action == "load" || action == "set_delay") return
        if (action == "audit_layout") {
            FlowDebuggerController.auditLayout(resolveMinTouchTarget(intent))
            return
        }
        compositeSubActionCommands[action]?.invoke()
    }

    private fun resolveAndLoadPreset(intent: Intent, isPlayAction: Boolean): Boolean {
        val presetId = intent.optString("preset")
        if (presetId.isNullOrBlank()) return true
        val preset = FlowDebuggerController.allPresets.value.firstOrNull {
            it.id.equals(presetId, ignoreCase = true)
        }
        if (preset == null) {
            FlowDebuggerController.reportError("Preset '$presetId' not found")
            return false
        }
        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = !isPlayAction)
        return true
    }

    private fun applyOverlayAndDelayExtras(intent: Intent) {
        val hasMinExtra = intent.optHasExtra("min_touch_target") || intent.optHasExtra("target_dp") || intent.optHasExtra("platform")
        val minTarget = if (hasMinExtra) resolveMinTouchTarget(intent) else 48
        if (hasMinExtra) {
            FlowDebuggerController.setMinTouchTargetDp(minTarget)
        }
        if (intent.optHasExtra("touch_bounds")) {
            val touchBoundsEnabled = try { intent.getBooleanExtra("touch_bounds", false) } catch (_: Throwable) { false }
            FlowDebuggerController.setTouchTargetOverlayEnabled(touchBoundsEnabled, minTarget)
        }
        if (intent.optHasExtra("layout_bounds")) {
            val layoutBoundsEnabled = try { intent.getBooleanExtra("layout_bounds", false) } catch (_: Throwable) { false }
            FlowDebuggerController.setLayoutBoundsEnabled(layoutBoundsEnabled)
        }
        applyPositiveDelay(intent)
    }

    internal fun resolveMinTouchTarget(intent: Intent): Int {
        val minTargetExtra = intent.optInt("min_touch_target", -1)
        if (minTargetExtra > 0) return minTargetExtra

        val targetDpExtra = intent.optInt("target_dp", -1)
        if (targetDpExtra > 0) return targetDpExtra

        val platform = (intent.optString("platform") ?: intent.optString("target_platform"))?.trim()?.lowercase()
        return when (platform) {
            "ios" -> 44
            "desktop", "macos", "web" -> 24
            "android" -> 48
            else -> 48
        }
    }
}

