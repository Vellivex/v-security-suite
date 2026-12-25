// SPDX-License-Identifier: AGPL-3.0-only
import CoreTransferable
import Foundation
import UniformTypeIdentifiers

/// Isolate each take and each render. Ownership keeps files alive until the last
/// player/exporter lets go. Clean interrupted jobs on the next use after launch.
final class StudioDirectory: Sendable {
    private static let root: URL = {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent("Studio", isDirectory: true)
        try? FileManager.default.removeItem(at: root)
        return root
    }()
    let url: URL

    init() throws {
        let folder = Self.root.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
                                               attributes: [.protectionKey: FileProtectionType.complete])
        url = folder
    }

    func file(_ name: String) -> URL { url.appendingPathComponent(name) }

    func protect(_ file: URL) throws {
        try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: file.path)
    }

    deinit { try? FileManager.default.removeItem(at: url) }
}

struct StudioInput: Transferable, Sendable {
    static let sizeLimit = 100_000_000
    static let durationLimit = 120.0
    // A lifetime-only identity for manual video selections. Never exported.
    let sourceID = UUID()
    let directory: StudioDirectory
    let url: URL
    let kind: StudioKind

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try imported($0.file, as: .video) }
        FileRepresentation(importedContentType: .image) { try imported($0.file, as: .photo) }
    }

    private static func imported(_ source: URL, as kind: StudioKind) throws -> StudioInput {
        guard source.isFileURL, source.host == nil || source.host == "" else { throw StudioError.input }
        let attributes = try source.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey])
        guard attributes.isRegularFile == true, attributes.isSymbolicLink != true,
              let size = attributes.fileSize, size > 0 else { throw StudioError.input }
        guard size <= sizeLimit else { throw StudioError.large }
        let dir = try StudioDirectory()
        let suffix = source.pathExtension.lowercased()
        let known = ["jpg", "jpeg", "png", "gif", "heic", "heif", "webp", "avif", "mp4", "mov", "m4v", "3gp"]
        let dest = dir.file("input").appendingPathExtension(known.contains(suffix) ? suffix : "bin")
        // Create protected storage first. Do not inherit source permissions or
        // provider extended attributes. Bound the actual read independently.
        try Data().write(to: dest, options: .completeFileProtection)
        let input = try FileHandle(forReadingFrom: source)
        defer { try? input.close() }
        let output = try FileHandle(forWritingTo: dest)
        defer { try? output.close() }
        var count = 0
        while let bytes = try input.read(upToCount: 128 * 1024), !bytes.isEmpty {
            try Task.checkCancellation()
            count += bytes.count
            guard count <= size else { throw StudioError.input }
            try output.write(contentsOf: bytes)
        }
        guard count == size else { throw StudioError.input }
        try dir.protect(dest)
        return StudioInput(directory: dir, url: dest, kind: kind)
    }
}
