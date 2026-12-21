package io.base14.scout.android.instrumentation

import org.json.JSONArray
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class AnrStackCaptureTest {
    @Test
    fun theReportCarriesTheHungThreadsStackAsTheOnlyThread() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hung =
            Thread({
                started.countDown()
                release.await()
            }, "main-stand-in")
        hung.start()
        started.await()
        val deadline = System.nanoTime() + 5_000_000_000L
        while (hung.state != Thread.State.WAITING) {
            if (System.nanoTime() > deadline) {
                release.countDown()
                fail("main-stand-in never parked; state ${hung.state}")
            }
            Thread.sleep(5)
        }

        val capture = AnrStackCapture.capture(hung)
        release.countDown()
        hung.join()

        assertTrue("CountDownLatch.await" in capture.mainStack, capture.mainStack)
        val threads = JSONArray(capture.threadsJson)
        assertEquals(1, threads.length())
        val entry = threads.getJSONObject(0)
        assertEquals("main-stand-in", entry.getString("name"))
        assertEquals("WAITING", entry.getString("state"))
        assertEquals(Thread.NORM_PRIORITY, entry.getInt("priority"))
        assertFalse(entry.getBoolean("daemon"))
        val frames = entry.getJSONArray("frames")
        assertTrue((0 until frames.length()).any { "CountDownLatch.await" in frames.getString(it) })
    }

    @Test
    fun deepStacksAreCappedAt64FramesWithATrailingEllipsis() {
        val frames = Array(100) { StackTraceElement("C", "m$it", "C.kt", it) }
        val capture = AnrStackCapture.from(Thread.currentThread(), frames)

        val mainLines = capture.mainStack.lines()
        assertEquals(65, mainLines.size)
        assertEquals("...", mainLines.last())
        val jsonFrames = JSONArray(capture.threadsJson).getJSONObject(0).getJSONArray("frames")
        assertEquals(65, jsonFrames.length())
        assertEquals("...", jsonFrames.getString(64))
    }

    @Test
    fun shortStacksHaveNoEllipsis() {
        val frames = Array(3) { StackTraceElement("C", "m$it", "C.kt", it) }
        val capture = AnrStackCapture.from(Thread.currentThread(), frames)
        assertEquals(3, capture.mainStack.lines().size)
        assertFalse("..." in capture.mainStack)
    }

    /** ART aborts the process if any thread fails to suspend while every stack is read. */
    @Test
    fun noSdkSourceReadsEveryThreadsStack() {
        val src = File("src/main")
        assertTrue(src.isDirectory, "run from the scout-android module dir: ${src.absolutePath}")
        val files = src.walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.toList()
        assertTrue(files.any { it.extension == "kt" }, "no .kt files scanned under ${src.absolutePath}")
        val offenders =
            files.flatMap { f ->
                stripComments(f.readText()).lines().withIndex()
                    .filter { "getAllStackTraces" in it.value }
                    .map { "${f.path}:${it.index + 1}" }
            }
        assertTrue(offenders.isEmpty(), "Thread.getAllStackTraces() in SDK source: $offenders")
    }

    // Blanks out comments but keeps newlines, so reported line numbers stay right.
    private fun stripComments(code: String): String =
        Regex("""/\*[\s\S]*?\*/|//[^\n]*""").replace(code) { m -> m.value.replace(Regex("[^\n]"), " ") }
}
