import Foundation
import Scout
#if canImport(UIKit)
import UIKit
#endif

/// Main-thread hang / ANR watchdog. A background queue posts a heartbeat onto the main queue
/// every `pollInterval`; if the main thread doesn't service it within `threshold`, the hung main
/// thread's stack is taken then and the hang is reported when the main thread answers again, with
/// its whole length. The engine saves it meanwhile, so a hang the app doesn't survive (SIGKILL can
/// come first) is reported on the next launch. Paused while the app is in the background, where
/// iOS suspends it. Adapted from the scout-flutter iOS `AppHangWatchdog`.
final class AppHangWatchdog {
    static let shared = AppHangWatchdog()

    private let queue = DispatchQueue(label: "io.base14.scout.hang", qos: .userInitiated)
    private var running = false
    private var paused = false
    private var thresholdMs: Double = 5000
    private var pollIntervalMs: Double = 1000
    private var lastHeartbeatNs: UInt64 = 0
    private var inHang = false
    private var hangStartNs: UInt64 = 0
    /// After a sleep that overran: when this thread ran again, and until when to hold off.
    private var stalledAtNs: UInt64 = 0
    private var graceUntilNs: UInt64 = 0
    /// The heartbeat the last grace was given for: one grace per heartbeat (see the loop).
    private var graceHeartbeatNs: UInt64?
    /// How much later than asked a sleep may end before this thread counts as stalled.
    private var stallSlackMs: Double = 1000
    private var pausedAtNs: UInt64 = 0
    private var mainThreadPort: thread_t = thread_t(MACH_PORT_NULL)

    /// Call on the main thread (Scout.start runs at launch): captures the main thread's mach
    /// port so the watchdog can backtrace it from its background queue when it hangs.
    func start(thresholdMs: Double) {
        guard !running else { return }
        running = true
        self.thresholdMs = thresholdMs
        self.pollIntervalMs = max(200, thresholdMs / 5)
        self.stallSlackMs = max(pollIntervalMs / 2, min(1000, thresholdMs - 2 * pollIntervalMs))
        mainThreadPort = ScoutThreadBacktrace.currentPort()
        lastHeartbeatNs = DispatchTime.now().uptimeNanoseconds
        observeBackground()
        queue.async { [weak self] in self?.loop() }
    }

    func stop() { running = false }

    /// The time the app spends suspended in the background is no hang.
    private func observeBackground() {
        #if canImport(UIKit)
        let center = NotificationCenter.default
        center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            self?.pausedAtNs = DispatchTime.now().uptimeNanoseconds
            self?.paused = true
        }
        center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            guard let self else { return }
            self.lastHeartbeatNs = DispatchTime.now().uptimeNanoseconds
            self.paused = false
        }
        #endif
    }

    private func loop() {
        while running {
            if paused {
                // Here, not in the foreground observer: only this queue touches the grace.
                graceUntilNs = 0
                graceHeartbeatNs = nil
                // Paused on the main thread, so a hang this watchdog saw had ended by then.
                if inHang {
                    inHang = false
                    ScoutEngine.shared.hangEnded(durationMs: Int64(Double(pausedAtNs &- hangStartNs) / 1_000_000.0))
                }
                Thread.sleep(forTimeInterval: pollIntervalMs / 1000.0)
                continue
            }
            DispatchQueue.main.async { [weak self] in
                self?.lastHeartbeatNs = DispatchTime.now().uptimeNanoseconds
            }
            let sleptFromNs = DispatchTime.now().uptimeNanoseconds
            Thread.sleep(forTimeInterval: pollIntervalMs / 1000.0)
            let nowNs = DispatchTime.now().uptimeNanoseconds
            let heartbeatNs = lastHeartbeatNs
            if Double(nowNs &- sleptFromNs) / 1_000_000.0 > pollIntervalMs * 2 + stallSlackMs,
               heartbeatNs != graceHeartbeatNs {
                // This thread didn't run either (the process was suspended or stopped, or the CPU
                // starved it), so the main thread may simply not have had a turn: give it one
                // threshold's time to answer before judging. Once per heartbeat: under steady
                // starvation every sleep overruns, and a grace renewed each time would never let
                // a main thread that stopped answering be judged. Mirrors the engine's HangDetector.
                stalledAtNs = nowNs
                graceUntilNs = nowNs &+ UInt64(thresholdMs * 1_000_000)
                graceHeartbeatNs = heartbeatNs
            }
            // Still waiting for the main thread's first answer since the stall. If it doesn't
            // answer within the grace period, its silence since the stall is judged: the time
            // the process was frozen is no hang. Only the first overrun per heartbeat sets the
            // stall, so steady starvation still adds up.
            if nowNs < graceUntilNs && heartbeatNs < stalledAtNs { continue }
            let elapsedMs = Double(nowNs &- max(heartbeatNs, stalledAtNs)) / 1_000_000.0
            if elapsedMs >= thresholdMs {
                if !inHang {
                    inHang = true
                    // Not before the stall: the main thread may have had no turn during it.
                    hangStartNs = max(heartbeatNs, stalledAtNs)
                    let backtrace = ScoutThreadBacktrace.capture(mainThreadPort)
                    ScoutEngine.shared.hangStarted(
                        elapsedMs: Int64(Double(nowNs &- hangStartNs) / 1_000_000.0),
                        mainThreadStack: backtrace.frames.joined(separator: "\n"),
                        binaryImagesJson: backtrace.binaryImagesJson
                    )
                } else {
                    ScoutEngine.shared.hangContinues(elapsedMs: Int64(Double(nowNs &- hangStartNs) / 1_000_000.0))
                }
            } else if inHang {
                inHang = false
                // The heartbeats queued during the hang ran as soon as it ended.
                ScoutEngine.shared.hangEnded(durationMs: Int64(Double(heartbeatNs &- hangStartNs) / 1_000_000.0))
            }
        }
    }
}
