package com.jefferyforbes.flowdebugger.ktor

import com.jefferyforbes.flowdebugger.faults.FaultRegistry
import com.jefferyforbes.flowdebugger.telemetry.TelemetryEventKind
import com.jefferyforbes.flowdebugger.telemetry.TelemetryRingBuffer
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.io.IOException
import kotlin.time.TimeSource

/**
 * Multiplatform Ktor [HttpClientEngine] decorator that enforces [FaultRegistry] offline
 * and HTTP route override rules while streaming HTTP telemetry to [TelemetryRingBuffer].
 */
class FlowDebuggerKtorEngine(
    private val delegate: HttpClientEngine,
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) : HttpClientEngineBase("flow-debugger-ktor") {

    override val config: HttpClientEngineConfig
        get() = delegate.config

    override val dispatcher: CoroutineDispatcher
        get() = delegate.dispatcher

    override val supportedCapabilities: Set<HttpClientEngineCapability<*>>
        get() = delegate.supportedCapabilities

    @OptIn(InternalAPI::class)
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val method = data.method.value.uppercase()
        val path = data.url.encodedPath.ifBlank { "/" }
        val mark = TimeSource.Monotonic.markNow()

        if (FaultRegistry.offlineMode) {
            recordHttp(method, path, statusCode = 0, durationMs = elapsedMs(mark), faultInjected = true, extra = mapOf("reason" to "offline_mode"))
            throw IOException("FlowDebugger simulated offline mode for $method $path")
        }

        val override = FaultRegistry.overrideFor(path, method)
        if (override != null) {
            return buildSyntheticResponse(data, method, path, override, mark)
        }

        return proceedAndRecord(data, method, path, mark)
    }

    override fun close() {
        super.close()
        delegate.close()
    }

    @OptIn(InternalAPI::class)
    private suspend fun buildSyntheticResponse(
        data: HttpRequestData,
        method: String,
        path: String,
        override: FaultRegistry.HttpFaultOverride,
        mark: TimeSource.Monotonic.ValueTimeMark
    ): HttpResponseData {
        if (override.delayMs > 0L) {
            delayFn(override.delayMs)
        }
        val bodyText = override.body ?: """{"error":"injected_fault","status":${override.statusCode}}"""
        val response = HttpResponseData(
            statusCode = HttpStatusCode.fromValue(override.statusCode),
            requestTime = GMTDate(),
            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            version = HttpProtocolVersion.HTTP_1_1,
            body = ByteReadChannel(bodyText.encodeToByteArray()),
            callContext = callContext()
        )
        recordHttp(method, path, statusCode = override.statusCode, durationMs = elapsedMs(mark), faultInjected = true)
        return response
    }

    @OptIn(InternalAPI::class)
    private suspend fun proceedAndRecord(
        data: HttpRequestData,
        method: String,
        path: String,
        mark: TimeSource.Monotonic.ValueTimeMark
    ): HttpResponseData = try {
        val response = delegate.execute(data)
        recordHttp(method, path, statusCode = response.statusCode.value, durationMs = elapsedMs(mark), faultInjected = false)
        response
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        recordHttp(
            method = method,
            path = path,
            statusCode = 0,
            durationMs = elapsedMs(mark),
            faultInjected = false,
            extra = mapOf("error" to (t.message ?: t::class.simpleName.orEmpty()))
        )
        throw t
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
}
