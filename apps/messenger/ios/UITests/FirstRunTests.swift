// SPDX-License-Identifier: AGPL-3.0-only
import XCTest

/// A clean test installation. Do not enter an email or request a code.
final class FirstRunTests: XCTestCase {
    @MainActor func testEmptySignupAndLocalVault() throws {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launch()
        let email = app.textFields["email"]
        XCTAssertTrue(email.waitForExistence(timeout: 25))
        let send = app.buttons["Send my sign-in code"]
        XCTAssertTrue(send.exists)
        XCTAssertFalse(send.isEnabled)
        let vault = app.descendants(matching: .any)["offline-vault"].firstMatch
        if !vault.isHittable { app.swipeUp() }
        XCTAssertTrue(vault.waitForExistence(timeout: 6))
        vault.tap()
        XCTAssertTrue(app.navigationBars["Offline Vault"].waitForExistence(timeout: 12))
        XCTAssertFalse(app.buttons["Create identity"].exists)
        XCTAssertEqual(app.secureTextFields.count, 0)
        app.navigationBars.buttons.firstMatch.tap()
        XCTAssertTrue(email.waitForExistence(timeout: 8))
        XCTAssertFalse(send.isEnabled)
        app.terminate()
    }
}
