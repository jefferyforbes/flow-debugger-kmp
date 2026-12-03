package com.jefferyforbes.flowdebugger.smoke

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.Text
import androidx.compose.material.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.jefferyforbes.flowdebugger.DesktopFlowDebugger
import com.jefferyforbes.flowdebugger.FlowDebuggerRegistry
import com.jefferyforbes.flowdebugger.controller.FlowDebuggerController
import com.jefferyforbes.flowdebugger.server.FlowDebuggerDevServer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlinx.coroutines.Dispatchers

/**
 * Self-contained headless Desktop Compose + DevServer smoke harness strictly in `desktopTest`
 * scope for CI and local autonomous crawl verification under `-Djava.awt.headless=true`.
 */
@OptIn(ExperimentalComposeUiApi::class)
object HeadlessDesktopSmokeHarness {

    internal data class HarnessConfig(
        val port: Int = 0,
        val portFile: Path? = null,
        val discoveryId: String = "desktop_smoke",
        val minTouchTargetDp: Int = 24,
        val violation: Boolean = false,
        val enableCrash: Boolean = false,
        val maxRuntimeSec: Int = 300
    )

    internal class HarnessSession(
        val handle: FlowDebuggerDevServer.Handle,
        private val scene: ImageComposeScene,
        private val timer: Timer,
        private val portFile: Path?
    ) : AutoCloseable {
        override fun close() {
            runOnEdtSync {
                timer.stop()
                runCatching { scene.close() }
            }
            FlowDebuggerRegistry.unregisterOwnerProvider(PROVIDER_KEY)
            DesktopFlowDebugger.resetForTesting()
            portFile?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("java.awt.headless", "true")
        val config = parseArgs(args)
        val latch = CountDownLatch(1)
        val session = startSession(config)
        val pid = ProcessHandle.current().pid()
        val shutdownHook = Thread {
            session.close()
            latch.countDown()
        }
        Runtime.getRuntime().addShutdownHook(shutdownHook)
        println("FLOW_DEBUGGER_DEVSERVER_READY port=${session.handle.port} pid=$pid")
        System.out.flush()
        try {
            latch.await(config.maxRuntimeSec.toLong().coerceAtLeast(1L), TimeUnit.SECONDS)
        } finally {
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
            session.close()
        }
    }

    internal fun startSession(config: HarnessConfig): HarnessSession {
        DesktopFlowDebugger.resetForTesting()
        lateinit var scene: ImageComposeScene
        lateinit var panel: SmokeHostPanel
        lateinit var timer: Timer
        var panelRef: SmokeHostPanel? = null
        runOnEdtSync {
            panel = SmokeHostPanel(
                scene = ImageComposeScene(
                    width = SmokeHostPanel.DEFAULT_WIDTH_PX,
                    height = SmokeHostPanel.DEFAULT_HEIGHT_PX,
                    density = Density(1f),
                    coroutineContext = Dispatchers.Main
                ) {
                    SmokeAppContent(
                        initialViolation = config.violation,
                        initialCrash = config.enableCrash,
                        onScreenChanged = { screen ->
                            panelRef?.name = when (screen) {
                                "details" -> "DesktopSmokeDetails"
                                "settings" -> "DesktopSmokeSettings"
                                else -> "DesktopSmokeHome"
                            }
                        }
                    )
                }.also { createdScene ->
                    scene = createdScene
                }
            )
            panelRef = panel
            panel.name = "DesktopSmokeHome"
            scene.render(System.nanoTime()).close()
            timer = Timer(RENDER_TICK_MS) {
                if (scene.hasInvalidations()) {
                    scene.render(System.nanoTime()).close()
                }
            }.apply {
                isRepeats = true
                start()
            }
        }
        FlowDebuggerRegistry.registerOwnersProvider(PROVIDER_KEY) { scene.semanticsOwners.toList() }
        DesktopFlowDebugger.init(
            rootComponent = panel,
            minTouchTargetDp = config.minTouchTargetDp,
            stepHandler = null,
            enableDevServer = false
        )
        when {
            config.violation -> FlowDebuggerController.updateScenarioState(scenarioId = "touch_violation")
            config.enableCrash -> FlowDebuggerController.updateScenarioState(scenarioId = "crash_probe")
        }
        val handle = DesktopFlowDebugger.startDevServer(
            port = config.port,
            discoveryId = config.discoveryId
        )
        config.portFile?.let { writePortFile(it, handle) }
        return HarnessSession(handle = handle, scene = scene, timer = timer, portFile = config.portFile)
    }

    internal fun parseArgs(args: Array<String>): HarnessConfig {
        var port = 0
        var portFile: Path? = null
        var discoveryId = "desktop_smoke"
        var minTouch = 24
        var violation = false
        var enableCrash = false
        var maxRuntimeSec = 300
        var idx = 0
        while (idx < args.size) {
            when (val arg = args[idx]) {
                "--port" -> {
                    port = args.getOrNull(++idx)?.toIntOrNull()?.coerceIn(0, 65535)
                        ?: error("Invalid or missing value for --port")
                }
                "--port-file" -> {
                    val raw = args.getOrNull(++idx)?.takeIf { it.isNotBlank() }
                        ?: error("Invalid or missing value for --port-file")
                    portFile = Path.of(raw)
                }
                "--discovery-id" -> {
                    discoveryId = args.getOrNull(++idx)?.takeIf { it.isNotBlank() }
                        ?: error("Invalid or missing value for --discovery-id")
                }
                "--min-touch" -> {
                    minTouch = args.getOrNull(++idx)?.toIntOrNull()?.coerceAtLeast(1)
                        ?: error("Invalid or missing value for --min-touch")
                }
                "--violation" -> violation = true
                "--enable-crash" -> enableCrash = true
                "--max-runtime-sec" -> {
                    maxRuntimeSec = args.getOrNull(++idx)?.toIntOrNull()?.coerceAtLeast(1)
                        ?: error("Invalid or missing value for --max-runtime-sec")
                }
                else -> error("Unknown HeadlessDesktopSmokeHarness option: $arg")
            }
            idx++
        }
        return HarnessConfig(
            port = port,
            portFile = portFile,
            discoveryId = discoveryId,
            minTouchTargetDp = minTouch,
            violation = violation,
            enableCrash = enableCrash,
            maxRuntimeSec = maxRuntimeSec
        )
    }

    private fun writePortFile(portFile: Path, handle: FlowDebuggerDevServer.Handle) {
        val parent = portFile.toAbsolutePath().parent
        if (parent != null) Files.createDirectories(parent)
        val payload = """{"port":${handle.port},"token":"${escapeJson(handle.token)}","pid":${ProcessHandle.current().pid()}}"""
        val tmpFile = parent?.resolve(".${portFile.fileName}.tmp") ?: Path.of("${portFile}.tmp")
        Files.writeString(tmpFile, payload, StandardCharsets.UTF_8)
        runCatching {
            Files.move(tmpFile, portFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.getOrElse {
            Files.move(tmpFile, portFile, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun escapeJson(raw: String): String =
        raw.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun runOnEdtSync(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            block()
        } else {
            SwingUtilities.invokeAndWait(block)
        }
    }

    @Composable
    private fun SmokeAppContent(
        initialViolation: Boolean,
        initialCrash: Boolean,
        onScreenChanged: (String) -> Unit
    ) {
        var currentScreen by remember { mutableStateOf("home") }
        var noteText by remember { mutableStateOf("") }
        val activeScenario by FlowDebuggerController.activeScenario.collectAsState()
        val violationActive = initialViolation || activeScenario == "touch_violation"
        val crashActive = initialCrash || activeScenario == "crash_probe"
        onScreenChanged(currentScreen)

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            when (currentScreen) {
                "home" -> {
                    Text(
                        text = "Screen: Home",
                        modifier = Modifier.testTag("lbl_screen_title")
                    )
                    Box(
                        modifier = Modifier
                            .size(width = 160.dp, height = 48.dp)
                            .testTag("btn_open_details")
                            .clickable { currentScreen = "details" }
                    ) {
                        Text("Open Details")
                    }
                    Box(
                        modifier = Modifier
                            .size(width = 160.dp, height = 48.dp)
                            .testTag("btn_open_settings")
                            .clickable { currentScreen = "settings" }
                    ) {
                        Text("Open Settings")
                    }
                }
                "details" -> {
                    Text(
                        text = "Screen: Details",
                        modifier = Modifier.testTag("lbl_screen_title")
                    )
                    TextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        modifier = Modifier
                            .size(width = 200.dp, height = 56.dp)
                            .testTag("txt_note")
                    )
                    Box(
                        modifier = Modifier
                            .size(width = 140.dp, height = 48.dp)
                            .testTag("btn_details_back")
                            .clickable { currentScreen = "home" }
                    ) {
                        Text("Back Home")
                    }
                }
                else -> {
                    Text(
                        text = "Screen: Settings",
                        modifier = Modifier.testTag("lbl_screen_title")
                    )
                    Box(
                        modifier = Modifier
                            .size(width = 140.dp, height = 48.dp)
                            .testTag("btn_settings_back")
                            .clickable { currentScreen = "home" }
                    ) {
                        Text("Back Home")
                    }
                    if (violationActive) {
                        Box(
                            modifier = Modifier
                                .size(16.dp)
                                .testTag("btn_tiny_violation")
                                .clickable { }
                        )
                    }
                    if (crashActive) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("btn_crash_probe")
                                .clickable { error("Simulated smoke crash") }
                        ) {
                            Text("Trigger Crash")
                        }
                    }
                }
            }
        }
    }

    private const val PROVIDER_KEY = "desktop_smoke"
    private const val RENDER_TICK_MS = 16
}
