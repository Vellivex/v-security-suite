// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

typealias VxContactRequest = @MainActor (_ path: String, _ body: Data) async throws -> Data

/// Never resolve while typing. The encoded origin can only be compared with
/// the fixed service. It is never used to construct a network destination.
enum VxContactTarget: Equatable, CustomStringConvertible, CustomDebugStringConvertible {
    case direct(String), username(String), link(String)
    var description: String { "Contact query (private)" }
    var debugDescription: String { description }
    private static let legacy = "https://www.vellivex.com/invite#/"
    private static let matrix = "https://matrix.to/#/"
    static let service = "/_synapse/client/vellivex/contacts/"

    private static func urlToken(_ data: Data) -> String {
        data.base64EncodedString().replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "=", with: "")
    }

    static func linkAddress(_ token: String) throws -> String {
        let url = legacy + "contact/" + urlToken(Data(VxMatrixRules.home.utf8)) + "/" + token
        guard try parse(url) == .link(token) else { throw VxFailure.invalid }
        return url
    }

    private static func name(_ input: String) -> String? {
        guard (3...32).contains(input.utf8.count),
              input.range(of: #"^[a-zA-Z][a-zA-Z0-9_]{2,31}\z"#, options: .regularExpression) != nil,
              !input.lowercased().hasPrefix("vx_") else { return nil }
        return input.lowercased()
    }

    private static func serviceID(_ input: String) -> Bool {
        VxMatrixRules.local(input) && input.range(of: #"^@vx_[0-9a-f]{32}:"#,
                                                   options: .regularExpression) != nil
    }

    static func parse(_ input: String) throws -> Self {
        let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (1...1024).contains(value.utf8.count) else { throw VxFailure.invalid }
        if VxMatrixRules.local(value) { return .direct(value) }
        let path = legacy + "contact/"
        if value.hasPrefix(path) {
            let parts = value.dropFirst(path.count).split(separator: "/", omittingEmptySubsequences: false)
            guard parts.count == 2, parts[0] == urlToken(Data(VxMatrixRules.home.utf8)), parts[1].utf8.count == 43
                else { throw VxFailure.invalid }
            let decoded = String(parts[1]).replacingOccurrences(of: "_", with: "/").replacingOccurrences(of: "-", with: "+")
            let data = try vxDecode(decoded + "=", size: 32)
            guard urlToken(data) == parts[1] else { throw VxFailure.invalid }
            return .link(String(parts[1]))
        }
        for prefix in [legacy, matrix] where value.hasPrefix(prefix) {
            guard let user = String(value.dropFirst(prefix.count)).removingPercentEncoding,
                  VxMatrixRules.local(user) else { throw VxFailure.invalid }
            return .direct(user)
        }
        if let name = name(value.hasPrefix("@") ? String(value.dropFirst()) : value) { return .username(name) }
        throw VxFailure.invalid
    }

    @MainActor
    func resolve(owner: String, initial: Bool, request: VxContactRequest) async throws -> String {
        let query: [String: String]
        switch self {
        case .direct(let peer):
            guard VxMatrixRules.local(peer), peer != owner else { throw VxFailure.invalid }
            return peer
        case .username(let value): query = ["username": value]
        case .link(let value): query = ["token": value]
        }
        guard Self.serviceID(owner) else { throw VxFailure.invalid }
        if initial {
            _ = try VxContactProfile.decode(await request(Self.service + "self", Data("{}".utf8)), owner:owner)
        }
        try Task.checkCancellation()
        let result = try vxObject(await request(Self.service + "resolve", vxData(query)), limit: 4096)
        guard result.count == 1, let peer = result["user_id"] as? String, Self.serviceID(peer), peer != owner else { throw VxFailure.invalid }
        return peer
    }
}

struct VxContactReview: Identifiable, CustomStringConvertible, CustomDebugStringConvertible {
    let id = UUID()
    let peer: String
    let existingRoom: VxMatrixRoom?
    let owner, device: String
    let generation: UUID
    let query: VxContactTarget
    var description: String { "Contact review (private)" }
    var debugDescription: String { description }

    func validate(owner: String, device: String, generation: UUID, peer: String, existing: VxMatrixRoom?) throws {
        guard owner == self.owner, device == self.device, generation == self.generation, peer == self.peer,
              existingRoom?.id == existing?.id, existingRoom?.invited == existing?.invited,
              existing?.peer == existingRoom?.peer else { throw VxFailure.changed }
    }
}
