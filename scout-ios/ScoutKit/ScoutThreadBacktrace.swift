import Foundation
import Darwin
import MachO

/// Captures a backtrace of an arbitrary (typically the hung main) thread by suspending it,
/// reading its thread state via `thread_get_state`, and walking the frame-pointer chain. Frames
/// are named with `dladdr` once the thread runs again. Adapted from scout-flutter.
enum ScoutThreadBacktrace {
    private static let addressMask: UInt = 0x0000_FFFF_FFFF_FFFF

    /// Frame lines (`0x<addr> <symbol> + <offset>`, absolute addresses) and the images they fall
    /// in, as `anr.binary_images_json` (uuid, load address, path), so the stack can be
    /// symbolicated against the app's dSYMs.
    struct Backtrace {
        let frames: [String]
        let binaryImagesJson: String?
    }

    static func currentPort() -> thread_t {
        mach_thread_self()
    }

    static func capture(_ thread: thread_t, maxFrames: Int = 64) -> Backtrace {
        let addresses = self.addresses(thread, maxFrames: maxFrames)
        return Backtrace(frames: addresses.map(symbolicate), binaryImagesJson: binaryImagesJson(addresses))
    }

    private static func addresses(_ thread: thread_t, maxFrames: Int) -> [UInt] {
        if thread == thread_t(MACH_PORT_NULL) { return [] }
        if thread_suspend(thread) != KERN_SUCCESS { return [] }
        defer { thread_resume(thread) }

        var pc: UInt = 0
        var fp: UInt = 0

        #if arch(arm64)
        var state = arm_thread_state64_t()
        var count = mach_msg_type_number_t(MemoryLayout<arm_thread_state64_t>.size / MemoryLayout<UInt32>.size)
        let kr = withUnsafeMutablePointer(to: &state) {
            $0.withMemoryRebound(to: natural_t.self, capacity: Int(count)) {
                thread_get_state(thread, thread_state_flavor_t(ARM_THREAD_STATE64), $0, &count)
            }
        }
        if kr != KERN_SUCCESS { return [] }
        pc = UInt(state.__pc) & addressMask
        fp = UInt(state.__fp)
        #elseif arch(x86_64)
        var state = x86_thread_state64_t()
        var count = mach_msg_type_number_t(MemoryLayout<x86_thread_state64_t>.size / MemoryLayout<UInt32>.size)
        let kr = withUnsafeMutablePointer(to: &state) {
            $0.withMemoryRebound(to: natural_t.self, capacity: Int(count)) {
                thread_get_state(thread, thread_state_flavor_t(x86_THREAD_STATE64), $0, &count)
            }
        }
        if kr != KERN_SUCCESS { return [] }
        pc = UInt(state.__rip) & addressMask
        fp = UInt(state.__rbp)
        #else
        return []
        #endif

        var frames: [UInt] = []
        if pc != 0 { frames.append(pc) }

        let pointerSize = UInt(MemoryLayout<UInt>.size)
        var currentFp = fp
        var previousFp: UInt = 0
        var depth = 0
        while currentFp != 0 && depth < maxFrames {
            if currentFp <= previousFp { break }
            if currentFp % 16 != 0 { break }
            guard let fpPtr = UnsafePointer<UInt>(bitPattern: currentFp),
                  let lrPtr = UnsafePointer<UInt>(bitPattern: currentFp + pointerSize)
            else { break }
            let savedFp = fpPtr.pointee
            let savedLr = lrPtr.pointee & addressMask
            if savedLr == 0 { break }
            frames.append(savedLr)
            previousFp = currentFp
            currentFp = savedFp
            depth += 1
        }
        return frames
    }

    private static func symbolicate(_ address: UInt) -> String {
        let hex = "0x" + String(address, radix: 16)
        var info = dl_info()
        if dladdr(UnsafeRawPointer(bitPattern: address), &info) != 0, let namePtr = info.dli_sname {
            let symbol = String(cString: namePtr)
            let base = UInt(bitPattern: info.dli_saddr)
            let offset = address >= base ? address - base : 0
            return "\(hex) \(symbol) + \(offset)"
        }
        return hex
    }

    private static func binaryImagesJson(_ addresses: [UInt]) -> String? {
        var seen = Set<UInt>()
        var images: [[String: String]] = []
        for address in addresses {
            var info = dl_info()
            guard dladdr(UnsafeRawPointer(bitPattern: address), &info) != 0, let base = info.dli_fbase else { continue }
            let loadAddress = UInt(bitPattern: base)
            if !seen.insert(loadAddress).inserted { continue }
            var image = [
                "load_address": "0x" + String(loadAddress, radix: 16),
                "name": info.dli_fname.map { String(cString: $0) } ?? "",
            ]
            if let uuid = imageUUID(UnsafeRawPointer(base)) { image["uuid"] = uuid }
            images.append(image)
        }
        guard !images.isEmpty, let data = try? JSONSerialization.data(withJSONObject: images) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// LC_UUID of the loaded Mach-O image whose header is at `header`, dashed and uppercase.
    private static func imageUUID(_ header: UnsafeRawPointer) -> String? {
        let headerSize: Int
        switch header.load(as: UInt32.self) {
        case UInt32(MH_MAGIC_64): headerSize = MemoryLayout<mach_header_64>.size
        case UInt32(MH_MAGIC): headerSize = MemoryLayout<mach_header>.size
        default: return nil
        }
        let commandCount = header.load(fromByteOffset: 16, as: UInt32.self)
        var cursor = header + headerSize
        for _ in 0..<commandCount {
            let command = cursor.load(as: load_command.self)
            if command.cmd == UInt32(LC_UUID) {
                return UUID(uuid: cursor.load(as: uuid_command.self).uuid).uuidString
            }
            if command.cmdsize == 0 { return nil }
            cursor += Int(command.cmdsize)
        }
        return nil
    }
}
