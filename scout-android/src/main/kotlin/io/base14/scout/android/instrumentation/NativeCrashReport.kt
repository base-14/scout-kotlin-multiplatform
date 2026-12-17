package io.base14.scout.android.instrumentation

/** The crash report file scout_crash.c writes, parsed. */
internal class NativeCrashReport(
    val signalName: String,
    val signalNumber: Int,
    val signalCode: Int,
    val faultAddress: String,
    /** As written, plus `pc` on x86 (a copy of rip / eip). */
    val registers: Map<String, String>,
    val threadCount: Int,
    /** The crashing thread, from the handler. Absent in reports from older SDKs. */
    val threadId: Int?,
    val processId: Int?,
    val threadName: String?,
    /** What `android_set_abort_message` stored before a SIGABRT (Android 10+). */
    val abortMessage: String?,
    /** `#NN pc 0x...` lines; #00 is the pc the signal context saved, when the report has one. */
    val frames: List<String>,
    /** Frames of Scout's own signal handler (and the kernel's signal trampoline) dropped from the top. */
    val handlerFramesSkipped: Int,
    /** True when the unwind stopped at the crashing frame and its caller was taken from lr. */
    val callerFromLinkRegister: Boolean,
    val memoryMap: String,
) {
    companion object {
        fun parse(report: String): NativeCrashReport {
            var signalName = ""
            var signalNum = 0
            var signalCode = 0
            var faultAddr = ""
            val registers = LinkedHashMap<String, String>()
            var threadCount = 0
            var threadId: Int? = null
            var processId: Int? = null
            var threadName: String? = null
            var abortMessage: String? = null
            val pcs = ArrayList<Long>()
            val memoryMap = StringBuilder()
            var inMaps = false

            for (line in report.lineSequence()) {
                when {
                    line == "maps_begin" -> inMaps = true
                    line == "maps_end" -> inMaps = false
                    inMaps -> memoryMap.appendLine(line)
                    line.startsWith("signal ") -> {
                        val p = line.split(" ")
                        signalNum = p.getOrNull(1)?.toIntOrNull() ?: 0
                        signalName = p.getOrNull(2) ?: ""
                        signalCode = p.getOrNull(4)?.toIntOrNull() ?: 0
                        faultAddr = p.getOrNull(6) ?: ""
                    }
                    line.startsWith("thread_count ") -> threadCount = line.removePrefix("thread_count ").trim().toIntOrNull() ?: 0
                    line.startsWith("thread ") -> {
                        val p = line.removePrefix("thread ").split(" ", limit = 3)
                        threadId = p.getOrNull(0)?.toIntOrNull()
                        processId = p.getOrNull(1)?.toIntOrNull()
                        threadName = p.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
                    }
                    line.startsWith("abort_message ") ->
                        abortMessage =
                            unescape(line.removePrefix("abort_message ")).trim().takeIf { it.isNotEmpty() }
                    line.startsWith("registers ") ->
                        line.removePrefix("registers ").trim().split(" ").filter { it.contains("=") }.forEach {
                            val (k, v) = it.split("=", limit = 2)
                            registers[k] = v
                        }
                    line.startsWith("#") -> parseHex(line.substringAfter(" pc ", ""))?.let { pcs.add(it) }
                }
            }

            val maps = memoryMap.toString()
            val crashPc = (registers["pc"] ?: registers["rip"] ?: registers["eip"])?.let(::parseHex)
            // Under "pc" on every architecture, where the crash view and symbolicate-api's
            // crashing_pc read it; x86 names it rip / eip.
            if (crashPc != null && "pc" !in registers) registers["pc"] = "0x" + crashPc.toULong().toString(16)
            // The unwind starts inside Scout's handler: its frames, the signal chain's and the
            // kernel's sigreturn trampoline come before the frame that crashed, whose pc is the
            // one the signal context saved. Frame #00 is always that pc: without a matching
            // frame (an unwind that never crossed the signal frame) it is put in front, and the
            // unwound frames are kept after it.
            val at = crashPc?.let { pcs.indexOf(it) } ?: -1
            val skipped = if (at > 0) at else 0
            val trimmed = ArrayList(pcs.subList(skipped, pcs.size))
            if (crashPc != null && at < 0) trimmed.add(0, crashPc)
            var fromLr = false
            if (crashPc != null && trimmed.size == 1 && trimmed[0] == crashPc) {
                callerFromLinkRegister(crashPc, registers["lr"]?.let(::parseHex), maps)?.let {
                    trimmed.add(it)
                    fromLr = true
                }
            }
            val frames = trimmed.mapIndexed { i, pc -> "#%02d pc 0x%s".format(i, pc.toULong().toString(16)) }
            return NativeCrashReport(
                signalName, signalNum, signalCode, faultAddr, registers, threadCount, threadId, processId,
                threadName, abortMessage, frames, skipped, fromLr, maps.trim(),
            )
        }

        /**
         * The crashing function's caller, when the unwinder stopped at the crashing frame (on
         * Android 10, a JNI function called from AOT-compiled code without unwind info). lr
         * holds the caller only until the function makes a call of its own, after which it points
         * back into the function itself; so it is trusted only when it lies in another mapping.
         */
        private fun callerFromLinkRegister(
            pc: Long,
            lr: Long?,
            maps: String,
        ): Long? {
            if (lr == null || lr == 0L || lr == pc) return null
            val pcMap = mappingOf(pc, maps) ?: return null
            val lrMap = mappingOf(lr, maps) ?: return null
            return if (pcMap != lrMap) lr else null
        }

        /** The `/proc/self/maps` range holding [address], as "start-end". */
        private fun mappingOf(
            address: Long,
            maps: String,
        ): String? {
            for (line in maps.lineSequence()) {
                val range = line.substringBefore(' ')
                val dash = range.indexOf('-')
                if (dash <= 0) continue
                val lo = parseHex(range.substring(0, dash)) ?: continue
                val hi = parseHex(range.substring(dash + 1)) ?: continue
                if (address.toULong() >= lo.toULong() && address.toULong() < hi.toULong()) return range
            }
            return null
        }

        private fun parseHex(s: String): Long? =
            s.trim().removePrefix("0x").takeIf { it.isNotEmpty() }?.let { runCatching { it.toULong(16).toLong() }.getOrNull() }

        private fun unescape(s: String): String {
            val out = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        'n' -> out.append('\n')
                        '\\' -> out.append('\\')
                        else -> out.append(c).append(s[i + 1])
                    }
                    i += 2
                } else {
                    out.append(c)
                    i++
                }
            }
            return out.toString()
        }
    }
}
