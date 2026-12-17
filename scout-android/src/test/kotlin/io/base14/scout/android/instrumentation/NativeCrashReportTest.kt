package io.base14.scout.android.instrumentation

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeCrashReportTest {
    // Addresses from a SIGSEGV recorded on an Android 10 emulator: libscout_crash.so's handler,
    // app_process64 (libsigchain), [vdso] (the sigreturn trampoline), then libconfetti_crash.so.
    private val android10Segv =
        """
        signal 11 SIGSEGV code 1 fault_addr 0x0
        thread_count 31
        thread 4410 4410 fetti.android
        registers pc=0x762b3516ac sp=0x7febefb670 lr=0x7630811854 fp=0x7febefb740 x0=0x771b3b56c0
        #00 pc 0x7623ef0f74
        #01 pc 0x56f0a5acbc
        #02 pc 0x771c742638
        #03 pc 0x762b3516ac
        maps_begin
        762b350000-762b352000 r-xp 006fb000 fd:05 123 /data/app/confetti/base.apk
        76307ef000-7630816000 r-xp 00065000 fd:05 456 /data/app/confetti/oat/arm64/base.odex
        maps_end
        """.trimIndent()

    @Test
    fun theStackStartsAtTheCrashingFrameNotInScoutsHandler() {
        val r =
            NativeCrashReport.parse(
                """
                signal 6 SIGABRT code -1 fault_addr 0x1339
                registers pc=0x771792cf74 sp=0x761e7b46a0 lr=0x771792cf48
                #00 pc 0x761e8c5f74
                #01 pc 0x771c742638
                #02 pc 0x771792cf74
                #03 pc 0x76964c4ee0
                #04 pc 0x77182665b8
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x771792cf74", "#01 pc 0x76964c4ee0", "#02 pc 0x77182665b8"), r.frames)
        assertEquals(2, r.handlerFramesSkipped)
        assertFalse(r.callerFromLinkRegister)
    }

    @Test
    fun anUnwindThatStopsAtTheCrashingFrameGetsItsCallerFromLrInAnotherMapping() {
        val r = NativeCrashReport.parse(android10Segv)
        assertEquals(listOf("#00 pc 0x762b3516ac", "#01 pc 0x7630811854"), r.frames)
        assertEquals(3, r.handlerFramesSkipped)
        assertTrue(r.callerFromLinkRegister)
    }

    @Test
    fun lrInsideTheCrashingMappingIsNotTrusted() {
        // After the crashing function makes a call, lr points back into it, not to its caller.
        val r = NativeCrashReport.parse(android10Segv.replace("lr=0x7630811854", "lr=0x762b351680"))
        assertEquals(listOf("#00 pc 0x762b3516ac"), r.frames)
        assertFalse(r.callerFromLinkRegister)
    }

    @Test
    fun withoutAMatchingPcTheStackIsThePcAndNotTheHandlersFrames() {
        // No lr mapping known and pc's mapping unknown: lr can't be trusted, the pc stands alone.
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x1234 lr=0x5678
                #00 pc 0x10
                #01 pc 0x20
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x1234"), r.frames)
        assertEquals(2, r.handlerFramesSkipped)
    }

    @Test
    fun aCallThroughANullPointerShowsTheCallerFromLr() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x0 lr=0x762b3516ac
                #00 pc 0x7623ef0f74
                #01 pc 0x56f0a5acbc
                #02 pc 0x771c742638
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x0", "#01 pc 0x762b3516ac"), r.frames)
        assertEquals(3, r.handlerFramesSkipped)
        assertTrue(r.callerFromLinkRegister)
    }

    @Test
    fun lrLosesItsPointerAuthenticationBits() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x0 lr=0x3d00762b3516ac
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x0", "#01 pc 0x762b3516ac"), r.frames)
    }

    @Test
    fun theHandlersStrippedLrWinsOverTheMask() {
        // A 39-bit-VA kernel: PAC bits 39-47 survive the 48-bit mask; xpaclri in the handler
        // removed them.
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x0 lr=0x3d7f2b3516ac
                lr_stripped 0x762b3516ac
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x0", "#01 pc 0x762b3516ac"), r.frames)
        assertEquals("0x3d7f2b3516ac", r.registers["lr"], "the register as it was")
    }

    @Test
    fun a32BitThumbLrLosesItsThumbBit() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers pc=0x0 lr=0xe1a2b3c5 r0=0x1
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x0", "#01 pc 0xe1a2b3c4"), r.frames)
    }

    @Test
    fun theHandlersMappingLinesDecideWhenTheMapsCopyWasCut() {
        // pc's and lr's mappings are missing from the (capped) maps block; the handler's own
        // lines say they differ.
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x762b3516ac lr=0x7630811854
                #00 pc 0x7623ef0f74
                #01 pc 0x762b3516ac
                map_pc 762b350000-762b352000 r-xp 006fb000 fd:05 123 /data/app/confetti/base.apk
                map_lr 76307ef000-7630816000 r-xp 00065000 fd:05 456 /data/app/confetti/oat/arm64/base.odex
                maps_begin
                10-20 r-xp 0 0 0 /a.so
                maps_end
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x762b3516ac", "#01 pc 0x7630811854"), r.frames)
    }

    @Test
    fun lrInNoMappingIsNotTrusted() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers x0=0x0 pc=0x762b3516ac lr=0x7630811854
                #00 pc 0x762b3516ac
                map_pc 762b350000-762b352000 r-xp 006fb000 fd:05 123 /data/app/confetti/base.apk
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x762b3516ac"), r.frames, "the handler found no mapping holding lr")
    }

    @Test
    fun aReportWithoutRegistersKeepsItsStack() {
        val r = NativeCrashReport.parse("signal 11 SIGSEGV code 1 fault_addr 0x0\n#00 pc 0x10\n#01 pc 0x20")
        assertEquals(listOf("#00 pc 0x10", "#01 pc 0x20"), r.frames)
    }

    @Test
    fun x86RegistersAreMatchedToo() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 1 fault_addr 0x0
                registers rip=0x30 rsp=0x99
                #00 pc 0x10
                #01 pc 0x20
                #02 pc 0x30
                #03 pc 0x40
                """.trimIndent(),
            )
        assertEquals(listOf("#00 pc 0x30", "#01 pc 0x40"), r.frames)
        assertEquals("0x30", r.registers["pc"])
        assertEquals("0x30", r.registers["rip"])
    }

    @Test
    fun threadAndAbortMessageAreRead() {
        val r =
            NativeCrashReport.parse(
                """
                signal 6 SIGABRT code -1 fault_addr 0x1339
                thread 4425 4410 Profile Saver
                abort_message Thread suspension timed out: 0x7a3b\nsecond line \\ end
                registers pc=0x10
                #00 pc 0x10
                """.trimIndent(),
            )
        assertEquals(4425, r.threadId)
        assertEquals(4410, r.processId)
        assertEquals("Profile Saver", r.threadName)
        assertEquals("Thread suspension timed out: 0x7a3b\nsecond line \\ end", r.abortMessage)
    }

    @Test
    fun reportsFromOlderSdksParseAsBefore() {
        val r =
            NativeCrashReport.parse(
                """
                signal 11 SIGSEGV code 2 fault_addr 0xdead
                thread_count 12
                registers pc=0x10 sp=0x20
                #00 pc 0x10
                #01 pc 0x11
                maps_begin
                10-20 r-xp 0 0 0 /a.so
                maps_end
                """.trimIndent(),
            )
        assertEquals("SIGSEGV", r.signalName)
        assertEquals(11, r.signalNumber)
        assertEquals(2, r.signalCode)
        assertEquals("0xdead", r.faultAddress)
        assertEquals(12, r.threadCount)
        assertEquals(mapOf("pc" to "0x10", "sp" to "0x20"), r.registers)
        assertEquals(listOf("#00 pc 0x10", "#01 pc 0x11"), r.frames)
        assertEquals("10-20 r-xp 0 0 0 /a.so", r.memoryMap)
        assertNull(r.threadName)
        assertNull(r.abortMessage)
    }
}
