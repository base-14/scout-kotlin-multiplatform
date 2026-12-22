package io.base14.scout.core.export

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.data.SpanData
import io.opentelemetry.kotlin.tracing.export.SpanExporter

class ScoutOtlpJsonSpanExporter(
    endpoint: String,
    private val extraHeaders: Map<String, String>,
    private val httpClient: HttpClient,
    private val debug: Boolean,
    private val maxRetries: Int,
    /** Checked before every upload; false (RUM disabled) fails the batch without a request. */
    private val exportAllowed: () -> Boolean,
    /** Told whether each upload reached the collector. */
    private val onExported: (Boolean) -> Unit,
) : SpanExporter {
    /** The constructor as released before [onExported]; it keeps that signature. */
    constructor(
        endpoint: String,
        extraHeaders: Map<String, String>,
        httpClient: HttpClient,
        debug: Boolean = false,
        maxRetries: Int = 0,
        exportAllowed: () -> Boolean = { true },
    ) : this(endpoint, extraHeaders, httpClient, debug, maxRetries, exportAllowed, {})

    private val url = endpoint.trimEnd('/') + "/v1/traces"

    /** As [onExported], with the spans of the upload. */
    internal var onSpansExported: ((List<SpanData>, Boolean) -> Unit)? = null

    override suspend fun export(telemetry: List<SpanData>): OperationResultCode {
        if (telemetry.isEmpty()) return OperationResultCode.Success
        if (!exportAllowed()) {
            if (debug) println("SCOUTDBG spans n=${telemetry.size} not sent: disabled")
            return OperationResultCode.Failure
        }
        val body = OtlpJsonSerializer.serialize(telemetry)
        var attempt = 0
        while (attempt <= maxRetries.coerceAtLeast(0)) {
            val ok = try {
                val response: HttpResponse = httpClient.post(url) {
                    contentType(ContentType.Application.Json)
                    extraHeaders.forEach { (k, v) -> header(k, v) }
                    setBody(body)
                }
                if (debug) println("SCOUTDBG spans n=${telemetry.size} -> $url status=${response.status.value}")
                response.status.value in 200..299
            } catch (t: Throwable) {
                if (debug) println("SCOUTDBG spans n=${telemetry.size} -> $url EXCEPTION ${t::class.simpleName}: ${t.message}")
                false
            }
            if (ok) {
                onExported(true)
                onSpansExported?.let { runCatching { it(telemetry, true) } }
                return OperationResultCode.Success
            }
            attempt++
        }
        onExported(false)
        onSpansExported?.let { runCatching { it(telemetry, false) } }
        return OperationResultCode.Failure
    }

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode {
        httpClient.close()
        return OperationResultCode.Success
    }
}
