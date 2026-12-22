package io.base14.scout.core

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.fail

/** OTLP/JSON sink that records every request on any path. */
internal class OtlpSink : AutoCloseable {
    val requests = AtomicInteger(0)

    /** The HTTP status every request gets; recorded whatever it is. */
    @Volatile var status = 200
    private val traces = CopyOnWriteArrayList<JsonElement>()
    private val logs = CopyOnWriteArrayList<JsonElement>()
    private val metrics = CopyOnWriteArrayList<JsonElement>()

    private val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            requests.incrementAndGet()
            val body = ex.requestBody.readBytes().decodeToString()
            when (ex.requestURI.path) {
                "/v1/traces" -> traces += Json.parseToJsonElement(body)
                "/v1/logs" -> logs += Json.parseToJsonElement(body)
                "/v1/metrics" -> metrics += Json.parseToJsonElement(body)
            }
            ex.sendResponseHeaders(status, -1)
            ex.close()
        }
        start()
    }

    val baseUrl = "http://127.0.0.1:${http.address.port}"

    fun spans(marker: String, name: String? = null): List<Map<String, String>> =
        records(traces, "spans").filter { it["marker"] == marker && (name == null || it["@name"] == name) }

    fun span(marker: String, name: String) = spans(marker, name).single()

    fun logs(marker: String): List<Map<String, String>> = records(logs, "logRecords").filter { it["marker"] == marker }

    fun metrics(marker: String): List<Map<String, String>> =
        records(metrics, "dataPoints").filter { it["marker"] == marker }

    fun awaitSpan(marker: String, name: String? = null) = await("span $name/$marker") { spans(marker, name).isNotEmpty() }
    fun awaitLog(marker: String) = await("log $marker") { records(logs, "logRecords").any { it["marker"] == marker } }
    fun awaitMetric(marker: String) = await("metric $marker") { records(metrics, "dataPoints").any { it["marker"] == marker } }

    /** Waits until no request has arrived for a full export interval. */
    fun settle() {
        var last = -1
        while (last != requests.get()) {
            last = requests.get()
            Thread.sleep(1_500)
        }
    }

    /** Fails if any request arrives within [ms] (counted from [since]). */
    fun assertQuietFor(ms: Long, since: Int = 0) {
        Thread.sleep(ms)
        assertEquals(since, requests.get(), "no OTLP request may be made while disabled")
    }

    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(50)
        }
        fail("timed out waiting for $what")
    }

    private fun records(payloads: List<JsonElement>, arrayKey: String): List<Map<String, String>> {
        val out = ArrayList<Map<String, String>>()
        fun walk(e: JsonElement) {
            when (e) {
                is JsonObject -> for ((k, v) in e) {
                    if (k == arrayKey && v is JsonArray) {
                        v.forEach { rec -> out += flatten(rec.jsonObject) }
                    } else {
                        walk(v)
                    }
                }
                is JsonArray -> e.forEach(::walk)
                else -> Unit
            }
        }
        payloads.forEach(::walk)
        return out
    }

    private fun flatten(rec: JsonObject): Map<String, String> {
        val m = HashMap<String, String>()
        for (field in listOf("name", "traceId", "spanId", "parentSpanId", "severityText")) {
            (rec[field] as? JsonPrimitive)?.let { m["@$field"] = it.content }
        }
        rec["body"]?.jsonObject?.values?.firstOrNull()?.let { m["@body"] = (it as? JsonPrimitive)?.content ?: it.toString() }
        rec["attributes"]?.jsonArray?.forEach { a ->
            val key = a.jsonObject["key"]!!.jsonPrimitive.content
            val v = a.jsonObject["value"]!!.jsonObject.values.first()
            m[key] = (v as? JsonPrimitive)?.content ?: v.toString()
        }
        return m
    }

    override fun close() = http.stop(0)
}
