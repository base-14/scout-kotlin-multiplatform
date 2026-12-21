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
    /**
     * `#NN pc 0x...` lines; #00 is the pc the signal context saved, when the report has one.
     */
    val frames: List<String>,
    /** Unwound frames dropped: Scout's own signal handler, the signal chain and the kernel's trampoline. */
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
            // The handler's own lines for the mappings holding pc and lr (the maps copy is capped).
            var pcMapLine: String? = null
            var lrMapLine: String? = null
            // lr as the handler stripped it (xpaclri): exact where the parser's mask isn't.
            var lrStripped: Long? = null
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
                    line.startsWith("map_pc ") -> pcMapLine = line.removePrefix("map_pc ")
                    line.startsWith("map_lr ") -> lrMapLine = line.removePrefix("map_lr ")
                    line.startsWith("lr_stripped ") -> lrStripped = parseHex(line.removePrefix("lr_stripped "))
                    line.startsWith("#") -> parseHex(line.substringAfter(" pc ", ""))?.let { pcs.add(it) }
                }
            }

            val maps = memoryMap.toString()
            val crashPc = (registers["pc"] ?: registers["rip"] ?: registers["eip"])?.let(::parseHex)
            // Under "pc" on every architecture, where the crash view and symbolicate-api's
            // crashing_pc read it; x86 names it rip / eip.
            if (crashPc != null && "pc" !in registers) registers["pc"] = "0x" + crashPc.toULong().toString(16)
            // x86 has no link register.
            val lr = lrStripped ?: registers["lr"]?.let(::parseHex)?.let { untagReturnAddress(it, registers) }
            // The unwind starts inside Scout's handler: its frames, the signal chain's and the
            // kernel's sigreturn trampoline (__restore_rt on x86) come before the frame that
            // crashed, whose pc is the one the signal context saved, so the stack starts there.
            // Without a matching frame the unwind never crossed the signal frame (a call through
            // a null function pointer leaves pc at 0, where there is nothing to unwind from): all
            // it found is the handler's frames, so the stack is that pc and its caller from lr.
            val at = crashPc?.let { pcs.indexOf(it) } ?: -1
            val trimmed: ArrayList<Long>
            val skipped: Int
            when {
                crashPc == null -> {
                    trimmed = ArrayList(pcs)
                    skipped = 0
                }
                at < 0 -> {
                    trimmed = arrayListOf(crashPc)
                    skipped = pcs.size
                }
                else -> {
                    trimmed = ArrayList(pcs.subList(at, pcs.size))
                    skipped = at
                }
            }
            var fromLr = false
            if (crashPc != null && trimmed.size == 1) {
                callerFromLinkRegister(crashPc, lr, pcMapLine, lrMapLine, maps)?.let {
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
         * back into the function itself; so it is trusted only when it lies outside the crashing
         * function's mapping and inside one. A pc of 0 (a call through a null pointer) has no
         * mapping: lr is the return address of that call.
         */
        private fun callerFromLinkRegister(
            pc: Long,
            lr: Long?,
            pcMapLine: String?,
            lrMapLine: String?,
            maps: String,
        ): Long? {
            if (lr == null || lr == 0L || lr == pc) return null
            if (pc == 0L) return lr
            // The handler's own lines: no line for lr means it lies in no mapping at all.
            if (pcMapLine != null && lrMapLine == null) return null
            val pcMap = pcMapLine?.let(::rangeOf)?.takeIf { contains(it, pc) } ?: mappingOf(pc, maps) ?: return null
            val lrMap = lrMapLine?.let(::rangeOf)?.takeIf { contains(it, lr) } ?: mappingOf(lr, maps)
            return if (lrMap != pcMap) lr else null
        }

        /**
         * A return address as code: without the pointer-authentication bits arm64 may sign it
         * with (user addresses are below 2^48), or the Thumb bit on 32-bit arm.
         */
        private fun untagReturnAddress(
            address: Long,
            registers: Map<String, String>,
        ): Long =
            when {
                "x0" in registers -> address and 0x0000_FFFF_FFFF_FFFFL
                "r0" in registers -> address and 1L.inv()
                else -> address
            }

        private fun rangeOf(line: String): Pair<Long, Long>? {
            val range = line.substringBefore(' ')
            val dash = range.indexOf('-')
            if (dash <= 0) return null
            val lo = parseHex(range.substring(0, dash)) ?: return null
            val hi = parseHex(range.substring(dash + 1)) ?: return null
            return lo to hi
        }

        private fun contains(
            range: Pair<Long, Long>,
            address: Long,
        ) = address.toULong() >= range.first.toULong() && address.toULong() < range.second.toULong()

        /** The `/proc/self/maps` range holding [address]. */
        private fun mappingOf(
            address: Long,
            maps: String,
        ): Pair<Long, Long>? = maps.lineSequence().mapNotNull(::rangeOf).firstOrNull { contains(it, address) }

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
