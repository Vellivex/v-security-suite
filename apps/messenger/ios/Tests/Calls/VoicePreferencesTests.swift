// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class VoicePreferencesTests: XCTestCase {
    func testAccountDefaultsAndIndependentCallChoices() throws {
        let account = UUID()
        let fresh = try VoicePreferences.read(nil,account:account)
        XCTAssertEqual(fresh.voiceCall,.original)
        XCTAssertEqual(fresh.videoCall,.original)
        XCTAssertFalse(fresh.blur)
        var edit = fresh
        edit.voiceCall = .higher
        edit.videoCall = .deep
        edit.blur = true
        edit.note = .bright
        edit.clip = .muted
        let bytes = try edit.encoded(replacing:fresh,entitled:true)
        let saved = try VoicePreferences.read(bytes,account:account)
        XCTAssertEqual(edit,saved)
        XCTAssertEqual(saved.call(video:false).voice,.higher)
        XCTAssertFalse(saved.call(video:false).blur)
        XCTAssertEqual(saved.call(video:true).voice,.deep)
        XCTAssertTrue(saved.call(video:true).blur)
        XCTAssertThrowsError(try VoicePreferences.read(bytes,account:UUID()))
        XCTAssertThrowsError(try edit.encoded(replacing:VoicePreferences(account:UUID()),entitled:true))
    }

    func testMalformedOrUnsupportedChoiceNeverDecodesAsOriginal() throws {
        let id = UUID(), old = VoicePreferences(account:id)
        let data = try old.encoded(replacing:old,entitled:true)
        let body = try XCTUnwrap(JSONSerialization.jsonObject(with:data) as? [String:Any])
        for (field,value) in [("voiceCall","unknown"),("videoCall","Mute"),("clip",""),("note","Mute")] {
            var changed = body
            changed[field] = value
            let invalid = try JSONSerialization.data(withJSONObject:changed)
            XCTAssertThrowsError(try VoicePreferences.read(invalid,account:id))
        }
        for field in ["account","version","blur","voiceCall","videoCall","clip","note"] {
            var changed = body
            changed[field] = nil
            let invalid = try JSONSerialization.data(withJSONObject:changed)
            XCTAssertThrowsError(try VoicePreferences.read(invalid,account:id))
        }
        XCTAssertThrowsError(try VoicePreferences.read(Data(),account:id))
        XCTAssertThrowsError(try VoicePreferences.read(Data(repeating:0,count:1025),account:id))
    }

    func testReceiptLapsePreservesSelectionsButPermitsExplicitRemoval() throws {
        let account = UUID(), fresh = VoicePreferences(account:account)
        var saved = fresh
        saved.voiceCall = .lower
        saved.videoCall = .higher
        saved.note = .bright
        saved.clip = .muted
        saved.blur = true
        XCTAssertThrowsError(try saved.encoded(replacing:fresh,entitled:false))
        var edit = saved
        edit.voiceCall = .original
        edit.blur = false
        let data = try edit.encoded(replacing:saved,entitled:false)
        let loaded = try VoicePreferences.read(data,account:account)
        XCTAssertEqual(loaded.videoCall,.higher)
        XCTAssertEqual(loaded.note,.bright)
        XCTAssertEqual(loaded.clip,.muted)
        XCTAssertFalse(loaded.blur)
        XCTAssertEqual(loaded.voiceCall,.original)
        edit.clip = .deep
        XCTAssertThrowsError(try edit.encoded(replacing:saved,entitled:false))
        edit = loaded
        edit.blur = true
        XCTAssertThrowsError(try edit.encoded(replacing:loaded,entitled:false))
    }

    func testMediaReviewRequiresMatchingBaselineAndActiveAccess() {
        var prefs = VoicePreferences(account:UUID())
        prefs.voiceCall = .deep
        let saved = prefs.call(video:false)
        XCTAssertNil(saved.problem(current:saved,voice:.higher,blur:false,camera:false,entitled:true))
        XCTAssertEqual(saved.problem(current:saved,voice:.original,blur:false,camera:false,entitled:false),.expired)
        XCTAssertEqual(saved.problem(current:nil,voice:.original,blur:false,camera:false,entitled:true),.unavailable)
        prefs.voiceCall = .original
        let plain = prefs.call(video:false)
        XCTAssertEqual(saved.problem(current:plain,voice:.original,blur:false,camera:false,entitled:true),.changed)
        XCTAssertEqual(plain.problem(current:plain,voice:.bright,blur:false,camera:false,entitled:false),.expired)
        XCTAssertNil(plain.problem(current:plain,voice:.original,blur:false,camera:false,entitled:false))
        XCTAssertEqual(plain.problem(current:plain,voice:.original,blur:false,camera:true,entitled:true),.changed)
    }

    func testCameraOffOnlyExemptsTheUnusedCameraTreatment() {
        var prefs = VoicePreferences(account:UUID())
        prefs.blur = true
        let saved = prefs.call(video:true)
        XCTAssertEqual(saved.problem(current:saved,voice:.original,blur:false,camera:true,entitled:false),.expired)
        XCTAssertNil(saved.problem(current:saved,voice:.original,blur:false,camera:false,entitled:false))
        XCTAssertEqual(saved.problem(current:saved,voice:.original,blur:true,camera:false,entitled:true),.changed)
        prefs.videoCall = .bright
        let active = prefs.call(video:true)
        XCTAssertEqual(active.problem(current:active,voice:.original,blur:false,camera:false,entitled:false),.expired)
        XCTAssertEqual(saved.problem(current:active,voice:.bright,blur:false,camera:false,entitled:true),.changed)
    }

    func testStudioPresetsAndSingleItemOriginalConsent() throws {
        var saved = VoicePreferences(account:UUID())
        XCTAssertEqual(try saved.studioVoice(for:.note,entitled:true),.lower)
        XCTAssertEqual(try saved.studioVoice(for:.video,entitled:true),.muted)
        XCTAssertTrue(saved.permitsOriginal(.note,confirmed:false,current:saved))
        saved.note = .higher
        saved.clip = .deep
        XCTAssertEqual(try saved.studioVoice(for:.note,entitled:true),.higher)
        XCTAssertEqual(try saved.studioVoice(for:.video,entitled:true),.deep)
        XCTAssertThrowsError(try saved.studioVoice(for:.note,entitled:false))
        XCTAssertThrowsError(try saved.studioVoice(for:.video,entitled:false))
        XCTAssertFalse(saved.permitsOriginal(.note,confirmed:false,current:saved))
        XCTAssertFalse(saved.permitsOriginal(.video,confirmed:false,current:saved))
        XCTAssertTrue(saved.permitsOriginal(.note,confirmed:true,current:saved))
        XCTAssertTrue(saved.permitsOriginal(.video,confirmed:true,current:saved))
        XCTAssertTrue(saved.permitsOriginal(.video,hasAudio:false,confirmed:false,current:saved))
        XCTAssertFalse(saved.permitsOriginal(.note,confirmed:true,current:nil))
        XCTAssertFalse(saved.permitsOriginal(.video,confirmed:true,current:VoicePreferences(account:UUID())))
    }

    func testGlobalRecordingPreferencesRequireAccountReview() throws {
        let id = UUID(), old = try VoicePreferences.read(nil,account:id,legacy:true)
        XCTAssertTrue(old.needsRecordingReview)
        XCTAssertThrowsError(try old.studioVoice(for:.video,entitled:true))
        XCTAssertFalse(old.permitsOriginal(.note,confirmed:true,current:old))
        let data = try old.encoded(replacing:old,entitled:false)
        XCTAssertFalse(try VoicePreferences.read(data,account:id).needsRecordingReview)
    }

    #if canImport(Security)
    func testSavedChoicesFollowKeychainSessionAndAreErasedOnSignOut() throws {
        let store = VxStore(service:"com.vellivex.iphone.xctest.voice."+UUID().uuidString)
        let reply = try vxData(["user_id":"@vx_"+String(repeating:"a",count:32)+":messenger.vellivex.com",
                               "device_id":"FIXTURE","access_token":"local-unit-test-only"])
        var account = try VxSession(reply)
        defer { try? store.erase(account) }
        try store.save(account,fresh:true)
        let initial = try VoicePreferences.read(account.voicePreferences,account:account.id)
        var edit = initial
        edit.videoCall = .bright
        edit.blur = true
        account.voicePreferences = try edit.encoded(replacing:initial,entitled:true)
        try store.save(account)
        let saved = try XCTUnwrap(store.read())
        XCTAssertEqual(try VoicePreferences.read(saved.voicePreferences,account:saved.id),edit)
        try store.erase(account)
        XCTAssertNil(try store.read())
        account = try VxSession(reply)
        try store.save(account,fresh:true)
        XCTAssertNil(try store.read()?.voicePreferences)
        XCTAssertThrowsError(try VoicePreferences.read(saved.voicePreferences,account:account.id))
    }
    #endif
}
