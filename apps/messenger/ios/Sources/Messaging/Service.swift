// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

private final class NoRedirect: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

enum VxHTTP {
    static let service = "/_synapse/client/vellivex/"
    static let sealed = service + "sealed/v1/"
    static let log = service + "transparency/v1/"
    static let host = "messenger.vellivex.com"
    static func receiptOnly(_ path: String) -> Bool {
        path == service+"erasure/execute" || path == service+"erasure/replace-v1/status"
    }
    static func make(_ method: String, _ path: String, body: Data?, token: String?,
                     type: String = "application/json") throws -> URLRequest {
        guard path.hasPrefix(service) || path.hasPrefix("/_matrix/"), !path.contains(".."), !path.contains("\\"),
              !path.contains("#"), !path.contains("//"), ["GET","POST","PUT"].contains(method),
              let url = URL(string:"https://"+host+path), url.scheme == "https", url.host == host,
              url.user == nil, url.password == nil, url.port == nil,
              url.path.hasPrefix(service) || url.path.hasPrefix("/_matrix/") else { throw VxFailure.invalid }
        if path.hasPrefix(StudioOnce.path) || url.path.hasPrefix(StudioOnce.path) {
            guard path == StudioOnce.path, method == "POST", type == "application/json",
                  token != nil, let body else { throw VxFailure.access }
            try StudioOnce.validateRequest(body)
        }
        if receiptOnly(path) {
            guard method == "POST", token == nil, let body else { throw VxFailure.access }
            let claim = try vxObject(body,limit:512)
            guard claim.count == 1 else { throw VxFailure.invalid }
            _ = try Data(sealed:vxText(claim,"credential"),size:32...32)
        }
        let privateRoute = path.hasPrefix(sealed)
        if privateRoute {
            guard method == "POST", let body else { throw VxFailure.invalid }
            try VxSealedRoute.check(String(path.dropFirst(sealed.count)),body:body,authenticated:token != nil)
        }
        if path.hasPrefix(log) {
            guard method == "POST", [log+"log",log+"publish",log+"revoke"].contains(path),
                  (token == nil) == (path == log+"log"), body == Data("{}".utf8) else { throw VxFailure.invalid }
        }
        var request = URLRequest(url:url,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:20)
        request.httpMethod = method
        request.httpBody = body
        request.httpShouldHandleCookies = false
        request.setValue("no-store",forHTTPHeaderField:"Cache-Control")
        request.setValue("identity",forHTTPHeaderField:"Accept-Encoding")
        request.setValue("Vellivex",forHTTPHeaderField:"User-Agent")
        request.setValue(type,forHTTPHeaderField:"Content-Type")
        if privateRoute || path.hasPrefix(log) { request.setValue("application/json",forHTTPHeaderField:"Accept") }
        if let token {
            guard !token.isEmpty, token.utf8.count <= 4096, token.utf8.allSatisfy({ (33...126).contains($0) })
            else { throw VxFailure.access }
            request.setValue("Bearer "+token,forHTTPHeaderField:"Authorization")
        }
        return request
    }
    static func fetch(_ method: String = "POST", _ path: String, _ body: Data? = Data("{}".utf8),
                      token: String? = nil, type: String = "application/json") async throws -> Data {
        let request = try make(method,path,body:body,token:token,type:type)
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.urlCache = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 60
        let client = URLSession(configuration:config,delegate:NoRedirect(),delegateQueue:nil)
        defer { client.invalidateAndCancel() }
        let (stream,response) = try await client.bytes(for:request)
        guard let http = response as? HTTPURLResponse, http.url == request.url else { throw VxFailure.offline }
        guard [200,201,202].contains(http.statusCode) else { throw CallFailure.http(http.statusCode) }
        let once = path == StudioOnce.path
        guard !once || http.statusCode == 200 else { throw VxFailure.invalid }
        let download = path.hasPrefix("/_matrix/") && path.contains("/download/") && method == "GET"
        let limit = once ? 255 : (download ? 12*1024*1024 : (path == sealed+"poll" ? 1_048_576 : 262144))
        guard response.expectedContentLength <= limit, download || response.mimeType == "application/json" else { throw VxFailure.invalid }
        var result = Data()
        if response.expectedContentLength > 0 { result.reserveCapacity(Int(response.expectedContentLength)) }
        for try await byte in stream {
            guard result.count < limit else { throw VxFailure.size }
            result.append(byte)
        }
        if path.hasPrefix(sealed) && path != sealed+"poll" {
            guard http.statusCode == 200, try vxObject(result,limit:4096)["ok"] as? Bool == true else { throw VxFailure.invalid }
        }
        return result
    }

    static func requestCode(_ address: String) async throws -> String {
        let email = address.trimmingCharacters(in:.whitespacesAndNewlines)
        guard email.utf8.count <= 254, email.range(of:#"^[^@\s]+@[^@\s]+\.[^@\s]+$"#,options:.regularExpression) != nil else { throw VxFailure.invalid }
        let data = try await fetch("POST",service+"email/request",vxData(["email":email]))
        return try vxText(vxObject(data),"challenge_id",limit:256)
    }
    static func login(_ challenge: String, _ code: String) async throws -> VxSession {
        guard !challenge.isEmpty, code.utf8.count == 8, code.utf8.allSatisfy({ (48...57).contains($0) }) else { throw VxFailure.invalid }
        let data = try await fetch("POST",service+"email/verify",vxData(["challenge_id":challenge,"code":code]))
        let login = try vxText(vxObject(data),"login_token",limit:4096)
        let response = try await fetch("POST","/_matrix/client/v3/login",
            vxData(["type":"m.login.token","token":login,"initial_device_display_name":"Vellivex Messenger"]))
        return try VxSession(response)
    }
    // Deliberately no token parameter on the deposit path.
    static func deposit(_ body: Data) async throws {
        _ = try await fetch("POST",sealed+"send",body)
    }
}
