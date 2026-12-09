package com.jefferyforbes.flowdebugger.okhttp

import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import kotlin.time.TimeSource

/**
 * Drop-in OkHttp [Interceptor] that enforces [FaultRegistry] offline/override rules
 * and streams sanitized HTTP telemetry events into [TelemetryRingBuffer].
 */
class FlowDebuggerOkHttpInterceptor(
    private val sleepFn: (Long) -> Unit = Thread::sleep
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath
        val method = request.method.uppercase()
        val mark = TimeSource.Monotonic.markNow()

        if (FaultRegistry.offlineMode) {
            recordHttp(method, path, statusCode = 0, durationMs = elapsedMs(mark), faultInjected = true, extra = mapOf("reason" to "offline_mode"))
            throw IOException("FlowDebugger simulated offline mode for $method $path")
        }

        val override = FaultRegistry.overrideFor(path, method)
        if (override != null) {
            return buildSyntheticResponse(request, method, path, override, mark)
        }

        return proceedAndRecord(chain, request, method, path, mark)
    }

    private fun buildSyntheticResponse(
        request: Request,
        method: String,
        path: String,
        override: FaultRegistry.HttpFaultOverride,
        mark: TimeSource.Monotonic.ValueTimeMark
    ): Response {
        if (override.delayMs > 0L) {
            try {
                sleepFn(override.delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val bodyText = override.body ?: """{"error":"injected_fault","status":${override.statusCode}}"""
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(override.statusCode)
            .message("FlowDebugger Fault ${override.statusCode}")
            .body(bodyText.toResponseBody(JSON_MEDIA_TYPE))
            .build()
        recordHttp(method, path, statusCode = override.statusCode, durationMs = elapsedMs(mark), faultInjected = true)
        return response
    }

    private fun proceedAndRecord(
        chain: Interceptor.Chain,
        request: Request,
        method: String,
        path: String,
        mark: TimeSource.Monotonic.ValueTimeMark
    ): Response = try {
        val response = chain.proceed(request)
        recordHttp(method, path, statusCode = response.code, durationMs = elapsedMs(mark), faultInjected = false)
        response
    } catch (ioe: IOException) {
        recordHttp(
            method = method,
            path = path,
            statusCode = 0,
            durationMs = elapsedMs(mark),
            faultInjected = false,
            extra = mapOf("error" to (ioe.message ?: ioe::class.simpleName.orEmpty()))
        )
        throw ioe
    }

    private fun recordHttp(
        method: String,
        path: String,
        statusCode: Int,
        durationMs: Long,
        faultInjected: Boolean,
        extra: Map<String, String> = emptyMap()
    ) {
        val attrs = LinkedHashMap<String, String>(2 + extra.size)
        attrs["method"] = method
        attrs["path"] = path
        attrs.putAll(extra)
        TelemetryRingBuffer.record(
            kind = TelemetryEventKind.Http,
            name = "$method $path",
            statusCode = statusCode,
            durationMs = durationMs,
            faultInjected = faultInjected,
            attributes = attrs
        )
    }

    private fun elapsedMs(mark: TimeSource.Monotonic.ValueTimeMark): Long =
        mark.elapsedNow().inWholeMilliseconds

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
