package com.jefferyforbes.flowdebugger.smoke

import androidx.compose.ui.ImageComposeScene
import java.awt.Dimension
import java.awt.Graphics
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import javax.swing.JPanel
import org.jetbrains.skia.EncodedImageFormat

/**
 * Headless-safe Swing host panel backed by a software Skia [ImageComposeScene] for Desktop
 * layout capture (`/v1/capture`) without an X11 display or AWT window.
 */
internal class SmokeHostPanel(
    private val scene: ImageComposeScene,
    panelWidth: Int = DEFAULT_WIDTH_PX,
    panelHeight: Int = DEFAULT_HEIGHT_PX
) : JPanel() {

    init {
        name = "DesktopSmokeApp"
        size = Dimension(panelWidth, panelHeight)
        preferredSize = Dimension(panelWidth, panelHeight)
        isOpaque = true
    }

    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val encoded = scene.render(System.nanoTime()).use { skiaImage ->
            skiaImage.encodeToData(EncodedImageFormat.PNG)?.use { it.bytes }
        } ?: return
        val buffered = ImageIO.read(ByteArrayInputStream(encoded)) ?: return
        g.drawImage(buffered, 0, 0, width.coerceAtLeast(1), height.coerceAtLeast(1), null)
    }

    companion object {
        const val DEFAULT_WIDTH_PX = 480
        const val DEFAULT_HEIGHT_PX = 800
    }
}
