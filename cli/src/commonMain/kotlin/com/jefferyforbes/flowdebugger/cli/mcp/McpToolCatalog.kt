package com.jefferyforbes.flowdebugger.cli.mcp

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Authoritative 15-tool MCP `tools/list` schema catalog for [FlowDebuggerMcpServer].
 */
internal object McpToolCatalog {

    private data class PropSpec(
        val name: String,
        val type: String = "string",
        val itemType: String? = null
    )

    fun buildToolsListResult(): JsonObject = buildJsonObject {
        put(
            "tools",
            buildJsonArray {
                add(typedToolDef("fd_status", "Query active screen, preset, overlays, and scenario state", strProps("driver", "device", "package")))
                add(
                    typedToolDef(
                        "fd_screen",
                        "Fetch compact semantic screen snapshot with actionable UiSelectors",
                        strProps("driver", "device", "package", "format") + listOf(
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("interactive_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_wait_for_idle",
                        "Wait deterministically for Compose settlement or screen/element conditions",
                        strProps(
                            "driver", "device", "package", "text", "gone_text", "test_tag",
                            "resource_id", "content_desc", "activity", "since_fingerprint", "format"
                        ) + listOf(
                            PropSpec("timeout_ms", "integer"),
                            PropSpec("min_quiet_frames", "integer"),
                            PropSpec("poll_interval_ms", "integer"),
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("exact_text", "boolean"),
                            PropSpec("screen_changed", "boolean"),
                            PropSpec("settled", "boolean"),
                            PropSpec("interactive_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_events",
                        "Query or clear in-process causal telemetry events (http, exception, navigation, frame_metrics, breadcrumb)",
                        strProps("driver", "device", "package", "kind") + listOf(
                            PropSpec("since_seq", "integer"),
                            PropSpec("limit", "integer"),
                            PropSpec("clear", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_env",
                        "Query or mutate runtime environment overrides (font_scale, dark_mode, rtl, orientation, recreate, reset)",
                        strProps("driver", "device", "package", "orientation") + listOf(
                            PropSpec("font_scale", "number"),
                            PropSpec("dark_mode", "boolean"),
                            PropSpec("rtl", "boolean"),
                            PropSpec("recreate", "boolean"),
                            PropSpec("reset", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_parity",
                        "Compare two DevServer endpoints (static screen or lockstep journey replay across Android/iOS/Desktop)",
                        strProps("token_a", "token_b", "manifest_path", "steps_json") + listOf(
                            PropSpec("port_a", "integer"),
                            PropSpec("port_b", "integer"),
                            PropSpec("min_touch_a", "integer"),
                            PropSpec("min_touch_b", "integer"),
                            PropSpec("assert", "boolean")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_act",
                        "Execute a UI action step (step_json, steps_json, or ref/element_id), await frame settlement, and return screen diff",
                        strProps(
                            "driver", "device", "package", "step_json", "steps_json",
                            "ref", "element_id", "action", "input_text", "direction", "format"
                        ) + listOf(
                            PropSpec("timeout_ms", "integer"),
                            PropSpec("min_quiet_frames", "integer"),
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("stop_on_failure", "boolean"),
                            PropSpec("settle_between_steps", "boolean"),
                            PropSpec("diff_only", "boolean"),
                            PropSpec("include_screenshot", "boolean"),
                            PropSpec("include_events", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_audit",
                        "Run layout, touch-target, accessibility, and optional SSIM visual diff audit (supports baseline diff, baseline_image, & format)",
                        strProps("driver", "device", "package", "baseline", "baseline_image", "candidate_image", "format") + listOf(
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("visual_threshold", "number")
                        )
                    )
                )
                add(typedToolDef("fd_overlay", "Toggle layout bounds or touch-target overlays", strProps("driver", "device", "package", "state", "type")))
                add(
                    typedToolDef(
                        "fd_capture",
                        "Capture annotated layout screenshot (set inline_image=true for MCP image content; supports scale & format=png|webp|jpeg)",
                        strProps("driver", "device", "package", "output_path", "banner", "format") + listOf(
                            PropSpec("inline_image", "boolean"),
                            PropSpec("scale", "number"),
                            PropSpec("quality", "integer")
                        )
                    )
                )
                add(typedToolDef("fd_push_manifest", "Hot-reload FlowManifest JSON to running target", strProps("driver", "device", "package", "manifest_path")))
                add(typedToolDef("fd_dispatch_step", "Execute a FlowStep JSON action (tap, input, scroll, assert)", strProps("driver", "device", "package", "step_json")))
                add(
                    typedToolDef(
                        "fd_playback",
                        "Control journey playback and session recording/test graduation (play, pause, stop, next, prev, toggle, preset, delay, record_start, record_stop, export_test)",
                        strProps("driver", "device", "package", "action", "preset_id", "test_name", "format", "output_path") + listOf(
                            PropSpec("delay_seconds", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_scenario",
                        "Set or clear active scenario, state toggles, and DevServer fault injection (offline, clock_offset_ms, http_overrides_json)",
                        strProps("driver", "device", "package", "scenario", "key", "value", "http_overrides_json") + listOf(
                            PropSpec("reset", "boolean"),
                            PropSpec("offline", "boolean"),
                            PropSpec("clock_offset_ms", "integer")
                        )
                    )
                )
                add(
                    typedToolDef(
                        "fd_crawl",
                        "Run autonomous UI semantics crawler and return state graph & violations (supports baseline diff, fault/config matrix, transition retries, & format)",
                        strProps("driver", "device", "package", "bundle_dir", "baseline", "format", "summary_out", "sarif_out", "fault_matrix", "config_matrix") + listOf(
                            PropSpec("max_states", "integer"),
                            PropSpec("max_depth", "integer"),
                            PropSpec("strength", "integer"),
                            PropSpec("min_touch_target", "integer"),
                            PropSpec("transition_retries", "integer"),
                            PropSpec("assert_touch", "boolean"),
                            PropSpec("assert_regressions", "boolean")
                        )
                    )
                )
            }
        )
    }

    private fun strProps(vararg names: String): List<PropSpec> = names.map { PropSpec(it, "string") }

    private fun typedToolDef(name: String, description: String, props: List<PropSpec>): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put(
            "inputSchema",
            buildJsonObject {
                put("type", "object")
                put(
                    "properties",
                    buildJsonObject {
                        for (prop in props) {
                            put(
                                prop.name,
                                buildJsonObject {
                                    put("type", prop.type)
                                    if (prop.itemType != null) {
                                        put("items", buildJsonObject { put("type", prop.itemType) })
                                    }
                                }
                            )
                        }
                    }
                )
            }
        )
    }
}
