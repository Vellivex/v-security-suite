// SPDX-License-Identifier: AGPL-3.0-only
import XCTest
@testable import Vellivex

final class ProtectionCopyReadTests: XCTestCase {
    func testClipboardExpiryOnlyClearsOnceAtDeadline() throws {
        var copies = ProtectionCopyPolicy()
        var revision = 52
        let receipt = try XCTUnwrap(copies.wrote(before:51,after:52,now:135))
        copies.clear(receipt.id,now:164.999,immediately:false,
                     revision:{ XCTFail("Early board access"); return revision },erase:{ XCTFail() })
        XCTAssertEqual(copies.latest,receipt)
        copies.clear(receipt.id,now:165,immediately:false,revision:{ revision },erase:{ revision += 1 })
        XCTAssertEqual(revision,53)
        XCTAssertNil(copies.latest)
        copies.clear(receipt.id,now:170,immediately:true,
                     revision:{ XCTFail("Already cleared"); return revision },erase:{ XCTFail() })
    }

    func testStaleTimerAndAnotherAppsNewCopyArePreserved() throws {
        var copies = ProtectionCopyPolicy()
        let old = try XCTUnwrap(copies.wrote(before:3,after:4,now:2))
        let latest = try XCTUnwrap(copies.wrote(before:4,after:5,now:5))
        copies.clear(old.id,now:33,immediately:true,revision:{ 5 },erase:{ XCTFail("New copy lost") })
        XCTAssertEqual(copies.latest,latest)
        // The current board is now owned by a different app.
        copies.clear(latest.id,now:34,immediately:true,revision:{ 6 },erase:{ XCTFail("Unrelated copy lost") })
        XCTAssertNil(copies.latest)
    }

    func testCaptureClearRetriesIfSystemDefersIt() throws {
        var copies = ProtectionCopyPolicy()
        let receipt = try XCTUnwrap(copies.wrote(before:1,after:2,now:50))
        XCTAssertNil(copies.wrote(before:2,after:2,now:51))
        XCTAssertEqual(copies.latest,receipt)
        var attempts = 0
        var revision = 2
        copies.clear(receipt.id,now:52,immediately:true,revision:{ revision },erase:{ attempts += 1 })
        XCTAssertEqual(copies.latest?.due,true)
        XCTAssertEqual(attempts,1)
        copies.clear(receipt.id,now:53,immediately:false,revision:{ revision },erase:{
            attempts += 1
            revision += 1
        })
        XCTAssertEqual(attempts,2)
        XCTAssertNil(copies.latest)
    }

    func testDeferredRemovalNeverTouchesAnotherCopyAndInvalidClockFailsClosed() throws {
        for now in [TimeInterval.nan, .infinity, -1] {
            var copies = ProtectionCopyPolicy()
            let receipt = try XCTUnwrap(copies.wrote(before:1,after:2,now:0))
            copies.clear(receipt.id,now:now,immediately:false,revision:{ 2 },erase:{})
            XCTAssertEqual(copies.latest?.due,true)
            copies.clear(receipt.id,now:1,immediately:false,revision:{ 3 },erase:{ XCTFail() })
            XCTAssertNil(copies.latest)
        }
    }

    func testCopyRequiresEveryGuard() {
        for flags in 0..<64 {
            XCTAssertEqual(ProtectionCopyPolicy.allowed(
                unlocked:flags & 1 == 0, maximum:flags & 2 != 0,
                captured:flags & 4 != 0, foreground:flags & 8 == 0,
                focused:flags & 16 == 0, marked:flags & 32 != 0),flags == 0)
        }
    }

    func testSelectionValidatesExactUTF16BoundariesAndDraft() {
        let value = "a📨e\u{301}Z"
        func part(_ start: Int,_ length: Int) -> String? {
            ProtectionCopyPolicy.selection(NSRange(location:start,length:length),in:value,expected:value)
        }
        XCTAssertEqual(part(1,2),"📨")
        XCTAssertEqual(part(3,2),"e\u{301}")
        XCTAssertEqual(part(0,6),value)
        XCTAssertNil(part(1,1))
        XCTAssertNil(part(3,1))
        XCTAssertNil(part(2,2))
        XCTAssertNil(part(0,0))
        XCTAssertNil(part(-1,1))
        XCTAssertNil(part(0,-1))
        XCTAssertNil(part(0,Int.max))
        XCTAssertNil(part(NSNotFound,1))
        XCTAssertNil(ProtectionCopyPolicy.selection(NSRange(location:0,length:1),in:value,expected:"a📨éZ"))
        XCTAssertNil(ProtectionCopyPolicy.selection(NSRange(location:0,length:1),in:value,expected:"edited"))
    }

    func testEveryUTF16CutOfJoinedEmojiFlagsAccentsAndLineBreaks() {
        let pieces = ["x", "🧑🏽‍💻", "🇬🇧", "e\u{301}", "\r\n", "1️⃣", "🧑‍🧑‍🧒", "z"]
        let text = pieces.joined()
        let offsets = (0...pieces.count).map { pieces.prefix($0).joined().utf16.count }
        for a in 0..<text.utf16.count {
            for b in (a+1)...text.utf16.count {
                let result = ProtectionCopyPolicy.selection(
                    NSRange(location:a,length:b-a),in:text,expected:text)
                if let first = offsets.firstIndex(of:a), let last = offsets.firstIndex(of:b) {
                    XCTAssertEqual(result,pieces[first..<last].joined())
                } else {
                    XCTAssertNil(result)
                }
            }
        }
    }

    func testReadDragReachesLastLineAndReverses() {
        var hold = ProtectionReadSession()
        XCTAssertEqual(hold.offset(height:900),0)
        hold.move(x:1,y:-90,start:410)
        XCTAssertEqual(hold.offset(height:200),0)
        XCTAssertEqual(hold.offset(height:220),0)
        XCTAssertEqual(hold.offset(height:.nan),0)
        XCTAssertEqual(hold.offset(height:900),340)
        XCTAssertEqual(hold.offset(height:230),10)
        hold.move(x:4,y:-400,start:410)
        XCTAssertEqual(hold.offset(height:900),680)
        hold.move(x:2,y:1,start:410)
        XCTAssertEqual(hold.offset(height:900),0)
        hold.move(x:0,y:-44,start:60)
        XCTAssertEqual(hold.offset(height:2000),1780)
        XCTAssertFalse(hold.ended)
    }

    func testReadCancellationRequiresANewPress() {
        for (x,y,start) in [(CGFloat(32),CGFloat(0),CGFloat(90)),(-32,0,90),(.nan,0,90),(0,.infinity,90),(0,0,.nan)] {
            var hold = ProtectionReadSession()
            hold.move(x:x,y:y,start:start)
            XCTAssertTrue(hold.ended)
            hold.move(x:0,y:-100,start:90)
            XCTAssertTrue(hold.ended)
            XCTAssertEqual(hold.offset(height:500),0)
        }
    }

    func testReadWindowCaptureAndExactContentChanges() {
        for flags in 0..<8 {
            XCTAssertEqual(ProtectionReadSession.canBegin(active:flags & 1 == 0,keyWindow:flags & 2 == 0,
                                                           captured:flags & 4 != 0),flags == 0)
        }
        let identity = ProtectionReadIdentity("é",maximum:false)
        XCTAssertEqual(identity,ProtectionReadIdentity("é",maximum:false))
        XCTAssertNotEqual(identity,ProtectionReadIdentity("e\u{301}",maximum:false))
        XCTAssertNotEqual(identity,ProtectionReadIdentity("é",maximum:true))
        XCTAssertNotEqual(identity,ProtectionReadIdentity("another message",maximum:false))
        XCTAssertEqual(String(reflecting:identity),"Private message")
        XCTAssertEqual(String(describing:identity),"Private message")
    }
}

#if canImport(UIKit)
import UIKit

final class ProtectionDraftFieldTests: XCTestCase {
    @MainActor func testPrivateResponderCopyAndCutRequireSuccessfulTransfer() {
        let field = ProtectionDraftTextView()
        field.configure()
        field.resetDraft("One two")
        field.selectedRange = NSRange(location:4,length:3)
        var copied = [String]()
        var allowed = true
        field.transfer = { value, range in
            guard allowed, let fragment = ProtectionCopyPolicy.selection(range,in:value,expected:"One two") else { return false }
            copied.append(fragment)
            return true
        }
        field.copy(nil)
        XCTAssertEqual(copied,["two"])
        XCTAssertEqual(field.text,"One two")
        allowed = false
        field.cut(nil)
        XCTAssertEqual(field.text,"One two")
        XCTAssertEqual(copied,["two"])
        allowed = true
        field.cut(nil)
        XCTAssertEqual(copied,["two","two"])
        XCTAssertEqual(field.text,"One ")
        field.discard()
        XCTAssertEqual(field.text,"")
        XCTAssertNil(field.transfer)
    }

    @MainActor func testEditedDraftIsNotCutAndPredictionAndDragAreDisabled() {
        let field = ProtectionDraftTextView()
        field.configure()
        XCTAssertEqual(field.autocorrectionType,.no)
        XCTAssertEqual(field.inlinePredictionType,.no)
        XCTAssertEqual(field.spellCheckingType,.no)
        XCTAssertNotEqual(field.textDragInteraction?.isEnabled,true)
        field.resetDraft("Old")
        field.selectedRange = NSRange(location:0,length:3)
        field.transfer = { [weak field] _,range in
            field?.resetDraft("New")
            field?.selectedRange = range
            return true
        }
        field.cut(nil)
        XCTAssertEqual(field.text,"New")
        field.discard()
    }
}
#endif
