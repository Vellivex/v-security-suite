// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreFoundation
import CryptoKit

/// Bind an explicit sign-in request to this tool, its temporary browser
/// and the current Messenger session. No browser session cookie goes to
/// Messenger and no account access token enters the browser.
struct ToolAccess: Equatable, CustomStringConvertible {
    let tool: OnlineTool
    private let flow: String
    private let browser: String
    var description: String { "Private tool sign-in" }

    static func identifier(_ address: URL?) -> String? {
        let prefix = "https://" + OnlineTool.broker + "/access?flow="
        guard let text = address?.absoluteString, text.hasPrefix(prefix) else { return nil }
        // The broker adds #_ to prevent an earlier fragment being inherited.
        // A response URL may omit it. No other suffix or query is accepted.
        let raw = String(text.dropFirst(prefix.count).dropLast(text.hasSuffix("#_") ? 2 : 0))
        return (try? Data(sealed:raw,size:32...32)) == nil ? nil : raw
    }

    static func pageIdentifier(_ response: URLResponse) -> String? {
        guard let http = response as? HTTPURLResponse, http.statusCode == 200,
              http.mimeType == "text/html" else { return nil }
        return identifier(http.url)
    }

    init?(tool: OnlineTool, address: URL?, cookies: [HTTPCookie]) {
        guard let flow = Self.identifier(address) else { return nil }
        let matches = cookies.filter { $0.name == "__Host-vellivex_apps_browser" }
        guard matches.count == 1, let cookie = matches.first,
              cookie.isSecure, cookie.domain == OnlineTool.broker, cookie.path == "/",
              cookie.expiresDate.map({ $0 > Date() }) ?? true,
              (try? Data(sealed:cookie.value,size:32...32)) != nil else { return nil }
        self.tool = tool
        self.flow = flow
        browser = Data(SHA256.hash(data:Data(cookie.value.utf8))).sealedBase64URL
    }

    @MainActor func proofRequest(_ address: String) throws -> Data {
        guard let email = LinkedDeviceSignOut.email(address) else { throw VxFailure.invalid }
        return try vxData(["email":email,"flow":flow,"browser":browser,
                           "audience":"https://" + tool.host,"path":tool.path])
    }

    static func destination(_ data: Data) throws -> URLRequest {
        let fields = try vxObject(data,limit:4096)
        let proof = try vxText(fields,"proof",limit:2400)
        let parts = proof.split(separator:".",omittingEmptySubsequences:false)
        guard fields.count == 1, parts.count == 3, parts[0] == "VXTOOLS1",
              (try? Data(sealed:String(parts[1]),size:1...1720)) != nil,
              (try? Data(sealed:String(parts[2]),size:64...64)) != nil,
              let url = URL(string:"https://call.vellivex.com/api/app-access/messenger-authorize")
        else { throw VxFailure.invalid }
        var request = URLRequest(url:url,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:10)
        request.httpMethod = "POST"
        request.httpShouldHandleCookies = false
        request.setValue("application/json",forHTTPHeaderField:"Content-Type")
        request.setValue("ios-messenger",forHTTPHeaderField:"X-Vellivex-Client")
        request.httpBody = try vxData(["proof":proof])
        return request
    }

    static func checkReply(_ response: URLResponse, expected: URL?) throws {
        guard let http = response as? HTTPURLResponse, let expected, http.url == expected else {
            throw VxFailure.access
        }
        guard http.statusCode == 200 else { throw CallFailure.http(http.statusCode) }
        guard http.mimeType == "application/json", http.expectedContentLength <= 256 else {
            throw VxFailure.access
        }
    }

    static func fallback(_ error: Error) -> String {
        let reason: String
        switch error {
        case CallFailure.http(400), CallFailure.http(404), CallFailure.http(405),
             CallFailure.http(501), CallFailure.http(503):
            reason = "Messenger approval may need a service update."
        default:
            reason = "Couldn’t confirm Messenger sign-in."
        }
        return reason + " Use the website’s email form below and enter the eight-digit code."
    }

    static func confirm(_ result: Data) throws {
        let object = try vxObject(result,limit:256)
        guard let ok = object["authorized"] as? NSNumber, CFGetTypeID(ok) == CFBooleanGetTypeID(),
              ok.boolValue else { throw VxFailure.access }
    }

    private final class Direct: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }
    static func submit(_ data: Data) async throws {
        try Task.checkCancellation()
        let request = try destination(data)
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.timeoutIntervalForResource = 15
        let session = URLSession(configuration:config,delegate:Direct(),delegateQueue:nil)
        defer { session.invalidateAndCancel() }
        let (stream,response) = try await session.bytes(for:request)
        try checkReply(response,expected:request.url)
        var result = Data()
        for try await b in stream {
            guard result.count < 256 else { throw VxFailure.size }
            result.append(b)
        }
        try Task.checkCancellation()
        try confirm(result)
    }
}
