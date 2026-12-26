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

    func testManualVideoAreaInterpolatesBothCornersAndHoldsOutsideTheMove() throws {
        let source = UUID()
        func frame(_ seconds: Double) -> StudioVideoFrame {
            StudioVideoFrame(sourceID: source, duration: 10, seconds: seconds)
        }
        let start = CGRect(x: 0.1, y: 0.1, width: 0.2, height: 0.2)
        let end = CGRect(x: 0.5, y: 0.3, width: 0.4, height: 0.4)
        let fixed = CGRect(x: 0.0, y: 0.8, width: 0.1, height: 0.2)
        let movement = StudioMovement(start: .init(time: frame(2), area: start),
                                      end: .init(time: frame(6), area: end))
        let choice = StudioOptions(mask: .area, treatment: .cover, voice: .muted,
                                   regions: [fixed], movement: movement)
        XCTAssertTrue(choice.applicable(to: .video))
        XCTAssertFalse(choice.applicable(to: .photo))
        XCTAssertFalse(choice.applicable(to: .note))
        // A compositor can request frames in any order.
        for time in [8, 0, 6, 2, 4, 6, 0] {
            let boxes = try choice.protectedRects(faces: [], frame: frame(Double(time)))
            XCTAssertEqual(boxes.count, 2)
            XCTAssertEqual(boxes[0], CGRect(x: 0, y: 0, width: 0.1, height: 0.2))
            let phase = CGFloat(max(0, min(1, Double(time - 2) / 4)))
            XCTAssertEqual(boxes[1].minX, 0.1 + phase * 0.4, accuracy: 0.00001)
            XCTAssertEqual(boxes[1].minY, 0.7 - phase * 0.4, accuracy: 0.00001)
            XCTAssertEqual(boxes[1].width, 0.2 + phase * 0.2, accuracy: 0.00001)
            XCTAssertEqual(boxes[1].height, 0.2 + phase * 0.2, accuracy: 0.00001)
        }
    }

    func testMovingAreasRejectMissingCrossClipOrInvalidTimesEvenWithFixedRegions() throws {
        let source = UUID()
        let box = CGRect(x: 0.1, y: 0.1, width: 0.2, height: 0.2)
        func time(_ seconds: Double, length: Double = 10) -> StudioVideoFrame {
            StudioVideoFrame(sourceID: source, duration: length, seconds: seconds)
        }
        let first = StudioMovement.Keyframe(time: time(2), area: box)
        let last = StudioMovement.Keyframe(time: time(6), area: box)
        let valid = StudioMovement(start: first, end: last)
        var choice = StudioOptions(mask: .area, regions: [box], movement: valid)
        XCTAssertThrowsError(try choice.protectedRects(faces: []))
        for bad in [time(-1), time(10), time(11), time(.nan), time(.infinity), time(5, length: .nan),
                    time(5, length: .infinity), time(5, length: 0), time(5, length: 8),
                    StudioVideoFrame(sourceID: UUID(), duration: 10, seconds: 5)] {
            XCTAssertThrowsError(try choice.protectedRects(faces: [], frame: bad))
            let path = StudioMovement(start: first, end: .init(time: bad, area: box))
            XCTAssertFalse(path.ready)
            XCTAssertThrowsError(try path.area(at: time(3)))
        }
        for invalid in [StudioMovement(), StudioMovement(start: first), StudioMovement(end: last),
                        StudioMovement(start: first, end: first), StudioMovement(start: last, end: first)] {
            choice.movement = invalid
            XCTAssertFalse(choice.applicable(to: .video))
            XCTAssertThrowsError(try choice.protectedRects(faces: [], frame: time(3)))
        }
        choice.movement = valid
        for mask in [StudioMask.faces, .whole, .none] {
            choice.mask = mask
            XCTAssertFalse(choice.applicable(to: .video))
            XCTAssertThrowsError(try choice.protectedRects(faces: [], frame: time(3)))
        }
        XCTAssertFalse(valid.canDraw(at: time(6), editingEnd: false))
        XCTAssertFalse(valid.canDraw(at: time(2), editingEnd: true))
        XCTAssertFalse(StudioMovement().canDraw(at: time(4), editingEnd: true))
        XCTAssertTrue(valid.canDraw(at: time(3), editingEnd: false))
        XCTAssertTrue(valid.canDraw(at: time(3), editingEnd: true))
    }

    func testMovingAreaRespectsTheEightAreaLimitAndNormalizedBounds() throws {
        let source = UUID()
        func time(_ seconds: Double) -> StudioVideoFrame {
            StudioVideoFrame(sourceID: source, duration: 11, seconds: seconds)
        }
        let box = CGRect(x: 0, y: 0, width: 0.1, height: 0.3)
        let end = CGRect(x: 0.7, y: 0.9, width: 0.3, height: 0.1)
        let path = StudioMovement(start: .init(time: time(0), area: box), end: .init(time: time(10), area: end))
        var choice = StudioOptions(mask: .area, voice: .original,
                                   regions: Array(repeating: box, count: 7), movement: path)
        XCTAssertTrue(choice.applicable(to: .video))
        for step in 0...100 {
            let areas = try choice.protectedRects(faces: [], frame: time(Double(step) / 10))
            XCTAssertEqual(areas.count, 8)
            XCTAssertTrue(areas.allSatisfy(StudioOptions.valid))
        }
        choice.regions.append(box)
        XCTAssertFalse(choice.applicable(to: .video))
        XCTAssertThrowsError(try choice.protectedRects(faces: [], frame: time(3)))
        choice.regions = []
        for bad in [CGRect.null, .infinite, .zero, CGRect(x: 0, y: 0, width: 0.001, height: 0.1),
                    CGRect(x: 0.5, y: 0.5, width: -0.1, height: 0.1),
                    CGRect(x: CGFloat.nan, y: 0, width: 0.1, height: 0.1),
                    CGRect(x: 0.5, y: 0.5, width: 0.1, height: 0.51)] {
            choice.movement?.end = .init(time: time(10), area: bad)
            XCTAssertFalse(choice.applicable(to: .video))
            XCTAssertThrowsError(try choice.protectedRects(faces: [], frame: time(0)))
        }
    }
}
