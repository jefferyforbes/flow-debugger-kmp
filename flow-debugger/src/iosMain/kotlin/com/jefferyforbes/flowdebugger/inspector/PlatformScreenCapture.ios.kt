@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.NSThread
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIView
import platform.posix.memcpy

actual object PlatformScreenCapture {

    @Volatile
    internal var captureOverride: (() -> ScreenCaptureOutcome)? = null

    actual fun capturePng(): ScreenCaptureOutcome = capturePng(ScreenCaptureOptions())

    actual fun capturePng(options: ScreenCaptureOptions): ScreenCaptureOutcome {
        captureOverride?.let { return it() }
        if (!NSThread.isMainThread && NSBundle.mainBundle.bundleIdentifier == null) {
            return ScreenCaptureOutcome.Unsupported(
                "iOS screenshot capture requires the main thread or an active UIKit app bundle."
            )
        }
        return PlatformDispatcher.runOnMainSyncIfAppBundle {
            val view = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
                ?: return@runOnMainSyncIfAppBundle ScreenCaptureOutcome.Unsupported(
                    "No active iOS UIView or UIWindow available for capture."
                )
            captureViewOnMain(view, options)
        }
    }

    private fun captureViewOnMain(view: UIView, options: ScreenCaptureOptions): ScreenCaptureOutcome {
        val (widthPt, heightPt) = view.bounds.useContents { size.width to size.height }
        if (widthPt <= 0.0 || heightPt <= 0.0) {
            return ScreenCaptureOutcome.Unsupported("iOS root view has zero bounds (${widthPt}x$heightPt).")
        }
        val baseScale = view.contentScaleFactor.takeIf { it > 0.0 } ?: 1.0
        val effectiveScale = (baseScale * options.clampedScale.toDouble()).coerceAtLeast(0.5)
        val rendererFormat = UIGraphicsImageRendererFormat.defaultFormat().apply {
            scale = effectiveScale
        }
        val renderer = UIGraphicsImageRenderer(bounds = view.bounds, format = rendererFormat)
        val image = renderer.imageWithActions { _ ->
            if (!view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = true)) {
                view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = false)
            }
        }
        val actualFormat = if (options.format == CaptureFormat.JPEG) CaptureFormat.JPEG else CaptureFormat.PNG
        val data: NSData = when (actualFormat) {
            CaptureFormat.JPEG -> UIImageJPEGRepresentation(image, options.clampedQuality / 100.0)
            else -> UIImagePNGRepresentation(image)
        } ?: return ScreenCaptureOutcome.Error("iOS image encoding returned null.")
        val bytes = nsDataToByteArray(data)
        return ScreenCaptureOutcome.Captured(
            pngBytes = bytes,
            widthPx = (widthPt * effectiveScale).roundToInt().coerceAtLeast(1),
            heightPx = (heightPt * effectiveScale).roundToInt().coerceAtLeast(1),
            format = actualFormat
        )
    }

    private fun nsDataToByteArray(data: NSData): ByteArray {
        val length = data.length.toInt()
        if (length <= 0) return ByteArray(0)
        val out = ByteArray(length)
        val src = data.bytes ?: return ByteArray(0)
        out.usePinned { pinned ->
            memcpy(pinned.addressOf(0), src, data.length)
        }
        return out
    }
}
