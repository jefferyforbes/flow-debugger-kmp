package com.jefferyforbes.flowdebugger.okhttp.fixtures

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Standalone reusable fake [Interceptor.Chain] for testing OkHttp interceptors without network sockets.
 */
class FakeOkHttpChain(
    private val req: Request,
    private val responseCode: Int = 200,
    private val throwError: IOException? = null
) : Interceptor.Chain {
    override fun request(): Request = req

    override fun proceed(request: Request): Response {
        throwError?.let { throw it }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(responseCode)
            .message("OK")
            .body("{}".toResponseBody("application/json".toMediaType()))
            .build()
    }

    override fun call(): Call = error("unused")
    override fun connection(): Connection? = null
    override fun connectTimeoutMillis(): Int = 1000
    override fun readTimeoutMillis(): Int = 1000
    override fun writeTimeoutMillis(): Int = 1000
    override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
}
