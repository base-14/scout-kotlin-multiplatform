package io.base14.scout.android.instrumentation

import org.json.JSONArray
import org.json.JSONObject

/**
 * A hang the ANR watchdog saw that hasn't ended yet. It is reported when the main thread answers
 * again, with its whole length; until then it is saved, so a hang the app doesn't survive (the
 * OS or the user kills it) is reported on the next launch, up to when it was last seen hung; so
 * is one that ended but whose report wasn't delivered before the app died. The same model as scout-ios's PendingHang and scout-react's saved hang.
 */
internal data class UnfinishedHang(
    /** When the main thread was last known to answer before the hang, epoch milliseconds. */
    val startMillis: Long,
    /** When the watchdog last saw it still hung, epoch milliseconds. */
    val lastSeenMillis: Long,
    /** How long after its start the watchdog reported it (the threshold crossing). */
    val detectionMs: Long,
    val mainStack: String,
    val threadsJson: String,
    val screenName: String,
    /** The process that hung, which ties it to that process's ANR exit record. */
    val pid: Int,
    /** It ended (the main thread answered); kept only until its report is delivered. */
    val recovered: Boolean = false,
) {
    val durationMs: Long get() = lastSeenMillis - startMillis

    fun toJson(): JSONObject =
        JSONObject()
            .put("start", startMillis)
            .put("seen", lastSeenMillis)
            .put("detection", detectionMs)
            .put("stack", mainStack)
            .put("threads", threadsJson)
            .put("screen", screenName)
            .put("pid", pid)
            .put("recovered", recovered)

    companion object {
        /** Hangs kept for later launches (a launch can start disabled); older ones are dropped. */
        private const val MAX_KEPT = 5

        fun fromJson(o: JSONObject): UnfinishedHang? {
            val start = o.optLong("start", -1L)
            val seen = o.optLong("seen", -1L)
            if (start < 0 || seen < start) return null
            return UnfinishedHang(
                start,
                seen,
                o.optLong("detection", 0L),
                o.optString("stack", ""),
                o.optString("threads", "[]"),
                o.optString("screen", ""),
                o.optInt("pid", 0),
                o.optBoolean("recovered", false),
            )
        }

        fun decode(raw: String?): UnfinishedHang? = raw?.let { runCatching { fromJson(JSONObject(it)) }.getOrNull() }

        fun decodeList(raw: String?): List<UnfinishedHang> =
            raw?.let {
                runCatching {
                    val a = JSONArray(it)
                    (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(::fromJson) }
                }.getOrNull()
            }.orEmpty()

        fun encodeList(hangs: List<UnfinishedHang>): String = JSONArray().apply { hangs.takeLast(MAX_KEPT).forEach { put(it.toJson()) } }.toString()

        /** "<start>:<seen>", rewritten every poll while the hang lasts (cheaper than the whole hang). */
        fun seenValue(
            startMillis: Long,
            seenMillis: Long,
        ) = "$startMillis:$seenMillis"

        /** [hang], last seen as [seenValue] says when that value is this hang's. */
        fun withSeen(
            hang: UnfinishedHang,
            seenValue: String?,
        ): UnfinishedHang {
            val parts = seenValue?.split(':') ?: return hang
            if (parts.size != 2 || parts[0].toLongOrNull() != hang.startMillis) return hang
            val seen = parts[1].toLongOrNull() ?: return hang
            return if (seen > hang.lastSeenMillis) hang.copy(lastSeenMillis = seen) else hang
        }
    }
}
