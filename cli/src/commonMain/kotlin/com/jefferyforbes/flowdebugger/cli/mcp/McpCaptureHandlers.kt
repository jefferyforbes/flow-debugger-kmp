package com.jefferyforbes.flowdebugger.cli.mcp

import com.jefferyforbes.flowdebugger.cli.CliRuntime
import com.jefferyforbes.flowdebugger.cli.SafeJson
import com.jefferyforbes.flowdebugger.cli.platform.CliArtifactPaths
import com.jefferyforbes.flowdebugger.cli.transport.CliDevServerBridge
import com.jefferyforbes.flowdebugger.cli.transport.DevServerClient
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Screenshot capture and inline image extraction handlers for [FlowDebuggerMcpServer].
 */
internal object McpCaptureHandlers {

    private const val MAX_INLINE_IMAGE_BYTES = 2 * 1024 * 1024

    private data class CaptureToolArgs(
        val explicitOutPath: String?,
        val wantInline: Boolean,
        val scale: Float?,
        val format: String?,
        val quality: Int?,
        val banner: String?
    )

    private fun parseCaptureToolArgs(args: JsonObject): CaptureToolArgs = CaptureToolArgs(
        explicitOutPath = SafeJson.strOrNull(args["output_path"])?.takeIf { it.isNotBlank() },
        wantInline = McpArgs.isTruthy(args["inline_image"]),
        scale = McpArgs.float(args, "scale"),
        format = SafeJson.strOrNull(args["format"])?.trim()?.lowercase(),
        quality = McpArgs.int(args, "quality"),
        banner = SafeJson.strOrNull(args["banner"])
    )

    fun executeCaptureTool(
        driver: String,
        device: String?,
        pkg: String?,
        args: JsonObject,
        seq: Int
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val capArgs = parseCaptureToolArgs(args)
        val endpoint = CliDevServerBridge.tryResolveForSimctlOrDevServer(driver, device, pkg)
        if (endpoint != null && capArgs.banner == null) {
            tryCaptureViaDevServer(endpoint, capArgs, seq, propagateErrors = driver == "devserver")?.let { return it }
        }
        if (driver == "devserver" && endpoint == null) {
            return FlowDebuggerMcpServer.ToolExecutionResult(false, "No active DevServer endpoint found")
        }
        return captureViaCliFallback(driver, device, pkg, capArgs, seq)
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun extractReplyWithOptionalImage(ok: Boolean, body: String): FlowDebuggerMcpServer.ToolExecutionResult {
        val obj = SafeJson.parseObjectOrNull(body) ?: return FlowDebuggerMcpServer.ToolExecutionResult(ok, body)
        val topB64 = SafeJson.strOrNull(obj["screenshot_base64"])?.takeIf { it.isNotBlank() }
        if (topB64 != null) {
            val mime = SafeJson.strOrNull(obj["screenshot_mime_type"]) ?: "image/png"
            val stripped = stripInlineScreenshotField(obj).toString()
            return buildInlineImageResult(ok, stripped, topB64, mime)
        }
        val nestedResult = SafeJson.objOrNull(obj["result"]) ?: return FlowDebuggerMcpServer.ToolExecutionResult(ok, body)
        val nestedB64 = SafeJson.strOrNull(nestedResult["screenshot_base64"])?.takeIf { it.isNotBlank() }
            ?: return FlowDebuggerMcpServer.ToolExecutionResult(ok, body)
        val mime = SafeJson.strOrNull(nestedResult["screenshot_mime_type"]) ?: "image/png"
        val updated = JsonObject(obj + ("result" to stripInlineScreenshotField(nestedResult))).toString()
        return buildInlineImageResult(ok, updated, nestedB64, mime)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun tryCaptureViaDevServer(
        endpoint: DevServerClient.EndpointConfig,
        capArgs: CaptureToolArgs,
        seq: Int,
        propagateErrors: Boolean = false
    ): FlowDebuggerMcpServer.ToolExecutionResult? {
        val reply = DevServerClient.capturePng(
            endpoint = endpoint,
            options = DevServerClient.CaptureOptions(
                bounds = true,
                touch = true,
                keepOverlays = false,
                minTouchTargetDp = 48,
                keepPullTab = false,
                scale = capArgs.scale,
                format = capArgs.format,
                quality = capArgs.quality
            )
        )
        if (reply.statusCode !in 200..299) {
            if (!propagateErrors) return null
            val detail = (reply.error ?: reply.body).ifBlank { "no response body" }
            return FlowDebuggerMcpServer.ToolExecutionResult(
                false,
                "DevServer /v1/capture failed (HTTP ${reply.statusCode}): $detail"
            )
        }
        val obj = SafeJson.parseObjectOrNull(reply.body) ?: return if (propagateErrors) {
            FlowDebuggerMcpServer.ToolExecutionResult(false, "DevServer /v1/capture returned invalid JSON")
        } else {
            null
        }
        val base64 = SafeJson.strOrNull(obj["data"])?.takeIf { it.isNotBlank() } ?: return if (propagateErrors) {
            FlowDebuggerMcpServer.ToolExecutionResult(false, "DevServer /v1/capture response missing image data")
        } else {
            null
        }
        return buildCaptureSuccessResult(obj, base64, capArgs, seq)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun buildCaptureSuccessResult(
        obj: JsonObject,
        base64: String,
        capArgs: CaptureToolArgs,
        seq: Int
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val mimeType = SafeJson.strOrNull(obj["mime_type"]) ?: "image/png"
        val ext = SafeJson.strOrNull(obj["format"]) ?: "png"
        val outPath = resolveCaptureOutPath(capArgs, seq, ext)
        val decoded = runCatching { Base64.decode(base64) }.getOrNull()
        if (decoded == null || decoded.isEmpty()) {
            return FlowDebuggerMcpServer.ToolExecutionResult(
                false,
                "DevServer /v1/capture returned invalid or empty base64 image payload"
            )
        }
        val writeErr = writeDecodedCaptureIfNeeded(outPath, decoded)
        if (writeErr != null) {
            return FlowDebuggerMcpServer.ToolExecutionResult(false, writeErr)
        }
        val inlineData = selectInlineCaptureData(capArgs.wantInline, decoded, base64)
        val location = outPath?.let { " at $it" }.orEmpty()
        return FlowDebuggerMcpServer.ToolExecutionResult(
            true,
            "Captured $ext screenshot$location (${decoded.size} bytes)",
            inlineData,
            mimeType
        )
    }

    private fun resolveCaptureOutPath(capArgs: CaptureToolArgs, seq: Int, ext: String): String? =
        capArgs.explicitOutPath ?: CliArtifactPaths.mcpFile("mcp_capture_$seq.$ext").takeIf { !capArgs.wantInline }

    private fun writeDecodedCaptureIfNeeded(outPath: String?, decoded: ByteArray): String? {
        if (outPath == null) return null
        val (wrote, err) = McpFileWriter.writeBytes(outPath, decoded)
        return if (wrote) null else (err ?: "Failed to write screenshot to '$outPath'")
    }

    private fun selectInlineCaptureData(wantInline: Boolean, decoded: ByteArray, base64: String): String? =
        if (wantInline && decoded.size <= MAX_INLINE_IMAGE_BYTES) base64 else null

    @OptIn(ExperimentalEncodingApi::class)
    private fun captureViaCliFallback(
        driver: String,
        device: String?,
        pkg: String?,
        capArgs: CaptureToolArgs,
        seq: Int
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val outPath = capArgs.explicitOutPath ?: CliArtifactPaths.mcpFile("mcp_capture_$seq.png")
        val cmdArgs = mutableListOf("-o", outPath)
        capArgs.banner?.let { cmdArgs.addAll(listOf("-b", it)) }
        val (ok, msg) = FlowDebuggerMcpServer.executeCliTool("capture", driver, device, pkg, cmdArgs)
        val pngBase64 = if (ok && capArgs.wantInline) {
            CliRuntime.readFileBytes(outPath)
                ?.takeIf { it.isNotEmpty() && it.size <= MAX_INLINE_IMAGE_BYTES }
                ?.let { Base64.encode(it) }
        } else {
            null
        }
        val text = if (ok) "Captured screenshot at $outPath\n$msg" else msg
        return FlowDebuggerMcpServer.ToolExecutionResult(ok, text, pngBase64)
    }

    private fun stripInlineScreenshotField(obj: JsonObject): JsonObject =
        JsonObject(obj.filterKeys { it != "screenshot_base64" } + ("screenshot_attached" to JsonPrimitive(true)))

    @OptIn(ExperimentalEncodingApi::class)
    private fun buildInlineImageResult(
        ok: Boolean,
        stripped: String,
        b64: String,
        mime: String
    ): FlowDebuggerMcpServer.ToolExecutionResult {
        val decodedLen = runCatching { Base64.decode(b64).size }.getOrDefault(0)
        val validB64 = if (decodedLen in 1..MAX_INLINE_IMAGE_BYTES) b64 else null
        return FlowDebuggerMcpServer.ToolExecutionResult(ok, stripped, validB64, mime)
    }
}
