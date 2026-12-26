// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Search the visible timeline only. No snapshots, OS index or server query.
/// Concealed messages must produce the same result for any possible query.
enum VxMessageSearch {
    static func include(_ text: @autoclosure () -> String?, expires: Int64, now: Int64,
                        query: String, concealed: Bool) -> Bool {
        guard expires > now else { return false }
        guard !concealed, !query.isEmpty else { return true }
        guard query.utf8.count <= 4096, let value = text(), VxScheduledText.valid(value) else { return false }
        return value.localizedCaseInsensitiveContains(query)
    }
}
