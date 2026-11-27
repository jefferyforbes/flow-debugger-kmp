package com.jefferyforbes.flowdebugger.cli.compare.render

import com.jefferyforbes.flowdebugger.cli.ffmpeg.FfmpegColor
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.evidence.AtlasResolver
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Render stage: base canvas + per-step overlays (ffmpeg drawbox/drawtext port of render_overlays.py). */
internal object RenderStage {
    fun run(spec: CompareSpec) {
        CompareFiles.mkdirs(spec.outputDir)
        val ok = BaseCanvasRenderer.render(
            outputDir = spec.outputDir,
            spec = buildHeaderSpec(spec)
        )
        check(ok) { "base canvas render failed (is ffmpeg with drawtext available?)" }
        println("Saved base canvas to ${spec.outputDir}/base_canvas.png")

        val project = SafeJson.strOrNull(spec.raw["project"])
        val steps = resolveSteps(spec)
        val totalSteps = maxOf(spec.stepsCount, steps.size)
        for (i in 0 until totalSteps) {
            val step = steps.getOrNull(i) ?: buildDefaultStep(i)
            val screen = SafeJson.strOrNull(step["screen_name"])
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

    internal fun buildHeaderSpec(spec: CompareSpec): BaseCanvasRenderer.CanvasHeaderSpec =
        BaseCanvasRenderer.CanvasHeaderSpec(
            title = spec.rawString("title", "UI Verification & Side-by-Side Comparison"),
            subtitle = spec.rawString("subtitle", "Automated Visual Inspection Pipeline"),
            badgeText = spec.rawString("badge_text", "EMULATOR-5554 \u2022 VERIFIED"),
            brandAccent = FfmpegColor.parseToFfmpegColor(spec.rawString("brand_accent", "#003ADC")),
            beforeLabel = spec.rawString("before_label", "BEFORE (LEGACY BASELINE)"),
            afterLabel = spec.rawString("after_label", "AFTER (REFRESHED)")
        )

    internal fun resolveSteps(spec: CompareSpec): List<JsonObject?> =
        SafeJson.arrayOrNull(spec.raw["steps"])?.map { SafeJson.objOrNull(it) }.orEmpty()

    private fun CompareSpec.rawString(key: String, default: String): String =
        SafeJson.strOrNull(raw[key]) ?: default

    private fun buildDefaultStep(index: Int): JsonObject {
        return JsonObject(
            mapOf(
                "step_tag" to JsonPrimitive("STEP ${index + 1}"),
                "screen_name" to JsonPrimitive("Journey Step ${index + 1}")
            )
        )
    }
}
