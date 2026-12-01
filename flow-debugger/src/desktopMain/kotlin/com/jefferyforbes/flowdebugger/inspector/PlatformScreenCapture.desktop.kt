package com.jefferyforbes.flowdebugger.inspector

import com.jefferyforbes.flowdebugger.dispatch.PlatformDispatcher
import java.awt.Component
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

actual object PlatformScreenCapture {

    @Volatile
    internal var captureOverride: (() -> ScreenCaptureOutcome)? = null

    actual fun capturePng(): ScreenCaptureOutcome = capturePng(ScreenCaptureOptions())

    actual fun capturePng(options: ScreenCaptureOptions): ScreenCaptureOutcome {
        captureOverride?.let { return it() }
        val root = PlatformDispatcher.currentRootComponentOrNull() ?: DesktopLayoutAuditor.findActiveWindow()
            ?: return ScreenCaptureOutcome.Unsupported("No active Desktop window or root component registered.")
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) {
            return ScreenCaptureOutcome.Unsupported("Desktop root component has zero bounds (${width}x$height).")
        }
        val scale = options.clampedScale
        val targetW = (width * scale).toInt().coerceAtLeast(1)
        val targetH = (height * scale).toInt().coerceAtLeast(1)
        val imageType = if (options.format == CaptureFormat.JPEG) BufferedImage.TYPE_INT_RGB else BufferedImage.TYPE_INT_ARGB
        return runCatching {
            val image = renderComponentToImage(root, targetW, targetH, scale, imageType)
            val baos = ByteArrayOutputStream()
            val formatName = if (options.format == CaptureFormat.JPEG) "jpeg" else "png"
            val encoded = ImageIO.write(image, formatName, baos)
            if (!encoded) {
                return ScreenCaptureOutcome.Error("ImageIO $formatName encoder unavailable on this JVM.")
            }
            val actualFormat = if (options.format == CaptureFormat.JPEG) CaptureFormat.JPEG else CaptureFormat.PNG
            ScreenCaptureOutcome.Captured(baos.toByteArray(), targetW, targetH, actualFormat)
        }.getOrElse { err ->
            ScreenCaptureOutcome.Error(err.message ?: "Desktop screenshot capture failed.")
        }
    }

    private fun renderComponentToImage(
        root: Component,
        targetW: Int,
        targetH: Int,
        scale: Float,
        imageType: Int
    ): BufferedImage {
        val image = BufferedImage(targetW, targetH, imageType)
        val renderBlock = Runnable {
            val g2d = image.createGraphics()
            try {
                if (scale < 1.0f) {
                    g2d.scale(scale.toDouble(), scale.toDouble())
                }
                root.paintAll(g2d)
            } finally {
                g2d.dispose()
            }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            renderBlock.run()
        } else {
            SwingUtilities.invokeAndWait(renderBlock)
        }
        return image
    }
}
