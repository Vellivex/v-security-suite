// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ConferenceAdmissionTests: XCTestCase {
    func testConferenceRequiresExistingComparisonAndBothPinnedDevices() {
        let direct = VxPair(owner:"a",peer:"b",room:"!fixture",mine:"mine",other:"theirs",tag:"one",continuity:"saved")
        func matches(_ compared: Bool = true, pin: String? = "saved", owner: String = "a", peer: String = "b",
                     mine: String = "mine", other: String = "theirs", continuity: String = "saved",
                     room: String = "conference") -> Bool {
            let participant = VxPair(owner:owner,peer:peer,room:room,mine:mine,other:other,tag:"two",continuity:continuity)
            return ConferenceAdmission.matches(direct:direct,compared:compared,pin:pin,participant:participant)
        }
        XCTAssertTrue(matches())
        XCTAssertFalse(matches(false))
        XCTAssertFalse(matches(pin:nil))
        XCTAssertFalse(matches(pin:""))
        XCTAssertFalse(matches(pin:"other"))
        XCTAssertFalse(matches(owner:"replacement"))
        XCTAssertFalse(matches(peer:"unknown"))
        XCTAssertFalse(matches(mine:"replacement"))
        XCTAssertFalse(matches(other:"new"))
        XCTAssertFalse(matches(continuity:"changed"))
        XCTAssertFalse(matches(room:"!direct"))
    }

    @MainActor func testNoGroupOrConferenceBeforeSessionAndOutsideForeground() async throws {
        let model = VxMessenger()
        XCTAssertFalse(model.groupsAvailable)
        XCTAssertFalse(model.conferenceAllowed("fixture"))
        XCTAssertThrowsError(try model.loadGroups())
        XCTAssertThrowsError(try model.changeGroups { _ in XCTFail("Opened a group without a session") })
        await model.refreshGroups()
        XCTAssertNil(model.groupBook)
        XCTAssertTrue(model.groups.isEmpty)
        XCTAssertFalse(model.conference.busy)
    }

    func testMaximumHoldsGroupsAndConferenceEvenWithComparedContacts() {
        for mode in [VGuardMaximum.Status.unavailable, .checking, .offline, .dns, .proxy, .unknown, .stale, .text] {
            for action in [VGuardMaximum.Action.privateGroup, .conference] {
                XCTAssertFalse(VGuardMaximum.allows(action,mode:mode,previouslyCompared:true,trustedRoom:true,conflict:false))
            }
        }
    }
}
