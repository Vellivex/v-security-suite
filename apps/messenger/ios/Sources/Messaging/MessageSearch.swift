// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// Search the visible timeline only. No snapshots, OS index or server query.
/// Concealed messages must produce the same result for any possible query.
enum VxMessageSearch {
    enum Filter: String, CaseIterable {
        case all = "All", sent = "Sent", received = "Received", media = "Media", files = "Files"
        case audio = "Audio", links = "Links", pinned = "Pinned"
    }

    // The Android search surface excludes every temporary, closed, hidden
    // or view-once row, even if a query only matches its sender or file name.
    static func match(_ item: VxDirectItem, now: Int64, query: String, filter: Filter,
                      sender: String, concealed: Bool) -> Bool {
        let row = item.row
        guard !concealed, row.at <= now, row.expires == .max, row.onceClosed != true,
              query.utf8.count <= 4096, !StudioOnce.recognizes(row.body) else { return false }
        let needle = query.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !needle.isEmpty || filter != .all else { return false }
        let message: String
        let kind: String
        if row.canRespond, let text = item.text {
            message = text
            kind = "m.text"
        } else if StudioAttachment.recognizes(row.body), let wire = try? vxObject(row.body),
                  wire[VxSealedRoute.timed] == nil, let type = wire["msgtype"] as? String,
                  let name = wire["filename"] as? String {
            message = name + "\n" + (wire["body"] as? String ?? "")
            kind = type
        } else { return false }
        switch filter {
        case .all: break
        case .sent: guard row.own else { return false }
        case .received: guard !row.own else { return false }
        case .media: guard ["m.image","m.video"].contains(kind) else { return false }
        case .files: guard kind == "m.file" else { return false }
        case .audio: guard kind == "m.audio" else { return false }
        case .links:
            guard kind == "m.text", message.range(of:#"(?i)\bhttps?://[^\s<>]+"#,options:.regularExpression) != nil
            else { return false }
        case .pinned: guard item.pinned else { return false }
        }
        return needle.isEmpty || sender.localizedCaseInsensitiveContains(needle) ||
            message.localizedCaseInsensitiveContains(needle)
    }

    static func include(_ text: @autoclosure () -> String?, expires: Int64, now: Int64,
                        query: String, concealed: Bool) -> Bool {
        guard expires > now else { return false }
        guard !concealed, !query.isEmpty else { return true }
        guard query.utf8.count <= 4096, let value = text(), VxScheduledText.valid(value) else { return false }
        return value.localizedCaseInsensitiveContains(query)
    }
}
