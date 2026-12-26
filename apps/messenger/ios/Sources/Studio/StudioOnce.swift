// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Android V2 single-view photo/video messages. Only an authenticated claim
/// for this recipient can authorise opening. The seed stays inside the envelope.
enum StudioOnce {
    static let path = "/_synapse/client/vellivex/media/view-once"
    static let field = "com.vellivex.view_once"
    private static let fallback = "View-once media · open in an updated Vellivex Messenger"
    private static let json = "application/json"
    private static let limit = 24_576

    struct Info {
        let kind: StudioKind
        let mime: String
        let byteCount: Int
    }

    private struct Item: CustomStringConvertible, CustomDebugStringConvertible {
        let info: Info
        let media: Data
        let epoch: String
        let seed: SymmetricKey
        var description: String { "Single-view attachment" }
        var debugDescription: String { description }

        func claim(account: String) throws -> Data {
            let input = Data(("vellivex-view-once-v2\0" + account).utf8)
            let tag = HMAC<SHA256>.authenticationCode(for: input, using: seed)
            return try vxData(["action":"claim","epoch":epoch,"token":Data(tag).sealedBase64URL])
        }
    }

    /// Classification is deliberately independent of validation. A malformed
    /// envelope cannot fall back to captions or ordinary media handling.
    static func recognizes(_ content: Data) -> Bool {
        guard let body = try? vxObject(content) else { return false }
        return body[field] != nil
    }

    private static func checkedEpoch(_ value: String) throws -> String {
        guard value.utf8.count == 43, value.utf8.allSatisfy({
            (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 95
        }) else { throw VxFailure.invalid }
        return value
    }

    /// The authenticated service receives only an epoch request or a
    /// recipient-bound claim. No seed, event, URL, file key or room ID.
    static func validateRequest(_ data: Data) throws {
        let request = try vxObject(data, limit: 255)
        switch request["action"] as? String {
        case "epoch":
            guard request.count == 1 else { throw VxFailure.invalid }
        case "claim":
            guard request.count == 3 else { throw VxFailure.invalid }
            _ = try checkedEpoch(vxText(request, "epoch"))
            _ = try Data(sealed: vxText(request, "token"), size: 32...32)
        default: throw VxFailure.invalid
        }
    }

    static func epoch(transport: StudioTransport) async throws -> String {
        try Task.checkCancellation()
        let response = try await transport("POST", path, vxData(["action":"epoch"]), json)
        try Task.checkCancellation()
        let reply = try vxObject(response, limit: 255)
        guard reply.count == 1 else { throw VxFailure.invalid }
        return try checkedEpoch(vxText(reply, "epoch"))
    }

    private static func inspect(_ media: Data, server: String) throws -> Info {
        let file = try StudioAttachment.descriptor(media, server: server)
        guard file.caption.isEmpty, file.kind == .video || (file.kind == .photo && file.mime != "image/gif")
        else { throw VxFailure.unsupported }
        return Info(kind: file.kind == .photo ? .photo : .video, mime: file.mime, byteCount: file.byteCount)
    }

    static func wrap(_ ordinary: Data, epoch: String, server: String, timer: Int64) throws -> Data {
        guard timer == 0 else { throw VxFailure.unsupported }
        let info = try inspect(ordinary, server: server)
        let body = try vxObject(ordinary, limit: limit)
        guard let file = body["file"] as? VXJSON, let details = body["info"] as? VXJSON else { throw VxFailure.invalid }
        var payload: VXJSON = ["version":2, "epoch":try checkedEpoch(epoch), "seed":VxSealedRoute.random(.bits256),
                               "mimetype":info.mime, "size":info.byteCount, "file":file]
        if let duration = details["duration"] { payload["duration"] = duration }
        let content = try vxData(["msgtype":"m.text","body":fallback,field:payload] as VXJSON)
        guard content.count <= limit else { throw VxFailure.size }
        return content
    }

    private static func parse(_ content: Data, server: String) throws -> Item {
        let body = try vxObject(content, limit: limit)
        guard body.count == 3, body["msgtype"] as? String == "m.text", body["body"] as? String == fallback,
              let payload = body[field] as? VXJSON, payload.count == (payload["duration"] == nil ? 6 : 7),
              try vxInt(payload["version"]) == 2, let file = payload["file"] as? VXJSON
        else { throw VxFailure.invalid }
        let epoch = try checkedEpoch(vxText(payload, "epoch"))
        var seed = try Data(sealed: vxText(payload, "seed"), size: 32...32)
        defer { seed.resetBytes(in: 0..<seed.count) }
        let mime = try vxText(payload, "mimetype", limit: 128)
        let type: String, name: String
        if mime.hasPrefix("image/") { type = "m.image"; name = "View-once photo" }
        else if mime.hasPrefix("video/") { type = "m.video"; name = "View-once video" }
        else { throw VxFailure.unsupported }
        // Reuse the ordinary protected descriptor parser for size, media type,
        // same-server URL and all Matrix v2 file fields. Keep this copy private.
        var details: VXJSON = ["mimetype":mime,"size":try vxInt(payload["size"])]
        if let duration = payload["duration"] { details["duration"] = try vxInt(duration) }
        let media = try vxData(["msgtype":type,"body":name,"filename":name,"file":file,"info":details] as VXJSON)
        return Item(info:try inspect(media,server:server), media:media, epoch:epoch, seed:SymmetricKey(data:seed))
    }

    static func info(_ content: Data, server: String) throws -> Info {
        try parse(content,server:server).info
    }

    /// No UI action except the recipient's deliberate open should call this.
    /// Re-check the exact live row and its audience at each suspension boundary.
    @MainActor static func open(_ row: VxLine, room: String, account: String, server: String,
                                receipts: StudioOnceReceipts, transport: StudioTransport,
                                stillCurrent: () async throws -> Bool) async throws -> Data {
        guard !row.own, row.expires == .max, row.at > 0, row.at <= vxNow(),
              account.first == "@", (4...255).contains(account.utf8.count),
              let colon = account.firstIndex(of: ":"), colon > account.index(after: account.startIndex),
              account[account.index(after: colon)...] == server,
              account.utf8.allSatisfy({ (33...126).contains($0) })
        else { throw VxFailure.access }
        let item = try parse(row.body, server: server)
        func current() async throws {
            try Task.checkCancellation()
            guard try await stillCurrent(), row.at <= vxNow() else { throw VxFailure.changed }
            try Task.checkCancellation()
            guard try !receipts.contains(room:room,event:row.id) else { throw VxFailure.expired }
        }
        try await current()
        return try await StudioAttachment.downloadChecked(item.media,server:server,transport:transport) {
            try await current()
            let claim = try item.claim(account:account)
            try validateRequest(claim)
            try Task.checkCancellation()
            let reply = try vxObject(await transport("POST",path,claim,json),limit:255)
            guard reply.count == 1, let granted = reply["granted"] as? NSNumber,
                  CFGetTypeID(granted) == CFBooleanGetTypeID() else { throw VxFailure.invalid }
            guard granted.boolValue else { throw VxFailure.expired }
            try await current()
            try receipts.consume(room:room,event:row.id)
        }
    }
}
