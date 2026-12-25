// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Single local encrypted identity. Exclude the directory from backups before
/// creating its contents. Never accept a chat attachment as the identity source.
struct OfflineVaultStore {
    private let folder: URL
    private var url: URL { folder.appendingPathComponent("identity.json") }

    init(root: URL = URL.applicationSupportDirectory) {
        folder = root.appendingPathComponent("OfflineVault", isDirectory: true)
    }

    var exists: Bool { FileManager.default.fileExists(atPath: url.path) }

    func load() throws -> String {
        let size = try url.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0
        guard (1...20_000).contains(size) else { throw OfflineVaultFailure.invalid }
        let value = try String(contentsOf: url, encoding: .utf8)
        try Self.validate(value)
        return value
    }

    func saveNew(_ value: String) throws {
        try Self.validate(value)
        let manager = FileManager.default
        try manager.createDirectory(at: folder, withIntermediateDirectories: true,
                                    attributes: [.protectionKey: FileProtectionType.complete])
        var directory = folder
        var flags = URLResourceValues()
        flags.isExcludedFromBackup = true
        try directory.setResourceValues(flags)
        let temporary = folder.appendingPathComponent(UUID().uuidString)
        defer { try? manager.removeItem(at: temporary) }
        try Data(value.utf8).write(to: temporary, options: .completeFileProtection)
        try manager.moveItem(at: temporary, to: url)
    }

    func erase() throws {
        if FileManager.default.fileExists(atPath: folder.path) { try FileManager.default.removeItem(at: folder) }
    }

    private static func validate(_ value: String) throws {
        guard value.utf8.count <= 20_000,
              let object = try JSONSerialization.jsonObject(with: Data(value.utf8)) as? [String: Any],
              object.count == 5, object["type"] as? String == "VCVAULT2",
              let card = object["card"] as? [String: Any],
              let cardText = String(data: try JSONSerialization.data(withJSONObject: card), encoding: .utf8),
              try VCipherTransfer(cardText).kind == .card else { throw OfflineVaultFailure.invalid }
        for (field, range) in ["salt": 16...16, "iv": 12...12, "cipher": 16...12000] {
            guard let encoded = object[field] as? String, let bytes = Data(base64Encoded: encoded),
                  range.contains(bytes.count), bytes.base64EncodedString() == encoded else {
                throw OfflineVaultFailure.invalid
            }
        }
    }
}
