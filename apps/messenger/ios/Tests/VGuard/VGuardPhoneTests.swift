// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class VGuardPhoneTests: XCTestCase {
    @MainActor func testUnstartedMessengerCannotOpenVGuardOrReadDeviceState() async {
        // Never load saved credentials, start Messenger or contact a service.
        let model = VxMessenger()
        let protection = DeviceProtection()
        XCTAssertNil(VGuardPhone.scope(model, protection))
        XCTAssertNil(VGuardPhone.scan(model, protection))
        guard let obsolete = VGuardScope(account: ("synthetic", "old", true), visibleUser: "synthetic",
                                         expiry: 110, now: 100, ready: true, foreground: true,
                                         unlocked: true, captured: false) else {
            XCTFail("Expected a synthetic scope")
            return
        }
        await VGuardPhone.observe(scope: obsolete, model: model, protection: protection) { _ in
            XCTFail("Read settings after the session ended")
            return false
        }
    }
}
