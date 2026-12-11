import XCTest
import Scout
@testable import ScoutKit

// The Swift beforeSend closure is handed to the Kotlin engine through Scout.engineFilter.
// These check that what the closure does to its dictionary is what the engine sees.
final class BeforeSendBridgeTests: XCTestCase {
    func testEditsMadeInSwiftReachTheEngine() {
        let filter = Scout.engineFilter { _, attributes in
            attributes["user.email"] = nil
            attributes["url.full"] = "https://api.example/pay"
            attributes["retry.count"] = 2
            attributes["cached"] = true
            attributes["ratio"] = 0.5
            return true
        }
        let attrs = NSMutableDictionary(dictionary: [
            "user.email": "a@b.com",
            "url.full": "https://api.example/pay?token=t",
            "http.response.status_code": KotlinLong(value: 200),
            "screen.name": "Checkout",
        ])

        XCTAssertTrue(filter("http.request", attrs))
        XCTAssertNil(attrs["user.email"])
        XCTAssertEqual(attrs["url.full"] as? String, "https://api.example/pay")
        XCTAssertEqual(attrs["screen.name"] as? String, "Checkout")
        XCTAssertTrue(attrs["http.response.status_code"] is KotlinLong, "engine values pass back unchanged")
        XCTAssertEqual((attrs["retry.count"] as? KotlinLong)?.int64Value, 2)
        XCTAssertEqual((attrs["cached"] as? KotlinBoolean)?.boolValue, true)
        XCTAssertEqual((attrs["ratio"] as? KotlinDouble)?.doubleValue, 0.5)
    }

    func testReturningFalseDropsTheItem() {
        let filter = Scout.engineFilter { name, _ in name != ScoutBeforeSend.shared.LOG }
        XCTAssertFalse(filter("log", NSMutableDictionary()))
        XCTAssertTrue(filter("screen_view", NSMutableDictionary()))
    }

    func testSwiftNumbersKeepTheirType() {
        let filter = Scout.engineFilter { _, attributes in
            attributes["int32"] = Int32(1)
            attributes["nsOne"] = NSNumber(value: 1)
            attributes["uint"] = UInt(7)
            attributes["float"] = Float(0.5)
            attributes["wholeDouble"] = 3.0
            attributes["flag"] = false
            return true
        }
        let attrs = NSMutableDictionary()
        XCTAssertTrue(filter("x", attrs))
        XCTAssertEqual((attrs["int32"] as? KotlinLong)?.int64Value, 1, "a 1 is not a boolean")
        XCTAssertEqual((attrs["nsOne"] as? KotlinLong)?.int64Value, 1)
        XCTAssertEqual((attrs["uint"] as? KotlinLong)?.int64Value, 7)
        XCTAssertEqual((attrs["float"] as? KotlinDouble)?.doubleValue, 0.5)
        XCTAssertEqual((attrs["wholeDouble"] as? KotlinDouble)?.doubleValue, 3.0)
        XCTAssertEqual((attrs["flag"] as? KotlinBoolean)?.boolValue, false)
    }

    func testEngineValuesMovedToAnotherKeyKeepTheirType() {
        let filter = Scout.engineFilter { _, attributes in
            attributes["renamed"] = attributes.removeValue(forKey: "count")
            return true
        }
        let attrs = NSMutableDictionary(dictionary: ["count": KotlinInt(value: 1)])
        XCTAssertTrue(filter("x", attrs))
        XCTAssertTrue(attrs["renamed"] is KotlinInt, "\(String(describing: attrs["renamed"]))")
    }

    // Starts the process-wide engine, so it stays out of the way of the live smoke test.
    func testStartHandsTheFilterToTheEngine() throws {
        try XCTSkipIf(ScoutSmokeTests.isLive, "the live smoke test owns the engine")
        final class Seen { let lock = NSLock(); var calls: [(String, String?)] = [] }
        let seen = Seen()
        Scout.start(
            serviceName: "before-send-test",
            endpoint: "http://127.0.0.1:9",
            sessionSampleRate: 100,
            enableCrashReporting: false,
            enableHttpTracking: false,
            enableScreenTracking: false,
            enableTapTracking: false,
            enableAnrTracking: false,
            enableLifecycleTracking: false,
            enableStartupTracking: false,
            beforeSend: { name, attributes in
                // Scout called from inside the filter is dropped, not filtered again forever.
                Scout.logDebug("from inside the filter")
                seen.lock.lock()
                seen.calls.append((name, attributes[ScoutBeforeSend.shared.LOG_MESSAGE] as? String))
                seen.lock.unlock()
                return false
            }
        )
        Scout.logInfo("hello from swift")

        seen.lock.lock()
        defer { seen.lock.unlock() }
        XCTAssertTrue(seen.calls.contains { $0.0 == "log" && $0.1 == "hello from swift" }, "\(seen.calls)")
        XCTAssertFalse(seen.calls.contains { $0.1 == "from inside the filter" }, "\(seen.calls)")
    }

    func testTheLogMessageCanBeEdited() {
        let key = ScoutBeforeSend.shared.LOG_MESSAGE
        let filter = Scout.engineFilter { _, attributes in
            attributes[key] = "payment failed for <email>"
            return true
        }
        let attrs = NSMutableDictionary(dictionary: [key: "payment failed for a@b.com"])
        XCTAssertTrue(filter("log", attrs))
        XCTAssertEqual(attrs[key] as? String, "payment failed for <email>")
    }
}
