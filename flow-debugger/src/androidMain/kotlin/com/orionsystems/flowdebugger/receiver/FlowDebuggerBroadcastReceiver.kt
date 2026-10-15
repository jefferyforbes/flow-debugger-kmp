package com.orionsystems.flowdebugger.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.orionsystems.flowdebugger.controller.FlowDebuggerController
import java.io.File

class FlowDebuggerBroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return

        when (intent.action) {
            "com.orionsystems.flowdebugger.TOGGLE",
            "com.tesco.says.flowdebugger.TOGGLE",
            "com.tesco.says.action.TOGGLE_FLOW_DEBUGGER" -> {
                FlowDebuggerController.toggle()
            }
            "com.orionsystems.flowdebugger.TOGGLE_TOUCH_BOUNDS",
            "com.tesco.says.flowdebugger.TOGGLE_TOUCH_BOUNDS",
            "com.tesco.says.action.TOGGLE_TOUCH_TARGETS" -> {
                FlowDebuggerController.toggleTouchTargetOverlay()
            }
            "com.orionsystems.flowdebugger.TOUCH_BOUNDS_ON",
            "com.tesco.says.flowdebugger.TOUCH_BOUNDS_ON" -> {
                FlowDebuggerController.setTouchTargetOverlayEnabled(true)
            }
            "com.orionsystems.flowdebugger.TOUCH_BOUNDS_OFF",
            "com.tesco.says.flowdebugger.TOUCH_BOUNDS_OFF" -> {
                FlowDebuggerController.setTouchTargetOverlayEnabled(false)
            }
            "com.orionsystems.flowdebugger.TOGGLE_LAYOUT_BOUNDS",
            "com.tesco.says.flowdebugger.TOGGLE_LAYOUT_BOUNDS",
            "com.tesco.says.action.TOGGLE_LAYOUT_BOUNDS" -> {
                FlowDebuggerController.toggleLayoutBounds()
            }
            "com.orionsystems.flowdebugger.LAYOUT_BOUNDS_ON",
            "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_ON" -> {
                FlowDebuggerController.setLayoutBoundsEnabled(true)
            }
            "com.orionsystems.flowdebugger.LAYOUT_BOUNDS_OFF",
            "com.tesco.says.flowdebugger.LAYOUT_BOUNDS_OFF" -> {
                FlowDebuggerController.setLayoutBoundsEnabled(false)
            }
            "com.orionsystems.flowdebugger.STEP_NEXT",
            "com.tesco.says.flowdebugger.STEP_NEXT" -> {
                FlowDebuggerController.stepNext()
            }
            "com.orionsystems.flowdebugger.STEP_PREV",
            "com.tesco.says.flowdebugger.STEP_PREV" -> {
                FlowDebuggerController.stepPrevious()
            }
            "com.orionsystems.flowdebugger.AUDIT_LAYOUT",
            "com.tesco.says.flowdebugger.AUDIT_LAYOUT",
            "com.tesco.says.action.AUDIT_LAYOUT" -> {
                FlowDebuggerController.auditLayout()
            }
            "com.orionsystems.flowdebugger.HOT_RELOAD" -> {
                val filePath = intent.getStringExtra("file") ?: "/data/local/tmp/flows.json"
                try {
                    val content = File(filePath).readText()
                    FlowDebuggerController.loadManifestJson(content)
                } catch (_: Exception) {}
            }
            "com.orionsystems.flowdebugger.ACTION",
            "com.tesco.says.action.FLOW_DEBUGGER" -> {
                val action = intent.getStringExtra("action") ?: "toggle"
                when (action.lowercase()) {
                    "open" -> FlowDebuggerController.open()
                    "close" -> FlowDebuggerController.close()
                    "toggle" -> FlowDebuggerController.toggle()
                    "play" -> FlowDebuggerController.play()
                    "pause" -> FlowDebuggerController.pause()
                    "next" -> FlowDebuggerController.stepNext()
                    "prev" -> FlowDebuggerController.stepPrevious()
                    "touch_bounds_on" -> FlowDebuggerController.setTouchTargetOverlayEnabled(true)
                    "touch_bounds_off" -> FlowDebuggerController.setTouchTargetOverlayEnabled(false)
                    "toggle_touch_bounds" -> FlowDebuggerController.toggleTouchTargetOverlay()
                    "layout_bounds_on" -> FlowDebuggerController.setLayoutBoundsEnabled(true)
                    "layout_bounds_off" -> FlowDebuggerController.setLayoutBoundsEnabled(false)
                    "toggle_layout_bounds" -> FlowDebuggerController.toggleLayoutBounds()
                    "audit_layout" -> FlowDebuggerController.auditLayout()
                }

                if (intent.hasExtra("touch_bounds")) {
                    FlowDebuggerController.setTouchTargetOverlayEnabled(intent.getBooleanExtra("touch_bounds", false))
                }
                if (intent.hasExtra("layout_bounds")) {
                    FlowDebuggerController.setLayoutBoundsEnabled(intent.getBooleanExtra("layout_bounds", false))
                }

                val presetId = intent.getStringExtra("preset")
                if (!presetId.isNullOrBlank()) {
                    val preset = FlowDebuggerController.allPresets.value.firstOrNull {
                        it.id.equals(presetId, ignoreCase = true)
                    }
                    if (preset != null) {
                        FlowDebuggerController.loadPreset(preset)
                    }
                }

                val delaySec = intent.getIntExtra("delay", -1)
                if (delaySec > 0) {
                    FlowDebuggerController.setDelaySeconds(delaySec)
                }
            }
        }
    }
}
