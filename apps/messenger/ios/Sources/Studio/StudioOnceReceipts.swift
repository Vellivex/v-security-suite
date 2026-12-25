// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif
#if canImport(Darwin)
import Darwin
#else
import Glibc
#endif

/// Empty, hashed per-event markers are removed with the account's protected
/// session directory. The server separately enforces account-wide claims.
struct StudioOnceReceipts {
    let directory: URL

    private func marker(room: String, event: String) throws -> URL {
        guard directory.isFileURL, directory.path != "/", room.hasPrefix("!"), event.hasPrefix("$"),
              [room,event].allSatisfy({ (2...256).contains($0.utf8.count) &&
                  $0.utf8.allSatisfy { (33...126).contains($0) } }) else { throw VxFailure.invalid }
        let attributes = try directory.resourceValues(forKeys:[.isDirectoryKey,.isSymbolicLinkKey])
        guard attributes.isDirectory == true, attributes.isSymbolicLink != true else { throw VxFailure.storage }
        let digest = SHA256.hash(data: Data((room+"\0"+event).utf8))
        return directory.appendingPathComponent("opened-"+Data(digest).sealedBase64URL)
    }

    func contains(room: String, event: String) throws -> Bool {
        let url = try marker(room:room,event:event)
        do {
            _ = try FileManager.default.attributesOfItem(atPath:url.path)
            return true
        } catch let error as CocoaError where error.code == .fileReadNoSuchFile {
            return false
        }
    }

    /// Exclusive creation prevents two overlapping opens from releasing bytes.
    /// A partial write or failed sync leaves the marker in place and fails closed.
    func consume(room: String, event: String) throws {
        let file = try marker(room:room,event:event)
        let parent = directory.path.withCString { open($0,O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) }
        guard parent >= 0 else { throw VxFailure.storage }
        defer { _ = close(parent) }
        let fd = file.path.withCString {
            open($0,O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,mode_t(0o600))
        }
        guard fd >= 0 else {
            if errno == EEXIST { throw VxFailure.expired }
            throw VxFailure.storage
        }
        defer { _ = close(fd) }
        guard fsync(fd) == 0, fsync(parent) == 0 else { throw VxFailure.storage }
    }
}
