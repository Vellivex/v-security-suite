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

    private func marker(room: String, event: String) throws -> String {
        guard directory.isFileURL, directory.path != "/", room.hasPrefix("!"), event.hasPrefix("$"),
              [room,event].allSatisfy({ (2...256).contains($0.utf8.count) &&
                  $0.utf8.allSatisfy { (33...126).contains($0) } }) else { throw VxFailure.invalid }
        let digest = SHA256.hash(data: Data((room+"\0"+event).utf8))
        return "opened-"+Data(digest).sealedBase64URL
    }

    // Foundation can cache resource values on a URL after account erasure.
    // Resolve the parent afresh and distinguish a missing receipt from a missing store.
    private func inDirectory<T>(_ action: (Int32) throws -> T) throws -> T {
        let parent = directory.path.withCString { open($0,O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC) }
        guard parent >= 0 else { throw VxFailure.storage }
        defer { _ = close(parent) }
        let result = try action(parent)
        var check = stat(), current = stat()
        guard fstat(parent,&check) == 0, check.st_nlink > 0,
              directory.path.withCString({ lstat($0,&current) }) == 0,
              current.st_dev == check.st_dev, current.st_ino == check.st_ino else { throw VxFailure.storage }
        return result
    }

    func contains(room: String, event: String) throws -> Bool {
        let name = try marker(room:room,event:event)
        return try inDirectory { parent in
            var entry = stat()
            let status = name.withCString { fstatat(parent,$0,&entry,AT_SYMLINK_NOFOLLOW) }
            if status == 0 { return true }
            guard errno == ENOENT else { throw VxFailure.storage }
            return false
        }
    }

    /// Exclusive creation prevents two overlapping opens from releasing bytes.
    /// A partial write or failed sync leaves the marker in place and fails closed.
    func consume(room: String, event: String) throws {
        let name = try marker(room:room,event:event)
        try inDirectory { parent in
            let fd = name.withCString {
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
}
