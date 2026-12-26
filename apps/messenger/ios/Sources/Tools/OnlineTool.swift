// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// The same reviewed online destinations as Android. V Cipher, VVault,
/// VRelay and VGuard have separate native entry points.
enum OnlineTool: String, Identifiable, CaseIterable {
    case mail = "VMail", number = "VNumber", call = "Vellivex Call", phone = "VPhone"
    case decoy = "VDecoy", key = "VKey", privatePhone = "VPhone Private"
    var id: String { rawValue }
    static let broker = "call.vellivex.com"
    static let challenge = "challenges.cloudflare.com"
    var host: String {
        switch self {
        case .mail,.number: return "www.vellivex.com"
        case .call: return Self.broker
        case .phone: return "vphone.vellivex.com"
        case .decoy: return "vdecoy.vellivex.com"
        case .key: return "vkey.vellivex.com"
        case .privatePhone: return "private.vellivex.com"
        }
    }
    var path: String {
        switch self {
        case .mail: return "/apps/mail"
        case .number: return "/apps/sms"
        case .call: return "/call.html"
        default: return "/"
        }
    }
    var allowsMic: Bool { self == .call || self == .decoy }
    var entry: String { "https://" + host + path }

    private static func components(_ url: URL?) -> URLComponents? {
        guard let url, url.absoluteString.utf8.count <= 4096,
              let fields = URLComponents(url:url,resolvingAgainstBaseURL:false), fields.scheme == "https",
              fields.user == nil, fields.password == nil, let name = fields.host,
              fields.port == nil || fields.port == 443,
              url.absoluteString.hasPrefix("https://" + name + (fields.port == nil ? "/" : ":443/")),
              !fields.percentEncodedPath.contains("%"), !fields.path.contains(";"), !fields.path.contains("//"),
              !fields.path.split(separator:"/").contains(where:{ $0 == "." || $0 == ".." }) else { return nil }
        return fields
    }
    func isPage(_ url: URL?) -> Bool {
        guard let fields = Self.components(url), fields.host == host else { return false }
        if fields.path == path { return true }
        switch self {
        case .mail,.number: return fields.path == path + "/"
        case .phone,.decoy: return fields.path == "/index.html"
        case .privatePhone: return ["/live","/live/"].contains(fields.path)
        default: return false
        }
    }
    func permits(_ url: URL?, main: Bool) -> Bool {
        guard let fields = Self.components(url) else { return false }
        if !main { return self == .mail && fields.host == Self.challenge }
        if isPage(url) { return true }
        if fields.host == Self.broker && fields.path == "/access" { return true }
        return fields.host == host && ["/__access/start","/__access/finish","/__access/return"].contains(fields.path)
    }

    // Keep a separate allow list for resource requests. In particular,
    // sharing a host cannot let the public number page use the mail API.
    var allowedResources: [String] {
        let root = "^https://" + host.replacingOccurrences(of:".",with:"[.]") + "(:443)?/"
        let broker = "^https://call[.]vellivex[.]com(:443)?/"
        var patterns = ["access$","access[?#]", "access-ui[.]js$", "access-ui[.]js[?]", "access[.]css$",
                        "access[.]css[?]", "api/app-access/"].map { broker + $0 }
        if self == .mail || self == .number {
            let doc = String(path.dropFirst())
            let names = [doc + "/?$", doc + "/?[?#]", "assets/", "static/", "images/"]
            patterns += names.map { root + $0 }
            // The public site uses a per-tool module which imports /site.js.
            // Keep sibling apps and other top-level scripts outside this profile.
            let module = self == .mail ? "mail-ui[.]js" : "sms-ui[.]js"
            for file in [module, "site[.]js", "style[.]css", "styles[.]css", "icon[.]svg", "favicon[.]ico",
                         "__access/start", "__access/finish", "__access/return"] {
                patterns += [root + file + "$", root + file + "[?#]"]
            }
            if self == .mail {
                patterns += [root + "api/mail/", root + "api/mail$",root + "api/mail[?]", "^https://challenges[.]cloudflare[.]com/"]
            } else {
                for route in ["api/public-sms","api/public-sms-extra"] {
                    patterns += [root+route+"$",root+route+"[?]"]
                }
            }
        } else { patterns.append(root) }
        return patterns
    }
    func contentRules() throws -> String {
        func rule(_ pattern: String, action: String) -> [String:Any] {
            ["trigger":["url-filter":pattern,"url-filter-is-case-sensitive":true] as [String:Any],
             "action":["type":action]]
        }
        var list = [rule(".*",action:"block")]
        list += allowedResources.map { rule($0,action:"ignore-previous-rules") }
        let data = try JSONSerialization.data(withJSONObject:list,options:[.sortedKeys])
        return String(decoding:data,as:UTF8.self)
    }
}

struct OnlineToolScope: Equatable {
    let session: UUID
    let expiry: Int64
    static func current(account: UUID?, receipt: Int64?, now: Int64, active: Bool, authorised: Bool,
                        captured: Bool, maximum: Bool, busy: Bool) -> Self? {
        guard let account, let receipt, now > 0, receipt > now, active, authorised, !captured,
              !maximum, !busy else { return nil }
        return Self(session:account,expiry:receipt)
    }
}
