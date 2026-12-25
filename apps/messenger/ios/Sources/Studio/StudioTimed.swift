// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

/// Android's timed media envelope wraps the protected Matrix attachment.
/// Never transport, store or re-send the extracted viewer input as ordinary mail.
enum StudioTimed {
    private static let forwarded = "com.vellivex.forwarded"
    private static let timer = VxSealedRoute.timed
    private static let fallback = "Disappearing message · open in an updated Vellivex Messenger"
    private static let limit = 24_576

    /// The caller has already selected the shorter applicable conversation timer.
    /// A bad duration or unsupported attachment must stop the send.
    static func wrap(_ ordinary: Data, duration: Int64, server: String) throws -> Data {
        guard VxSealedRoute.validTimer(duration) else { throw VxFailure.invalid }
        try StudioAttachment.validate(ordinary, server: server)
        let fields: VXJSON = ["version": 2, "duration_ms": duration, "media": try vxObject(ordinary, limit: limit)]
        let content = try vxData(["msgtype": "m.text", "body": fallback, timer: fields] as VXJSON)
        guard content.count <= limit else { throw VxFailure.size }
        return content
    }

    private static func envelope(_ body: VXJSON) throws -> (media: Data, duration: Int64, forwarded: Bool) {
        guard body.count == 3, body["msgtype"] as? String == "m.text", body["body"] as? String == fallback,
              let fields = body[timer] as? VXJSON,
              try vxInt(fields["version"]) == 2, let media = fields["media"] as? VXJSON
        else { throw VxFailure.unsupported }
        let duration = try vxInt(fields["duration_ms"])
        let marked = fields[forwarded] != nil
        guard fields.count == (marked ? 4 : 3), VxSealedRoute.validTimer(duration) else { throw VxFailure.invalid }
        if marked {
            guard let value = fields[forwarded] as? NSNumber, CFGetTypeID(value) == CFBooleanGetTypeID(),
                  value.boolValue else { throw VxFailure.invalid }
        }
        return (try vxData(media), duration, marked)
    }

    /// Presentation hint only. Never use this to authorise a preview.
    static func isForwarded(_ content: Data) throws -> Bool {
        let body = try vxObject(content, limit: limit)
        if body[timer] == nil { return false }
        return try envelope(body).forwarded
    }

    private static func checked(_ content: Data, sentAt: Int64, server: String) throws -> (media: Data, expires: Int64) {
        guard sentAt > 0, sentAt <= Int64.max - VxSealedRoute.lifetime - VxSealedRoute.skew
        else { throw VxFailure.invalid }
        let body = try vxObject(content, limit: limit)
        if body[timer] == nil {
            try StudioAttachment.validate(content, server: server)
            return (content, .max)
        }
        let timed = try envelope(body)
        // .max is reserved for untimed media. It is never a valid deadline.
        guard sentAt < Int64.max - timed.duration else { throw VxFailure.invalid }
        try StudioAttachment.validate(timed.media, server: server)
        return (timed.media, sentAt + timed.duration)
    }

    /// The mailbox can acknowledge an already expired message without displaying it.
    static func deadline(_ content: Data, sentAt: Int64, server: String) throws -> Int64 {
        try checked(content, sentAt: sentAt, server: server).expires
    }

    /// Recompute the deadline from the authenticated envelope on every open.
    /// The viewer must close when this deadline passes, including during a download.
    static func view(_ content: Data, sentAt: Int64, expires: Int64, server: String, now: Int64 = vxNow()) throws -> Data {
        let item = try checked(content, sentAt: sentAt, server: server)
        guard item.expires == expires else { throw VxFailure.changed }
        guard now > 0, now >= sentAt, now < expires else { throw VxFailure.expired }
        return item.media
    }
}
