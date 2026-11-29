package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.adb.Adb
import com.jefferyforbes.flowdebugger.cli.adb.AdbAuditClient
import com.jefferyforbes.flowdebugger.cli.adb.AdbCaptureGuard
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
        val out = "${spec.outputDir}/journey_$mode.mp4"
        val auditClient = AdbAuditClient(adb)
        AdbCaptureGuard.withSuppressedPullTab(auditClient, spec.packageName, suppress = true, ttlMs = 30_000L) {
            driver.prepare()
            val frames = captureAllSteps(context, driver, mode, auditClient)
            encodeRecordedOutput(context, driver, mode, frames, out, auditClient)
        }
    }

    private fun captureAllSteps(
        context: RecordContext,
        driver: StepDriver,
        mode: String,
        auditClient: AdbAuditClient
    ): List<String> {
        val frames = mutableListOf<String>()
        val spec = context.spec
        val pkg = spec.packageName
        for (step in 0 until spec.stepsCount) {
            if (!pkg.isNullOrBlank()) {
                auditClient.sendOrderedSuppressUi(pkg, "journey_${mode}_$step", ttlMs = 30_000L)
            }
            driver.goTo(step)
            val png = "${spec.outputDir}/step_${mode}_$step.png"
            check(StableCapture.capture(context.adb, png)) {
                val err = StableCapture.lastTransportError?.message
                if (err != null) "screencap failed for step $step: $err" else "screencap failed for step $step"
            }
            println("Captured $png")
            CaptureSanity.check(png)
            frames += png
            val violations = LayoutEvidence.capture(spec, mode, step, context.minTouchTargetDp)
            if (context.assertTouch && violations != null && violations > 0) {
                error("$violations touch-target violations at $mode step $step")
            }
        }
        return frames
    }

    private fun encodeRecordedOutput(
        context: RecordContext,
        driver: StepDriver,
        mode: String,
        frames: List<String>,
        out: String,
        auditClient: AdbAuditClient
    ) {
        val spec = context.spec
        if (spec.captureMode != "screenrecord") {
            JourneyEncoder.encode(frames, spec.stepDuration, out)
            return
        }
        val pkg = spec.packageName
        if (!pkg.isNullOrBlank()) {
            auditClient.sendOrderedSuppressUi(pkg, "journey_${mode}_record", ttlMs = 30_000L)
        }
        driver.rewindToStart()
        val chunks = ScreenRecorder.record(context.adb, spec, mode) {
            spec.startBroadcast?.takeIf { it.isNotBlank() }?.let { context.adb.broadcast(it) }
        }
        if (chunks.isNotEmpty()) {
            JourneyEncoder.concatVideos(chunks, out)
        } else {
            JourneyEncoder.encode(frames, spec.stepDuration, out)
        }
    }
}
