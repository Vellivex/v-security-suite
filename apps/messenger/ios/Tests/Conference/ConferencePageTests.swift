// SPDX-License-Identifier: AGPL-3.0-only
#if targetEnvironment(simulator)
import XCTest
import UIKit
import WebKit
@testable import Vellivex

final class ConferencePageTests: XCTestCase {
    // No Matrix credentials, permissions, token, account or membership.
    // This stops at the bundled widget's own version negotiation.
    @MainActor func testBundledConferenceBootsWithoutACall() async throws {
        let hash = "#?widgetId=vx-instrumentation&parentUrl=https%3A%2F%2Fcall.invalid&userId=%40tester%3Afixture.test&deviceId=TEST&roomId=%21private%3Afixture.test&baseUrl=https%3A%2F%2Fmessenger.example.test&intent=start_call_voice&confineToRoom=true&allowIceFallback=false&perParticipantE2EE=true"
        let page = try ConferencePage(fragment:hash,voice:"Bright",blur:false,saveData:false)
        var failed = false, ready = false
        let browser = ConferenceBrowser(page:page,video:false,effects:true,capture:false,authorized:{ true },receive:{ raw in
            guard let value = try? vxObject(Data(raw.utf8)), value["widgetId"] as? String == "vx-instrumentation",
                  value["api"] as? String == "fromWidget" else { failed = true; return }
            if value["action"] as? String == "supported_api_versions" { ready = true }
        },failure:{ failed = true })
        defer { browser.close() }
        let deadline = ContinuousClock.now.advanced(by:.seconds(75))
        while .now < deadline && !ready && !failed {
            if browser.view.window == nil, UIApplication.shared.applicationState == .active,
               let host = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene })
                    .flatMap(\.windows).first(where: { $0.isKeyWindow }) {
                browser.view.frame = host.bounds
                host.addSubview(browser.view)
            }
            browser.mount()
            try await Task.sleep(for:.milliseconds(100))
        }
        XCTAssertTrue(ready && !failed && browser.started,"Conference startup failed. Stage " + browser.stage)
        XCTAssertEqual(browser.view.microphoneCaptureState,.none)
        XCTAssertEqual(browser.view.cameraCaptureState,.none)
    }
}
#endif
