// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import XCTest
@testable import Vellivex

final class StudioPolicyTests: XCTestCase {
    func testNoUneditedPhotoVideoOrNote() throws {
        for preset in StudioVoice.allCases {
            let choice = StudioOptions(mask: .none, voice: preset)
            XCTAssertFalse(choice.applicable(to: .photo))
            XCTAssertEqual(choice.applicable(to: .note), preset.cents != nil)
            XCTAssertEqual(choice.applicable(to: .video), preset != .original)
        }
        XCTAssertFalse(StudioOptions(mask: .area).applicable(to: .video))
        XCTAssertThrowsError(try StudioOptions(mask: .area).protectedRects(faces: []))
    }

    func testTopLeftSelectionsMapToUprightPixelsAndRejectInvalidRegions() throws {
        let region = CGRect(x: 0.1, y: 0.1, width: 0.4, height: 0.25)
        var choice = StudioOptions(mask: .area, regions: [region])
        let normalized = try XCTUnwrap(choice.protectedRects(faces: []).first)
        XCTAssertEqual(normalized.minX, 0.1, accuracy: 0.0001)
        XCTAssertEqual(normalized.minY, 0.65, accuracy: 0.0001)
        XCTAssertEqual(normalized.size, region.size)
        choice.regions.append(CGRect(x: 0, y: 0.9, width: 0.5, height: 0.3))
        XCTAssertFalse(choice.applicable(to: .photo))
        choice.regions = Array(repeating: region, count: 9)
        XCTAssertThrowsError(try choice.protectedRects(faces: []))
    }

    func testDetectionMissesAndInvalidDetectionsCoverTheWholeFrame() throws {
        let choice = StudioOptions(mask: .faces)
        XCTAssertEqual(try choice.protectedRects(faces: []), [StudioOptions.bounds])
        XCTAssertEqual(try choice.protectedRects(faces: [.zero]), [StudioOptions.bounds])
        let face = CGRect(x: 0, y: 0.75, width: 0.16, height: 0.25)
        let region = try XCTUnwrap(choice.protectedRects(faces: [face]).first)
        XCTAssertTrue(region.contains(face))
        XCTAssertTrue(region.width > face.width)
        XCTAssertTrue(StudioOptions.bounds.contains(region))
    }

    func testMediaContainerHeaderRejectsPlaylistsEmptyAndTruncatedImports() {
        let header = Data([0, 0, 0, 24]) + Data("ftypisom".utf8)
        XCTAssertTrue(StudioKind.isMovieContainer(header))
        XCTAssertFalse(StudioKind.isMovieContainer(Data()))
        XCTAssertFalse(StudioKind.isMovieContainer(header.dropLast()))
        XCTAssertFalse(StudioKind.isMovieContainer(Data("#EXTM3U\ntrack.m4s".utf8)))
        XCTAssertFalse(StudioKind.isMovieContainer(Data([0, 0, 0, 8]) + Data("ftypisom".utf8)))
    }
}
