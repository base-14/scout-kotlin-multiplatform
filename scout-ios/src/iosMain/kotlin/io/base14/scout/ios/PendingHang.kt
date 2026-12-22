package io.base14.scout.ios

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A hang the watchdog saw that hasn't ended yet: reported when the main thread answers again,
 * with how long it lasted. Saved while it lasts, so a hang the app doesn't survive (the OS's
 * watchdog or the user kills it) is reported on a later launch, up to when it was last seen.
 *
 * Stored under three keys: [STORE_KEY] holds the hang, written once; [SEEN_KEY] when it was
 * last seen hung (`<start>:<seen>`), rewritten every poll; [PREVIOUS_KEY] the hangs not yet
 * reported: those earlier runs didn't survive, and ended ones ([recovered]) whose report isn't
 * exported yet. Each is kept until its report is out (a launch can also start disabled).
 */
internal data class PendingHang(
    /** When the main thread last answered before the hang, epoch milliseconds. */
    val startMillis: Long,
    /** When the watchdog last saw it still hung, epoch milliseconds. */
    val lastSeenMillis: Long,
    val stack: String,
    val binaryImagesJson: String?,
    val screenName: String?,
    /** The process that hung, which ties it to that process's death. */
    val pid: Int? = null,
    /** How long it had lasted when the watchdog saw it (its threshold plus up to one poll). */
    val detectionMs: Long? = null,
    /** It ended (the main thread answered); kept only until its report is exported. */
    val recovered: Boolean = false,
) {
    val durationMs: Long get() = lastSeenMillis - startMillis

    fun encode(): String = toJson().toString()

    /** The value for [SEEN_KEY]. */
    fun seenValue(): String = "$startMillis:$lastSeenMillis"

    /** This hang, last seen as [seenValue] says when that value is this hang's. */
    fun withSeen(seenValue: String?): PendingHang {
        val parts = seenValue?.split(':') ?: return this
        if (parts.size != 2 || parts[0].toLongOrNull() != startMillis) return this
        val seen = parts[1].toLongOrNull() ?: return this
        return if (seen > lastSeenMillis) copy(lastSeenMillis = seen) else this
    }

    private fun toJson(): JsonObject =
        buildJsonObject {
            put("start", startMillis)
            put("seen", lastSeenMillis)
            put("stack", stack)
            binaryImagesJson?.let { put("images", it) }
            screenName?.let { put("screen", it) }
            pid?.let { put("pid", it) }
            detectionMs?.let { put("detected", it) }
            if (recovered) put("recovered", true)
        }

    companion object {
        const val STORE_KEY = "io.base14.scout.pending_hang"
        const val SEEN_KEY = "io.base14.scout.pending_hang_seen"
        const val PREVIOUS_KEY = "io.base14.scout.unfinished_hangs"

        /** Hangs kept for later launches; older ones are dropped. */
        private const val MAX_PREVIOUS = 5

        fun decode(raw: String?): PendingHang? =
            raw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }?.let(::fromJson)

        fun decodeList(raw: String?): List<PendingHang> =
            raw?.let { runCatching { Json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
                ?.mapNotNull { (it as? JsonObject)?.let(::fromJson) }
                .orEmpty()

        fun encodeList(hangs: List<PendingHang>): String =
            buildJsonArray { hangs.takeLast(MAX_PREVIOUS).forEach { add(it.toJson()) } }.toString()

        private fun fromJson(obj: JsonObject): PendingHang? {
            fun long(key: String) = (obj[key] as? JsonPrimitive)?.longOrNull
            fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val start = long("start") ?: return null
            val seen = long("seen") ?: return null
            if (seen < start) return null
            val pid = (obj["pid"] as? JsonPrimitive)?.intOrNull
            val recovered = (obj["recovered"] as? JsonPrimitive)?.booleanOrNull ?: false
            return PendingHang(start, seen, text("stack") ?: "", text("images"), text("screen"), pid, long("detected"), recovered)
        }
    }
}
