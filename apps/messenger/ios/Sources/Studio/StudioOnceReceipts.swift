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
        let digest = SHA256.hash(data: Data((room+"\0"+event).utf8))
        return directory.appendingPathComponent("opened-"+Data(digest).sealedBase64URL)
    }

    // URL resource values may still describe a directory after sign-out
    // deleted it. Only a missing marker inside an open directory means new.
    private func openParent() throws -> Int32 {
        let parent = directory.path.withCString { open($0,O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) }
        guard parent >= 0 else { throw VxFailure.storage }
        return parent
    }

    func contains(room: String, event: String) throws -> Bool {
        let url = try marker(room:room,event:event)
        let parent = try openParent()
        defer { _ = close(parent) }
        var entry = stat()
        let found = url.lastPathComponent.withCString { fstatat(parent,$0,&entry,AT_SYMLINK_NOFOLLOW) }
        if found == 0 { return true }
        guard errno == ENOENT else { throw VxFailure.storage }
        var folder = stat()
        guard fstat(parent,&folder) == 0, folder.st_nlink > 0 else { throw VxFailure.storage }
        return false
    }

    /// Exclusive creation prevents two overlapping opens from releasing bytes.
    /// A partial write or failed sync leaves the marker in place and fails closed.
    func consume(room: String, event: String) throws {
        let file = try marker(room:room,event:event)
        let parent = try openParent()
        defer { _ = close(parent) }
        // Resolve only the marker name relative to the directory we opened.
        // A renamed or replaced session path cannot redirect the write.
        let fd = file.lastPathComponent.withCString {
            openat(parent,$0,O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC,mode_t(0o600))
        }
        guard fd >= 0 else {
            if errno == EEXIST { throw VxFailure.expired }
            throw VxFailure.storage
        }
        defer { _ = close(fd) }
        guard fsync(fd) == 0, fsync(parent) == 0 else { throw VxFailure.storage }
    }
}
