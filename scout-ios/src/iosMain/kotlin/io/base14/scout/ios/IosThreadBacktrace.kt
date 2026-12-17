package io.base14.scout.ios

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import platform.darwin.ARM_THREAD_STATE64
import platform.darwin.KERN_SUCCESS
import platform.darwin.arm_thread_state64_t
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_thread_self
import platform.darwin.natural_tVar
import platform.darwin.thread_get_state
import platform.darwin.thread_resume
import platform.darwin.thread_suspend
import platform.darwin.thread_t
import platform.posix.Dl_info
import platform.posix.dladdr
import platform.posix.uintptr_tVar

/**
 * Captures a backtrace of an arbitrary (typically the hung main) thread by suspending it,
 * reading its state via `thread_get_state`, and walking the frame-pointer chain. Frames are
 * named with `dladdr` once the thread runs again. Kotlin/Native port of ScoutKit's
 * `ScoutThreadBacktrace`, so the engine-owned ANR watchdog reports stacks on the KMP path.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosThreadBacktrace {
    private const val ADDRESS_MASK: ULong = 0x0000_FFFF_FFFF_FFFFuL
    private const val MAX_FRAMES = 64

    private const val MH_MAGIC = 0xfeedfaceu
    private const val MH_MAGIC_64 = 0xfeedfacfu
    private const val LC_UUID = 0x1bu

    /**
     * Frame lines (`0x<addr> <symbol> + <offset>`, absolute addresses) and the images they fall
     * in, as `anr.binary_images_json` (uuid, load address, path), so the stack can be symbolicated
     * against the app's dSYMs.
     */
    class Backtrace(val frames: List<String>, val binaryImagesJson: String?)

    fun currentPort(): thread_t = mach_thread_self()

    fun capture(thread: thread_t): Backtrace {
        val addresses = addresses(thread)
        return Backtrace(addresses.map(::symbolicate), binaryImagesJson(addresses))
    }

    private fun addresses(thread: thread_t): List<ULong> {
        if (thread == 0u) return emptyList()
        if (thread_suspend(thread) != KERN_SUCCESS) return emptyList()
        try {
            return memScoped {
                val state = alloc<arm_thread_state64_t>()
                val count = alloc<mach_msg_type_number_tVar>()
                count.value = (sizeOf<arm_thread_state64_t>() / 4L).toUInt()
                val kr = thread_get_state(
                    thread,
                    ARM_THREAD_STATE64,
                    state.ptr.reinterpret<natural_tVar>(),
                    count.ptr,
                )
                if (kr != KERN_SUCCESS) return@memScoped emptyList()

                val pc = state.__pc and ADDRESS_MASK
                var fp = state.__fp

                val frames = ArrayList<ULong>()
                if (pc != 0uL) frames.add(pc)

                var previousFp = 0uL
                var depth = 0
                while (fp != 0uL && depth < MAX_FRAMES) {
                    if (fp <= previousFp) break
                    if (fp % 16u != 0uL) break
                    val slots = fp.toLong().toCPointer<uintptr_tVar>() ?: break
                    val savedFp = slots[0].toULong()
                    val savedLr = slots[1].toULong() and ADDRESS_MASK
                    if (savedLr == 0uL) break
                    frames.add(savedLr)
                    previousFp = fp
                    fp = savedFp
                    depth++
                }
                frames
            }
        } finally {
            thread_resume(thread)
        }
    }

    private fun symbolicate(address: ULong): String = memScoped {
        val hex = "0x" + address.toString(16)
        val info = alloc<Dl_info>()
        val ok = dladdr(address.toLong().toCPointer<ByteVar>(), info.ptr)
        val name = if (ok != 0) info.dli_sname?.toKString() else null
        if (name != null) {
            val base = info.dli_saddr?.rawValue?.toLong()?.toULong() ?: 0uL
            val offset = if (address >= base) address - base else 0uL
            "$hex $name + $offset"
        } else {
            hex
        }
    }

    private fun binaryImagesJson(addresses: List<ULong>): String? {
        val images = LinkedHashMap<Long, Pair<String, String?>>()
        memScoped {
            val info = alloc<Dl_info>()
            for (address in addresses) {
                if (dladdr(address.toLong().toCPointer<ByteVar>(), info.ptr) == 0) continue
                val base = info.dli_fbase?.rawValue?.toLong() ?: continue
                if (base in images) continue
                images[base] = Pair(info.dli_fname?.toKString() ?: "", imageUuid(base))
            }
        }
        if (images.isEmpty()) return null
        return buildJsonArray {
            for ((base, image) in images) {
                addJsonObject {
                    image.second?.let { put("uuid", it) }
                    put("load_address", "0x" + base.toULong().toString(16))
                    put("name", image.first)
                }
            }
        }.toString()
    }

    /** LC_UUID of the loaded Mach-O image whose header is at [header], dashed and uppercase. */
    private fun imageUuid(header: Long): String? {
        val headerSize =
            when (u32(header)) {
                MH_MAGIC_64 -> 32L
                MH_MAGIC -> 28L
                else -> return null
            }
        val commandCount = u32(header + 16).toInt()
        var cursor = header + headerSize
        repeat(commandCount) {
            val size = u32(cursor + 4).toLong()
            if (u32(cursor) == LC_UUID) {
                val hex = (0 until 16).joinToString("") { i -> u8(cursor + 8 + i).toString(16).padStart(2, '0') }.uppercase()
                return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
                    "${hex.substring(16, 20)}-${hex.substring(20)}"
            }
            if (size <= 0L) return null
            cursor += size
        }
        return null
    }

    private fun u32(address: Long): UInt = address.toCPointer<UIntVar>()!!.pointed.value

    private fun u8(address: Long): UByte = address.toCPointer<UByteVar>()!!.pointed.value
}
