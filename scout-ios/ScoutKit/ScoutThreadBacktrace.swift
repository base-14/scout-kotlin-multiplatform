import Foundation
import Darwin
import MachO

/// Captures a backtrace of an arbitrary (typically the hung main) thread by suspending it,
/// reading its thread state via `thread_get_state`, and walking the frame-pointer chain. Frames
/// are named with `dladdr` once the thread runs again. Adapted from scout-flutter.
enum ScoutThreadBacktrace {
    private static let addressMask: UInt = 0x0000_FFFF_FFFF_FFFF

    /// Frame lines (`0x<addr> <symbol> + <offset>`, absolute addresses) and the images they fall
    /// in, as `anr.binary_images_json` (uuid, load address, `__TEXT` size, path), so the stack can
    /// be symbolicated against the app's dSYMs.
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
        var images: [[String: Any]] = []
        var dyld: [String: Any]??
        for address in addresses {
            var info = dl_info()
            if dladdr(UnsafeRawPointer(bitPattern: address), &info) != 0, let base = info.dli_fbase {
                let loadAddress = UInt(bitPattern: base)
                if !seen.insert(loadAddress).inserted { continue }
                images.append(image(
                    at: UnsafeRawPointer(base),
                    name: info.dli_fname.map { String(cString: $0) } ?? ""
                ))
                continue
            }
            // dyld isn't in the image list dladdr reads, so the frames that start every thread
            // came without an image and were taken for the app's last function.
            if dyld == nil { dyld = .some(dyldImage()) }
            guard let image = dyld ?? nil,
                  let base = image["_base"] as? UInt, let size = image["image_size"] as? UInt64,
                  address >= base, UInt64(address - base) < size
            else { continue }
            if seen.insert(base).inserted { images.append(image) }
        }
        let json = images.map { $0.filter { $0.key != "_base" } }
        guard !json.isEmpty, let data = try? JSONSerialization.data(withJSONObject: json) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// uuid, load address, `__TEXT` size (as KSCrash names it, so a frame past the image's end
    /// isn't matched to it) and path.
    private static func image(at header: UnsafeRawPointer, name: String) -> [String: Any] {
        let base = UInt(bitPattern: header)
        var image: [String: Any] = ["load_address": "0x" + String(base, radix: 16), "name": name, "_base": base]
        if let uuid = imageUUID(header) { image["uuid"] = uuid }
        if let size = textSize(header) { image["image_size"] = size }
        return image
    }

    /// The dyld image, from the task's dyld info (`dyld_all_image_infos.dyldImageLoadAddress`).
    private static func dyldImage() -> [String: Any]? {
        var info = task_dyld_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_dyld_info_data_t>.size / MemoryLayout<natural_t>.size)
        let kr = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_DYLD_INFO), $0, &count)
            }
        }
        guard kr == KERN_SUCCESS,
              let infos = UnsafePointer<dyld_all_image_infos>(bitPattern: UInt(info.all_image_info_addr)),
              infos.pointee.version >= 2,
              let header = infos.pointee.dyldImageLoadAddress
        else { return nil }
        let raw = UnsafeRawPointer(header)
        return image(at: raw, name: dylinkerName(raw) ?? "/usr/lib/dyld")
    }

    /// Size of the `__TEXT` segment of the 64-bit image whose header is at `header`.
    private static func textSize(_ header: UnsafeRawPointer) -> UInt64? {
        loadCommand(header) { cursor, cmd in
            guard cmd == UInt32(LC_SEGMENT_64) else { return nil }
            let segment = cursor.load(as: segment_command_64.self)
            let name = withUnsafeBytes(of: segment.segname) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
            return name == "__TEXT" ? segment.vmsize : nil
        }
    }

    /// The path a dyld image gives itself (`LC_ID_DYLINKER`).
    private static func dylinkerName(_ header: UnsafeRawPointer) -> String? {
        loadCommand(header) { cursor, cmd in
            guard cmd == UInt32(LC_ID_DYLINKER) else { return nil }
            let offset = cursor.load(as: dylinker_command.self).name.offset
            return String(cString: (cursor + Int(offset)).assumingMemoryBound(to: CChar.self))
        }
    }

    /// The first non-nil `match` over the load commands of the 64-bit image at `header`.
    private static func loadCommand<T>(_ header: UnsafeRawPointer, _ match: (UnsafeRawPointer, UInt32) -> T?) -> T? {
        guard header.load(as: UInt32.self) == UInt32(MH_MAGIC_64) else { return nil }
        let commandCount = header.load(fromByteOffset: 16, as: UInt32.self)
        var cursor = header + MemoryLayout<mach_header_64>.size
        for _ in 0..<commandCount {
            let command = cursor.load(as: load_command.self)
            if let found = match(cursor, command.cmd) { return found }
            if command.cmdsize == 0 { return nil }
            cursor += Int(command.cmdsize)
        }
        return nil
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
