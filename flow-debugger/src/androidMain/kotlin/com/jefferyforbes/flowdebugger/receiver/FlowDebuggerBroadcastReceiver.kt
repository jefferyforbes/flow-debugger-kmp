package com.jefferyforbes.flowdebugger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import com.jefferyforbes.flowdebugger.FlowDebugger
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import java.io.File

class FlowDebuggerBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val DEFAULT_ALLOWED_TMP_DIR = "/data/local/tmp"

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
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || !FlowDebugger.isInitialized) return

        // Drop broadcast if application is not running in debuggable mode and not explicitly enabled in release
        val appInfo = context.applicationInfo ?: return
        val isDebuggable = (appInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!isDebuggable && !FlowDebugger.isEnabledInRelease) return

        when (intent.action) {
            "com.jefferyforbes.flowdebugger.TOGGLE",
            "com.tesco.says.flowdebugger.TOGGLE",
            "com.tesco.says.action.TOGGLE_FLOW_DEBUGGER" -> {
                FlowDebuggerController.toggle()
            }
            "com.jefferyforbes.flowdebugger.PLAY",
            "com.tesco.says.flowdebugger.PLAY",
            "com.tesco.says.action.PLAY" -> {
                FlowDebuggerController.play()
            }
            "com.jefferyforbes.flowdebugger.PAUSE",
            "com.tesco.says.flowdebugger.PAUSE",
            "com.tesco.says.action.PAUSE" -> {
                FlowDebuggerController.pause()
            }
            "com.jefferyforbes.flowdebugger.STOP",
            "com.tesco.says.flowdebugger.STOP",
            "com.tesco.says.action.STOP" -> {
                FlowDebuggerController.stop()
            }
            "com.jefferyforbes.flowdebugger.TOGGLE_TOUCH_BOUNDS",
            "com.tesco.says.flowdebugger.TOGGLE_TOUCH_BOUNDS",
            "com.tesco.says.action.TOGGLE_TOUCH_TARGETS" -> {
                FlowDebuggerController.toggleTouchTargetOverlay()
            }
            "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_ON",
            "com.tesco.says.flowdebugger.TOUCH_BOUNDS_ON" -> {
                FlowDebuggerController.setTouchTargetOverlayEnabled(true)
            }
            "com.jefferyforbes.flowdebugger.TOUCH_BOUNDS_OFF",
            "com.tesco.says.flowdebugger.TOUCH_BOUNDS_OFF" -> {
                FlowDebuggerController.setTouchTargetOverlayEnabled(false)
            }
            "com.jefferyforbes.flowdebugger.TOGGLE_LAYOUT_BOUNDS",
            "com.tesco.says.flowdebugger.TOGGLE_LAYOUT_BOUNDS",
            "com.tesco.says.action.TOGGLE_LAYOUT_BOUNDS" -> {
                FlowDebuggerController.toggleLayoutBounds()
            }
            "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_ON",
            "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_ON" -> {
                FlowDebuggerController.setLayoutBoundsEnabled(true)
            }
            "com.jefferyforbes.flowdebugger.LAYOUT_BOUNDS_OFF",
            "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_OFF" -> {
                FlowDebuggerController.setLayoutBoundsEnabled(false)
            }
            "com.jefferyforbes.flowdebugger.STEP_NEXT",
            "com.tesco.says.flowdebugger.STEP_NEXT" -> {
                FlowDebuggerController.stepNext()
            }
            "com.jefferyforbes.flowdebugger.STEP_PREV",
            "com.tesco.says.flowdebugger.STEP_PREV" -> {
                FlowDebuggerController.stepPrevious()
            }
            "com.jefferyforbes.flowdebugger.SET_DELAY",
            "com.tesco.says.flowdebugger.SET_DELAY" -> {
                val delaySec = intent.getIntExtra("delay", -1)
                if (delaySec > 0) {
                    FlowDebuggerController.setDelaySeconds(delaySec)
                }
            }
            "com.jefferyforbes.flowdebugger.AUDIT_LAYOUT",
            "com.tesco.says.flowdebugger.AUDIT_LAYOUT",
            "com.tesco.says.action.AUDIT_LAYOUT" -> {
                FlowDebuggerController.auditLayout()
            }
            "com.jefferyforbes.flowdebugger.HOT_RELOAD" -> {
                val rawPath = intent.getStringExtra("file") ?: FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH
                try {
                    val file = File(rawPath).canonicalFile
                    val allowedBase = File(DEFAULT_ALLOWED_TMP_DIR).canonicalFile
                    if (isPathWithinAllowedDirectory(file, allowedBase) && file.exists() && file.isFile) {
                        if (file.path == File(FlowDebuggerController.DEFAULT_HOT_RELOAD_PATH).canonicalPath) {
                            FlowDebuggerController.lastHotReloadModifiedMs = file.lastModified()
                        }
                        val content = file.readText()
                        FlowDebuggerController.loadManifestJson(content)
                    }
                } catch (_: Exception) {
                    // Best effort
                }
            }
            "com.jefferyforbes.flowdebugger.ACTION",
            "com.tesco.says.action.FLOW_DEBUGGER" -> {
                val action = (intent.getStringExtra("action") ?: "toggle").trim()
                val isPlayAction = action.equals("play", ignoreCase = true)
                val presetId = intent.getStringExtra("preset")
                if (!presetId.isNullOrBlank()) {
                    val preset = FlowDebuggerController.allPresets.value.firstOrNull {
                        it.id.equals(presetId, ignoreCase = true)
                    }
                    if (preset != null) {
                        FlowDebuggerController.loadPreset(preset, autoExecuteFirstStep = !isPlayAction)
                    }
                }

                if (intent.hasExtra("touch_bounds")) {
                    FlowDebuggerController.setTouchTargetOverlayEnabled(intent.getBooleanExtra("touch_bounds", false))
                }
                if (intent.hasExtra("layout_bounds")) {
                    FlowDebuggerController.setLayoutBoundsEnabled(intent.getBooleanExtra("layout_bounds", false))
                }

                val delaySec = intent.getIntExtra("delay", -1)
                if (delaySec > 0) {
                    FlowDebuggerController.setDelaySeconds(delaySec)
                }

                when (action.lowercase()) {
                    "open", "open_drawer" -> FlowDebuggerController.open()
                    "close", "close_drawer" -> FlowDebuggerController.close()
                    "toggle" -> FlowDebuggerController.toggle()
                    "play" -> FlowDebuggerController.play()
                    "pause" -> FlowDebuggerController.pause()
                    "stop" -> FlowDebuggerController.stop()
                    "next", "step_next" -> FlowDebuggerController.stepNext()
                    "prev", "step_prev" -> FlowDebuggerController.stepPrevious()
                    "set_delay" -> {
                        if (delaySec > 0) {
                            FlowDebuggerController.setDelaySeconds(delaySec)
                        }
                    }
                    "touch_bounds_on" -> FlowDebuggerController.setTouchTargetOverlayEnabled(true)
                    "touch_bounds_off" -> FlowDebuggerController.setTouchTargetOverlayEnabled(false)
                    "toggle_touch_bounds" -> FlowDebuggerController.toggleTouchTargetOverlay()
                    "layout_bounds_on" -> FlowDebuggerController.setLayoutBoundsEnabled(true)
                    "layout_bounds_off" -> FlowDebuggerController.setLayoutBoundsEnabled(false)
                    "toggle_layout_bounds" -> FlowDebuggerController.toggleLayoutBounds()
                    "audit_layout" -> FlowDebuggerController.auditLayout()
                }
            }
        }
    }
}
