@file:OptIn(ExperimentalForeignApi::class)

package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSThread
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIView
import platform.darwin.dispatch_get_main_queue
import platform.darwin.dispatch_sync
import platform.posix.memcpy

actual object PlatformScreenCapture {

    @Volatile
    internal var captureOverride: (() -> ScreenCaptureOutcome)? = null

    actual fun capturePng(): ScreenCaptureOutcome {
        captureOverride?.let { return it() }
        val view = PlatformDispatcher.currentRootViewOrNull() ?: IosLayoutAuditor.findKeyWindow()
            ?: return ScreenCaptureOutcome.Unsupported("No active iOS UIView or UIWindow available for capture.")

        return if (NSThread.isMainThread) {
            captureViewOnMain(view)
        } else {
            var outcome: ScreenCaptureOutcome = ScreenCaptureOutcome.Error("iOS main-queue capture did not complete.")
            dispatch_sync(dispatch_get_main_queue()) {
                outcome = captureViewOnMain(view)
            }
            outcome
        }
    }

    private fun captureViewOnMain(view: UIView): ScreenCaptureOutcome {
        val (widthPt, heightPt) = view.bounds.useContents { size.width to size.height }
        if (widthPt <= 0.0 || heightPt <= 0.0) {
            return ScreenCaptureOutcome.Unsupported("iOS root view has zero bounds (${widthPt}x$heightPt).")
        }
        val renderer = UIGraphicsImageRenderer(bounds = view.bounds)
        val image = renderer.imageWithActions { _ ->
            if (!view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = true)) {
                view.drawViewHierarchyInRect(view.bounds, afterScreenUpdates = false)
            }
        }
        val pngData: NSData = UIImagePNGRepresentation(image)
            ?: return ScreenCaptureOutcome.Error("UIImagePNGRepresentation returned null.")
        val bytes = nsDataToByteArray(pngData)
        val scale = view.contentScaleFactor.takeIf { it > 0.0 } ?: 1.0
        return ScreenCaptureOutcome.Captured(
            pngBytes = bytes,
            widthPx = (widthPt * scale).roundToInt().coerceAtLeast(1),
            heightPx = (heightPt * scale).roundToInt().coerceAtLeast(1)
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
