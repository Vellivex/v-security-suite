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
    let directory: StudioDirectory
    let url: URL
    let kind: StudioKind

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .movie) { try imported($0.file, as: .video) }
        FileRepresentation(importedContentType: .image) { try imported($0.file, as: .photo) }
    }

    private static func imported(_ source: URL, as kind: StudioKind) throws -> StudioInput {
        let attributes = try source.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey, .isSymbolicLinkKey])
        guard attributes.isRegularFile == true, attributes.isSymbolicLink != true,
              let size = attributes.fileSize, size > 0 else { throw StudioError.input }
        guard size <= sizeLimit else { throw StudioError.large }
        let dir = try StudioDirectory()
        let ext = source.pathExtension
        let dest = dir.file("input").appendingPathExtension(ext)
        try FileManager.default.copyItem(at: source, to: dest)
        try dir.protect(dest)
        return StudioInput(directory: dir, url: dest, kind: kind)
    }
}
