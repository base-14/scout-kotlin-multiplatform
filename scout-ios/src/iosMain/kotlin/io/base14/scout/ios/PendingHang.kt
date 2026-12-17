package io.base14.scout.ios

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A hang the watchdog saw that hasn't ended yet: reported when the main thread answers again,
 * with how long it lasted. Saved while it lasts, so a hang the app doesn't survive (the OS's
 * watchdog or the user kills it) is reported on the next launch, up to when it was last seen.
 */
internal data class PendingHang(
    /** When the main thread last answered before the hang, epoch milliseconds. */
    val startMillis: Long,
    /** When the watchdog last saw it still hung, epoch milliseconds. */
    val lastSeenMillis: Long,
    val stack: String,
    val binaryImagesJson: String?,
    val screenName: String?,
) {
    val durationMs: Long get() = lastSeenMillis - startMillis

    fun encode(): String =
        buildJsonObject {
            put("start", startMillis)
            put("seen", lastSeenMillis)
            put("stack", stack)
            binaryImagesJson?.let { put("images", it) }
            screenName?.let { put("screen", it) }
        }.toString()

    companion object {
        const val STORE_KEY = "io.base14.scout.pending_hang"

        fun decode(raw: String?): PendingHang? {
            val obj = raw?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() } ?: return null
            fun long(key: String) = (obj[key] as? JsonPrimitive)?.longOrNull
            fun text(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val start = long("start") ?: return null
            val seen = long("seen") ?: return null
            if (seen < start) return null
            return PendingHang(start, seen, text("stack") ?: "", text("images"), text("screen"))
        }
    }
}
