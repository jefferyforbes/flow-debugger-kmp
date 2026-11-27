package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.DeviceSetup
import com.jefferyforbes.flowdebugger.cli.compare.model.CompareSpec
import com.jefferyforbes.flowdebugger.cli.platform.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence

internal object JourneyRecorder {
    private data class RecordContext(
        val spec: CompareSpec,
        val adb: Adb,
        val assertTouch: Boolean,
        val minTouchTargetDp: Int = 48
    )

    fun run(
        spec: CompareSpec,
        modes: List<String>,
        assertTouch: Boolean = false,
        minTouchTargetDp: Int = 48
    ) {
        val adb = Adb(spec.serial)
        val context = RecordContext(spec, adb, assertTouch, minTouchTargetDp)
        CompareFiles.mkdirs(spec.outputDir)
        try {
            DeviceReadiness.ensureReady(adb)
            if (spec.setupDevice) DeviceSetup.apply(adb, spec.screenSize, spec.screenDensity)
            for (mode in modes) recordMode(context, mode)
        } finally {
            if (spec.setupDevice) DeviceSetup.reset(adb)
        }
    }

    private fun recordMode(context: RecordContext, mode: String) {
        val spec = context.spec
        val adb = context.adb
        println("Recording mode: $mode")
        val driver = StepDriver(spec, adb, mode)
        val frames = mutableListOf<String>()
        val out = "${spec.outputDir}/journey_$mode.mp4"
        driver.prepare()
        for (step in 0 until spec.stepsCount) {
            driver.goTo(step)
            val png = "${spec.outputDir}/step_${mode}_$step.png"
            check(StableCapture.capture(adb, png)) { "screencap failed for step $step" }
            println("Captured $png")
            CaptureSanity.check(png)
            frames += png
            val violations = LayoutEvidence.capture(spec, mode, step, context.minTouchTargetDp)
            if (context.assertTouch && violations != null && violations > 0) {
                error("$violations touch-target violations at $mode step $step")
            }
        }
        if (spec.captureMode == "screenrecord") {
            driver.rewindToStart()
            val chunks = ScreenRecorder.record(adb, spec, mode) {
                spec.startBroadcast?.takeIf { it.isNotBlank() }?.let { adb.broadcast(it) }
            }
            if (chunks.isNotEmpty()) {
                JourneyEncoder.concatVideos(chunks, out)
            } else {
                JourneyEncoder.encode(frames, spec.stepDuration, out)
            }
        } else {
            JourneyEncoder.encode(frames, spec.stepDuration, out)
        }
    }
}
