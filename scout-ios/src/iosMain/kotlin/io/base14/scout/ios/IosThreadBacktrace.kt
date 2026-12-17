package io.base14.scout.ios

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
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
import platform.darwin.TASK_DYLD_INFO
import platform.darwin.arm_thread_state64_t
import platform.darwin.integer_tVar
import platform.darwin.mach_msg_type_number_tVar
import platform.darwin.mach_task_self_
import platform.darwin.mach_thread_self
import platform.darwin.natural_tVar
import platform.darwin.task_dyld_info
import platform.darwin.task_info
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
    private const val LC_SEGMENT_64 = 0x19u
    private const val LC_ID_DYLINKER = 0xfu

    /** Offset of `dyldImageLoadAddress` in the 64-bit `dyld_all_image_infos`. */
    private const val DYLD_IMAGE_LOAD_ADDRESS_OFFSET = 32L

    /**
     * Frame lines (`0x<addr> <symbol> + <offset>`, absolute addresses) and the images they fall
     * in, as `anr.binary_images_json` (uuid, load address, `__TEXT` size, path), so the stack can
     * be symbolicated against the app's dSYMs.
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

    private class Image(val base: Long, val name: String, val uuid: String?, val size: Long?)

    private fun binaryImagesJson(addresses: List<ULong>): String? {
        val images = LinkedHashMap<Long, Image>()
        val dyld by lazy { dyldImage() }
        memScoped {
            val info = alloc<Dl_info>()
            for (address in addresses) {
                if (dladdr(address.toLong().toCPointer<ByteVar>(), info.ptr) != 0) {
                    val base = info.dli_fbase?.rawValue?.toLong() ?: continue
                    if (base in images) continue
                    images[base] = Image(base, info.dli_fname?.toKString() ?: "", imageUuid(base), textSize(base))
                } else {
                    // dyld isn't in the image list dladdr reads, so the frames that start every
                    // thread came without an image and were taken for the app's last function.
                    val image = dyld ?: continue
                    val size = image.size ?: continue
                    if (address.toLong() - image.base in 0 until size) images.getOrPut(image.base) { image }
                }
            }
        }
        if (images.isEmpty()) return null
        return buildJsonArray {
            for (image in images.values) {
                addJsonObject {
                    image.uuid?.let { put("uuid", it) }
                    put("load_address", "0x" + image.base.toULong().toString(16))
                    // As KSCrash names it: the image's __TEXT size, so a frame past its end
                    // isn't matched to it.
                    image.size?.let { put("image_size", it) }
                    put("name", image.name)
                }
            }
        }.toString()
    }

    /** The dyld image, from the task's dyld info (`dyld_all_image_infos.dyldImageLoadAddress`). */
    private fun dyldImage(): Image? =
        runCatching {
            memScoped {
                val info = alloc<task_dyld_info>()
                val count = alloc<mach_msg_type_number_tVar>()
                count.value = (sizeOf<task_dyld_info>() / 4L).toUInt()
                val kr = task_info(mach_task_self_, TASK_DYLD_INFO.toUInt(), info.ptr.reinterpret<integer_tVar>(), count.ptr)
                if (kr != KERN_SUCCESS) return@memScoped null
                val infos = info.all_image_info_addr.toLong()
                // dyldImageLoadAddress is there from version 2 of the struct on.
                if (infos == 0L || u32(infos) < 2u) return@memScoped null
                val header = u64(infos + DYLD_IMAGE_LOAD_ADDRESS_OFFSET)
                if (header == 0L) return@memScoped null
                Image(header, dylinkerName(header) ?: "/usr/lib/dyld", imageUuid(header), textSize(header))
            }
        }.getOrNull()

    /** Size of the `__TEXT` segment of the image whose header is at [header]. */
    private fun textSize(header: Long): Long? =
        loadCommands(header) { cursor ->
            if (u32(cursor) == LC_SEGMENT_64 && segmentName(cursor + 8) == "__TEXT") u64(cursor + 32) else null
        }

    /** The path a dyld image gives itself (`LC_ID_DYLINKER`). */
    private fun dylinkerName(header: Long): String? =
        loadCommands(header) { cursor ->
            if (u32(cursor) == LC_ID_DYLINKER) {
                (cursor + u32(cursor + 8).toLong()).toCPointer<ByteVar>()?.toKString()
            } else {
                null
            }
        }

    private fun segmentName(address: Long): String =
        (0 until 16).map { u8(address + it).toInt() }.takeWhile { it != 0 }.map { it.toChar() }.joinToString("")

    /** The first non-null [match] over the load commands of the 64-bit image at [header]. */
    private fun <T> loadCommands(
        header: Long,
        match: (cursor: Long) -> T?,
    ): T? {
        if (u32(header) != MH_MAGIC_64) return null
        val commandCount = u32(header + 16).toInt()
        var cursor = header + 32
        repeat(commandCount) {
            match(cursor)?.let { return it }
            val size = u32(cursor + 4).toLong()
            if (size <= 0L) return null
            cursor += size
        }
        return null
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

    private fun u64(address: Long): Long = address.toCPointer<LongVar>()!!.pointed.value
}
