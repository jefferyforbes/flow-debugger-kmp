package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.compare.CompareSpec
import com.jefferyforbes.flowdebugger.cli.compare.evidence.CompareFiles
import com.jefferyforbes.flowdebugger.cli.compare.evidence.LayoutEvidence

internal object JourneyRecorder {
    fun run(
        spec: CompareSpec,
        modes: List<String>,
        assertTouch: Boolean = false,
        minTouchTargetDp: Int = 48
    ) {
        val adb = Adb(spec.serial)
        CompareFiles.mkdirs(spec.outputDir)
        try {
            DeviceReadiness.ensureReady(adb)
            if (spec.setupDevice) DeviceSetup.apply(adb, spec.screenSize, spec.screenDensity)
            for (mode in modes) recordMode(spec, adb, mode, assertTouch, minTouchTargetDp)
        } finally {
            if (spec.setupDevice) DeviceSetup.reset(adb)
        }
    }

    private fun recordMode(
        spec: CompareSpec,
        adb: Adb,
        mode: String,
        assertTouch: Boolean,
        minTouchTargetDp: Int = 48
    ) {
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
            val violations = LayoutEvidence.capture(spec.outputDir, mode, step, spec.packageName, spec.serial, minTouchTargetDp)
            if (assertTouch && violations != null && violations > 0) error("$violations touch-target violations at $mode step $step")
        }
        if (spec.captureMode == "screenrecord") {
            driver.goTo(0)
            val chunks = ScreenRecorder.record(adb, mode, (spec.stepsCount * spec.stepDuration).toInt(), spec.outputDir) {
                spec.startBroadcast?.let { adb.run("shell", "am", "broadcast", "-a", it) }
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
