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

    actual fun capturePng(): ScreenCaptureOutcome {
        captureOverride?.let { return it() }
        val root = PlatformDispatcher.currentRootComponentOrNull() ?: DesktopLayoutAuditor.findActiveWindow()
            ?: return ScreenCaptureOutcome.Unsupported("No active Desktop window or root component registered.")
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) {
            return ScreenCaptureOutcome.Unsupported("Desktop root component has zero bounds (${width}x$height).")
        }
        return runCatching {
            val image = renderComponentToImage(root, width, height)
            val baos = ByteArrayOutputStream()
            val encoded = ImageIO.write(image, "png", baos)
            if (!encoded) {
                return ScreenCaptureOutcome.Error("ImageIO PNG encoder unavailable on this JVM.")
            }
            ScreenCaptureOutcome.Captured(baos.toByteArray(), width, height)
        }.getOrElse { err ->
            ScreenCaptureOutcome.Error(err.message ?: "Desktop screenshot capture failed.")
        }
    }

    private fun renderComponentToImage(root: Component, width: Int, height: Int): BufferedImage {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val renderBlock = Runnable {
            val g2d = image.createGraphics()
            try {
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
