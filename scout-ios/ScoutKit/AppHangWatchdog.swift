import Foundation
import Scout

/// Main-thread hang / ANR watchdog. A background queue posts a heartbeat onto the main queue
/// every `pollInterval`; if the main thread doesn't service it within `threshold`, the hung main
/// thread's stack is taken then and the hang is reported when the main thread answers again, with
/// its whole length. The engine saves it meanwhile, so a hang the app doesn't survive (SIGKILL can
/// come first) is reported on the next launch. Adapted from the scout-flutter iOS `AppHangWatchdog`.
final class AppHangWatchdog {
    static let shared = AppHangWatchdog()

    private let queue = DispatchQueue(label: "io.base14.scout.hang", qos: .userInitiated)
    private var running = false
    private var thresholdMs: Double = 5000
    private var pollIntervalMs: Double = 1000
    private var lastHeartbeatNs: UInt64 = 0
    private var inHang = false
    private var hangStartNs: UInt64 = 0
    private var mainThreadPort: thread_t = thread_t(MACH_PORT_NULL)

    /// Call on the main thread (Scout.start runs at launch): captures the main thread's mach
    /// port so the watchdog can backtrace it from its background queue when it hangs.
    func start(thresholdMs: Double) {
        guard !running else { return }
        running = true
        self.thresholdMs = thresholdMs
        self.pollIntervalMs = max(200, thresholdMs / 5)
        mainThreadPort = ScoutThreadBacktrace.currentPort()
        lastHeartbeatNs = DispatchTime.now().uptimeNanoseconds
        queue.async { [weak self] in self?.loop() }
    }

    func stop() { running = false }

    private func loop() {
        while running {
            DispatchQueue.main.async { [weak self] in
                self?.lastHeartbeatNs = DispatchTime.now().uptimeNanoseconds
            }
            Thread.sleep(forTimeInterval: pollIntervalMs / 1000.0)
            let nowNs = DispatchTime.now().uptimeNanoseconds
            let heartbeatNs = lastHeartbeatNs
            let elapsedMs = Double(nowNs &- heartbeatNs) / 1_000_000.0
            if elapsedMs >= thresholdMs {
                if !inHang {
                    inHang = true
                    hangStartNs = heartbeatNs
                    let backtrace = ScoutThreadBacktrace.capture(mainThreadPort)
                    ScoutEngine.shared.hangStarted(
                        elapsedMs: Int64(elapsedMs),
                        mainThreadStack: backtrace.frames.joined(separator: "\n"),
                        binaryImagesJson: backtrace.binaryImagesJson
                    )
                } else {
                    ScoutEngine.shared.hangContinues(elapsedMs: Int64(elapsedMs))
                }
            } else if inHang {
                inHang = false
                // The heartbeats queued during the hang ran as soon as it ended.
                ScoutEngine.shared.hangEnded(durationMs: Int64(Double(heartbeatNs &- hangStartNs) / 1_000_000.0))
            }
        }
    }
}
