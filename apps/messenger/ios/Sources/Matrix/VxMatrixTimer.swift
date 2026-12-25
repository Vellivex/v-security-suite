// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// A cached room snapshot cannot authorize a timed send. Check the current
/// state event, then bind the reference to its separately encrypted notice.
enum VxMatrixTimer {
    static let eventType = "com.vellivex.room_defaults.v1"
    private static let previous = "com.vellivex.previous_state"

    private final class NoRedirect: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse, newRequest request: URLRequest,
                        completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    static func lookup(roomID: String, creator: String, token: String) async throws -> String? {
        guard VxMatrixRules.validRoom(roomID), VxMatrixRules.local(creator),
              let safe = roomID.addingPercentEncoding(withAllowedCharacters: .alphanumerics),
              let url = URL(string: VxMatrixRules.home + "/_matrix/client/v3/rooms/" + safe +
                  "/state/" + eventType + "?format=event") else { throw VxFailure.invalid }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.timeoutIntervalForRequest = 6
        configuration.timeoutIntervalForResource = 9
        let session = URLSession(configuration: configuration, delegate: NoRedirect(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        var query = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData)
        query.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        query.setValue("application/json", forHTTPHeaderField: "Accept")
        let bytes: Data
        let response: URLResponse
        do {
            #if os(iOS)
            let (stream, received) = try await session.bytes(for: query)
            response = received
            var body = Data()
            for try await byte in stream {
                guard body.count < 131_072 else { throw VxFailure.size }
                body.append(byte)
            }
            bytes = body
            #else
            (bytes, response) = try await session.data(for: query)
            #endif
        } catch { throw VxFailure.offline }
        guard response.url == url, let http = response as? HTTPURLResponse else { throw VxFailure.offline }
        return try reference(status: http.statusCode, data: bytes, roomID: roomID, creator: creator)
    }

    private static func valid(_ event: String) -> Bool {
        event.first == "$" && (2...256).contains(event.utf8.count) && event.utf8.allSatisfy { (33...126).contains($0) }
    }

    static func reference(status: Int, data: Data, roomID: String, creator: String) throws -> String? {
        let wire = try vxObject(data, limit: 131_072)
        if status == 404 && wire["errcode"] as? String == "M_NOT_FOUND" { return nil }
        guard status == 200, wire["type"] as? String == eventType,
              wire["state_key"] as? String == "", wire["sender"] as? String == creator,
              wire["room_id"] == nil || wire["room_id"] as? String == roomID,
              let body = wire["content"] as? VXJSON, let ref = body["reference"] as? String,
              valid(ref) else { throw VxFailure.changed }
        if let prior = body[previous] {
            guard let id = prior as? String, valid(id) else { throw VxFailure.invalid }
        }
        return ref
    }
}
