package com.jefferyforbes.flowdebugger.inspector

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.Volatile

actual object PlatformScreenCapture {

    private const val MAIN_CAPTURE_TIMEOUT_MS = 2_000L

    @Volatile
    internal var captureOverride: (() -> ScreenCaptureOutcome)? = null

    actual fun capturePng(): ScreenCaptureOutcome = capturePng(ScreenCaptureOptions())

    actual fun capturePng(options: ScreenCaptureOptions): ScreenCaptureOutcome {
        captureOverride?.let { return it() }
        val activity = PlatformDispatcher.currentActivityOrNull()
            ?: return ScreenCaptureOutcome.Unsupported("No active Android Activity available for capture.")
        val window = activity.window
            ?: return ScreenCaptureOutcome.Unsupported("Active Activity has no Window.")
        val flags = window.attributes?.flags ?: 0
        if ((flags and WindowManager.LayoutParams.FLAG_SECURE) != 0) {
            return ScreenCaptureOutcome.Error("Window has FLAG_SECURE enabled; screenshot blocked.")
        }
        val decorView = window.decorView
            ?: return ScreenCaptureOutcome.Unsupported("Active Window has no decorView.")
        return captureDecorView(decorView, options)
    }

    private fun captureDecorView(decorView: View, options: ScreenCaptureOptions): ScreenCaptureOutcome {
        val mainLooper = runCatching { Looper.getMainLooper() }.getOrNull()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            return drawViewToPng(decorView, options)
        }
        var outcome: ScreenCaptureOutcome = ScreenCaptureOutcome.Error("Timed out awaiting Android main thread capture.")
        val latch = CountDownLatch(1)
        val posted = runCatching {
            Handler(mainLooper).post {
                try {
                    outcome = drawViewToPng(decorView, options)
                } finally {
                    latch.countDown()
                }
            }
        }.getOrDefault(false)
        if (!posted) {
            return ScreenCaptureOutcome.Error("Failed to post Android capture runnable to main looper.")
        }
        if (!latch.await(MAIN_CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            return ScreenCaptureOutcome.Error("Timed out awaiting Android decorView capture.")
        }
        return outcome
    }

    private fun drawViewToPng(decorView: View, options: ScreenCaptureOptions): ScreenCaptureOutcome {
        val width = decorView.width
        val height = decorView.height
        if (width <= 0 || height <= 0) {
            return ScreenCaptureOutcome.Unsupported("DecorView has zero bounds (${width}x$height).")
        }
        val scale = options.clampedScale
        val targetW = (width * scale).toInt().coerceAtLeast(1)
        val targetH = (height * scale).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            if (scale < 1.0f) {
                canvas.scale(scale, scale)
            }
            decorView.draw(canvas)
            val baos = ByteArrayOutputStream()
            val (compressFormat, quality) = resolveAndroidCompressFormat(options)
            if (!bitmap.compress(compressFormat, quality, baos)) {
                return ScreenCaptureOutcome.Error("Bitmap.compress ${options.format.wireName} failed.")
            }
            ScreenCaptureOutcome.Captured(baos.toByteArray(), targetW, targetH, options.format)
        } catch (t: Throwable) {
            ScreenCaptureOutcome.Error(t.message ?: "Android decorView capture failed.")
        } finally {
            bitmap.recycle()
        }
    }

    private fun resolveAndroidCompressFormat(options: ScreenCaptureOptions): Pair<Bitmap.CompressFormat, Int> =
        when (options.format) {
            CaptureFormat.PNG -> Bitmap.CompressFormat.PNG to 100
            CaptureFormat.JPEG -> Bitmap.CompressFormat.JPEG to options.clampedQuality
            CaptureFormat.WEBP -> {
                val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                fmt to options.clampedQuality
            }
        }
}
