package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CrashInstrumentationTest {
    @Test
    fun theCrashingFlagHoldsWhileHandlingAndClearsWhenTheProcessSurvives() {
        var crashingDuringPrevious = false
        var reported = false
        val previous = Thread.UncaughtExceptionHandler { _, _ -> crashingDuringPrevious = CrashInstrumentation.crashing }
        val handler = CrashInstrumentation.chain(previous) { _, _ -> reported = true }

        handler.uncaughtException(Thread.currentThread(), IllegalStateException("boom"))

        assertTrue(reported)
        assertTrue(crashingDuringPrevious, "the system handler runs with the flag set")
        assertFalse(CrashInstrumentation.crashing, "an app handler kept the process alive")
    }

    @Test
    fun aHandlerReturningOnOneThreadKeepsAnotherThreadsCrashInFlight() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val blocking =
            CrashInstrumentation.chain({ _, _ ->
                entered.countDown()
                release.await()
            }) { _, _ -> }
        val crashingThread = Thread { blocking.uncaughtException(Thread.currentThread(), RuntimeException()) }
        crashingThread.start()
        entered.await()

        CrashInstrumentation.chain(null) { _, _ -> }.uncaughtException(Thread.currentThread(), RuntimeException())
        assertTrue(CrashInstrumentation.crashing, "the other thread's crash is still being handled")

        release.countDown()
        crashingThread.join()
        assertFalse(CrashInstrumentation.crashing)
    }

    @Test
    fun aFailingReportStillReachesThePreviousHandler() {
        var calls = 0
        val handler = CrashInstrumentation.chain({ _, _ -> calls++ }) { _, _ -> error("report failed") }
        handler.uncaughtException(Thread.currentThread(), RuntimeException())
        assertEquals(1, calls)
    }
}
