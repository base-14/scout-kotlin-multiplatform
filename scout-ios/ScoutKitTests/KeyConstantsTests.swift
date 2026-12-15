import XCTest
import ScoutKit // only ScoutKit, as an app imports it

// An app sees the key constants through ScoutKit alone. Their values are checked against the
// Kotlin ones by SwiftKeysSyncTest in scout-core.
final class KeyConstantsTests: XCTestCase {
    func testAnAppCanFilterWithTheKeyConstants() {
        let filter: (String, inout [String: Any]) -> Bool = { name, attributes in
            if let url = attributes[Scout.Attributes.urlFull] as? String {
                attributes[Scout.Attributes.urlFull] = String(url.prefix { $0 != "?" })
            }
            if name == Scout.BeforeSend.log, let message = attributes[Scout.BeforeSend.logMessage] as? String {
                attributes[Scout.BeforeSend.logMessage] = message.replacingOccurrences(of: "a@b.com", with: "<email>")
            }
            return name != Scout.Spans.screenView
        }

        var http: [String: Any] = ["url.full": "https://api.example/pay?token=t"]
        XCTAssertTrue(filter("http.request", &http))
        XCTAssertEqual(http["url.full"] as? String, "https://api.example/pay")

        var log: [String: Any] = ["log.message": "payment failed for a@b.com"]
        XCTAssertTrue(filter("log", &log))
        XCTAssertEqual(log["log.message"] as? String, "payment failed for <email>")

        var screen: [String: Any] = [:]
        XCTAssertFalse(filter("screen_view", &screen))
    }
}
