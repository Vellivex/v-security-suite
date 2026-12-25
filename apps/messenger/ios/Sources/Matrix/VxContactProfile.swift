// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation

/// The directory only returns a link token on creation. Keep it out of the
/// persistent profile, the address bar, debug logs and the system share sheet.
struct VxContactProfile: Equatable {
    let owner: String
    let name: String?
    let active: Bool
    let revision: Int64

    enum Change: Equatable {
        case username(String?), reset, revoke

        var route: String {
            switch self { case .username: return "username"; case .reset, .revoke: return "link" }
        }

        func body(_ revision: Int64) throws -> Data {
            var fields: VXJSON = ["revision":revision]
            switch self {
            case .username(let next):
                if let next {
                    guard case .username(let canonical) = try VxContactTarget.parse(next), canonical == next,
                          !["admin","administrator","moderator","support","security","system","vellivex"].contains(next)
                        else { throw VxFailure.invalid }
                    fields["username"] = canonical
                } else { fields["username"] = NSNull() }
            case .reset: fields["action"] = "reset"
            case .revoke: fields["action"] = "revoke"
            }
            return try vxData(fields)
        }
    }

    private static func read(_ json: VXJSON, owner: String, token: Bool) throws -> Self {
        let keys = Set(["user_id","revision","username","link_active"] + (token ? ["token"] : []))
        guard Set(json.keys) == keys, VxMatrixRules.local(owner), json["user_id"] as? String == owner,
              let active = json["link_active"] as? NSNumber, CFGetTypeID(active) == CFBooleanGetTypeID()
        else { throw VxFailure.changed }
        let revision = try vxInt(json["revision"])
        guard (0...9_007_199_254_740_991).contains(revision) else { throw VxFailure.invalid }
        var name: String?
        if !(json["username"] is NSNull) {
            guard let value = json["username"] as? String, case .username(let canonical) = try VxContactTarget.parse(value),
                  value == canonical else { throw VxFailure.invalid }
            name = value
        }
        return Self(owner:owner,name:name,active:active.boolValue,revision:revision)
    }

    static func decode(_ data: Data, owner: String) throws -> Self {
        try read(vxObject(data,limit:4096),owner:owner,token:false)
    }

    func updated(_ change: Change, response: Data) throws -> (Self,String?) {
        let json = try vxObject(response,limit:4096)
        let profile = try Self.read(json,owner:owner,token:change == .reset)
        guard revision < 9_007_199_254_740_991, profile.revision == revision + 1 else { throw VxFailure.changed }
        switch change {
        case .username(let new):
            guard profile.name == new, profile.active == active else { throw VxFailure.changed }
        case .revoke:
            guard profile.name == name, !profile.active else { throw VxFailure.changed }
        case .reset:
            guard profile.name == name, profile.active, let token = json["token"] as? String else { throw VxFailure.changed }
            return (profile, try VxContactTarget.linkAddress(token))
        }
        return (profile,nil)
    }
}
