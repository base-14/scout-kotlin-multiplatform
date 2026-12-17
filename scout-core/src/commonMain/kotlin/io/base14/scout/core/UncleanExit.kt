package io.base14.scout.core

import io.base14.scout.core.semantics.ScoutAttributes
import io.base14.scout.core.session.PersistedSession
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.math.abs
import kotlin.native.HiddenFromObjC

/**
 * What a process knows about itself, kept in its foreground marker so the next launch can tell
 * whose death it is looking at, and whether the device rebooted, the app or OS was updated, or a
 * debugger ran it in between (any of which ends a process without it being an unclean exit).
 * Unknown fields are never compared.
 */
data class ProcessFacts(
    val pid: Int? = null,
    val processName: String? = null,
    /** Wall-clock time of the last boot. */
    val bootMillis: Long? = null,
    val appBuild: String? = null,
    val osBuild: String? = null,
    val debugged: Boolean = false,
)

/** The foreground marker as stored: since when the process was in the foreground, and its facts. */
@Serializable
internal data class ForegroundMarker(
    @SerialName("t") val since: Long,
    val pid: Int? = null,
    val process: String? = null,
    val boot: Long? = null,
    val build: String? = null,
    val os: String? = null,
    val dbg: Boolean = false,
) {
    companion object {
        fun of(
            since: Long,
            facts: ProcessFacts,
        ) = ForegroundMarker(since, facts.pid, facts.processName, facts.bootMillis, facts.appBuild, facts.osBuild, facts.debugged)
    }
}

/**
 * A previous process that was in the foreground when it died: its foreground marker was never
 * cleared by a background transition. Read at launch, before this launch rewrites the persisted
 * session. Reported as `app_unclean_exit` when no crash handler reported the death.
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
class UncleanExit internal constructor(
    val sessionId: String,
    val sessionStartIso: String,
    /** The dead session's own sampling decision; it exported nothing else when false. */
    val sampled: Boolean,
    /** The dead session's last activity, the closest known time of death. */
    val lastActiveMillis: Long,
    /** When the process came to the foreground; any report of its death is from after it. */
    val foregroundSinceMillis: Long,
    val lastScreen: String?,
    /** The dead process's pid, to pick its exit record. */
    val pid: Int?,
    val processName: String?,
    internal val marker: ForegroundMarker,
    internal val markerRaw: String,
) {
    /**
     * True when the death can't have been an unclean exit of the app as it runs now: a debugger
     * ran it, or the device rebooted (power loss, OS update) or the app or OS build changed since.
     */
    internal fun explainedBy(current: ProcessFacts): Boolean {
        if (marker.dbg) return true
        val boot = marker.boot
        val nowBoot = current.bootMillis
        if (boot != null && nowBoot != null && abs(boot - nowBoot) > BOOT_TOLERANCE_MS) return true
        if (changed(marker.build, current.appBuild)) return true
        return changed(marker.os, current.osBuild)
    }

    private fun changed(
        before: String?,
        now: String?,
    ) = before != null && now != null && before != now

    internal companion object {
        /** Boot time is derived from two clocks; NTP adjusts the wall clock by seconds. */
        const val BOOT_TOLERANCE_MS = 60_000L

        private val json = Json { ignoreUnknownKeys = true }

        fun encodeMarker(marker: ForegroundMarker): String = json.encodeToString(ForegroundMarker.serializer(), marker)

        /**
         * Null unless the marker is set and the session it ran in is known and was not ended on
         * purpose (RUM turned off). [activeRootRaw] is the persisted screen root, for the last
         * screen.
         */
        fun from(
            markerRaw: String?,
            sessionRaw: String?,
            activeRootRaw: String?,
        ): UncleanExit? {
            val marker =
                markerRaw?.let { runCatching { json.decodeFromString(ForegroundMarker.serializer(), it) }.getOrNull() }
                    ?: return null
            val session =
                sessionRaw?.let { runCatching { json.decodeFromString(PersistedSession.serializer(), it) }.getOrNull() }
                    ?: return null
            if (session.ended || session.id.isEmpty()) return null
            return UncleanExit(
                sessionId = session.id,
                sessionStartIso = session.startIso,
                sampled = session.sampled,
                lastActiveMillis = maxOf(session.lastActive, marker.since),
                foregroundSinceMillis = marker.since,
                lastScreen = activeRootRaw?.let(::screenOf),
                pid = marker.pid,
                processName = marker.process,
                marker = marker,
                markerRaw = markerRaw,
            )
        }

        private fun screenOf(raw: String): String? =
            runCatching {
                val attrs = json.parseToJsonElement(raw).jsonObject["attrs"] as? JsonObject
                (attrs?.get(ScoutAttributes.SCREEN_NAME) as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            }.getOrNull()
    }
}
