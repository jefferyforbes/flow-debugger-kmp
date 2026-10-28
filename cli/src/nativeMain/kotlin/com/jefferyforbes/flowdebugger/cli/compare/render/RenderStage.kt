package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Render stage: base canvas + per-step overlays (ffmpeg drawbox/drawtext port of render_overlays.py). */
internal object RenderStage {
    fun run(spec: CompareSpec) {
        CompareFiles.mkdirs(spec.outputDir)
        val ok = BaseCanvasRenderer.render(
            outputDir = spec.outputDir,
            spec = BaseCanvasRenderer.CanvasHeaderSpec(
                title = spec.rawString("title", "UI Verification & Side-by-Side Comparison"),
                subtitle = spec.rawString("subtitle", "Automated Visual Inspection Pipeline"),
                badgeText = spec.rawString("badge_text", "EMULATOR-5554 \u2022 VERIFIED"),
                brandAccent = FfmpegColor.parseToFfmpegColor(spec.rawString("brand_accent", "#003ADC")),
                beforeLabel = spec.rawString("before_label", "BEFORE (LEGACY BASELINE)"),
                afterLabel = spec.rawString("after_label", "AFTER (REFRESHED)")
            )
        )
        check(ok) { "base canvas render failed (is ffmpeg with drawtext available?)" }
        println("Saved base canvas to ${spec.outputDir}/base_canvas.png")

        val project = spec.raw["project"]?.jsonPrimitive?.contentOrNull
        val steps = spec.raw["steps"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val totalSteps = maxOf(spec.stepsCount, steps.size)
        for (i in 0 until totalSteps) {
            val step = steps.getOrNull(i) ?: buildDefaultStep(i)
            val screen = step["screen_name"]?.jsonPrimitive?.contentOrNull
            val evidence = LayoutEvidence.summarize(spec.outputDir, i).toCalloutText()
            val atlas = screen?.let { AtlasResolver.resolveFile(it, project) }
            val overlayOk = StepOverlayRenderer.render(
                spec.outputDir,
                StepOverlayRenderer.StepOverlayInput(i, step, evidence, atlas)
            )
            check(overlayOk) { "overlay $i failed" }
            println("Saved step $i overlay to ${spec.outputDir}/overlay_step$i.png")
        }
    }

    private fun CompareSpec.rawString(key: String, default: String): String =
        raw[key]?.jsonPrimitive?.contentOrNull ?: default

    private fun buildDefaultStep(index: Int): JsonObject {
        return JsonObject(
            mapOf(
                "step_tag" to JsonPrimitive("STEP ${index + 1}"),
                "screen_name" to JsonPrimitive("Journey Step ${index + 1}")
            )
        )
    }
}
