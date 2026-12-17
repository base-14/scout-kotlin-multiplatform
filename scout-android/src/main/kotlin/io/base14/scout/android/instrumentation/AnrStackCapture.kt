package io.base14.scout.android.instrumentation

import org.json.JSONArray
import org.json.JSONObject

/** The stack the ANR watchdog reports: the main thread's only. */
internal object AnrStackCapture {
    class Capture(val mainStack: String, val threadsJson: String)

    /**
     * Reads only [mainThread]'s stack, which suspends that one thread briefly. Never use
     * `Thread.getAllStackTraces()` here: ART suspends every thread to read their stacks and aborts
     * the whole process if any one fails to suspend in time ("Thread suspension timed out"). The
     * OS's own ANR record (ApplicationExitInfo on Android 11+) carries the full every-thread dump.
     */
    fun capture(mainThread: Thread): Capture = from(mainThread, runCatching { mainThread.stackTrace }.getOrDefault(emptyArray()))

    fun from(
        thread: Thread,
        frames: Array<StackTraceElement>,
    ): Capture {
        val lines = frames.take(MAX_FRAMES).map { it.toString() } + if (frames.size > MAX_FRAMES) listOf("...") else emptyList()
        val obj = JSONObject()
        obj.put("name", thread.name)
        obj.put("state", thread.state.name)
        obj.put("priority", thread.priority)
        obj.put("daemon", thread.isDaemon)
        obj.put("frames", JSONArray(lines))
        return Capture(
            mainStack = lines.joinToString("\n"),
            threadsJson = JSONArray().put(obj).toString(),
        )
    }

    private const val MAX_FRAMES = 64
}
