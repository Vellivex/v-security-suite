// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// The only VGuard request is a fixed public file. Never include entered
/// text, proxy details, a serial, a receipt, credentials or scan state.
enum VGuardUpdates {
    static let endpoint = "https://raw.githubusercontent.com/Vellivex/v-security-suite/data/vguard-indicators/apps/messenger/docs/vguard-indicators-v1.txt"
    private static let filename = "vguard-indicators-v1"
    enum Failure: Error { case invalid, interrupted }

    private final class Direct: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask,
                        willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    /// Returns nil until a foreground user explicitly opts in.
    static func request(consent: Bool, expected: VGuardScope, current: VGuardScope?) -> URLRequest? {
        guard consent, expected == current, let url = URL(string: endpoint) else { return nil }
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 12)
        request.httpShouldHandleCookies = false
        request.httpMethod = "GET"
        request.setValue("VGuard", forHTTPHeaderField: "User-Agent")
        request.setValue("text/plain", forHTTPHeaderField: "Accept")
        return request
    }

    static func accepts(_ response: HTTPURLResponse) -> Bool {
        response.statusCode == 200 && response.url?.absoluteString == endpoint &&
            response.expectedContentLength <= Int64(VGuardCatalogue.maximum)
    }

    private static var directory: URL {
        URL.applicationSupportDirectory.appending(path: "VGuardPublicIndicators", directoryHint: .isDirectory)
    }

    private static func read(_ url: URL?) -> Data? {
        guard let url, let input = try? FileHandle(forReadingFrom: url) else { return nil }
        defer { try? input.close() }
        return try? input.read(upToCount: VGuardCatalogue.maximum + 1)
    }

    static func bundled() -> Data? {
        read(Bundle.main.url(forResource: filename, withExtension: "txt"))
    }

    /// Revalidate both copies each time. Persist only the exact signed public bytes.
    static func local(at now: Date = Date()) -> VGuardCatalogue? {
        let original = bundled().flatMap { VGuardCatalogue.verify($0, at: now, local: true) }
        guard let bytes = read(directory.appending(path: filename)) else { return original }
        return VGuardCatalogue.verify(bytes, at: now, local: true, current: original) ?? original
    }

    @MainActor
    static func refresh(expected: VGuardScope, consent: () -> Bool, current: () -> VGuardScope?,
                        previous: VGuardCatalogue?) async throws -> VGuardCatalogue {
        guard !Task.isCancelled,
              let request = request(consent: consent(), expected: expected, current: current()) else { throw Failure.interrupted }
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.timeoutIntervalForResource = 24
        let session = URLSession(configuration: config, delegate: Direct(), delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let (stream, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse, accepts(http) else { throw Failure.invalid }
        var data = Data()
        for try await byte in stream {
            guard data.count < VGuardCatalogue.maximum else { throw Failure.invalid }
            if data.count % 8192 == 0 {
                guard !Task.isCancelled, consent(), current() == expected else { throw Failure.interrupted }
            }
            data.append(byte)
        }
        let now = Date()
        guard !Task.isCancelled, consent(), current() == expected else { throw Failure.interrupted }
        // A change to the wall clock must never let an older response
        // overwrite a newer signed cache. Future files stay unavailable.
        let newest = local(at: .distantFuture)
        guard newest.map({ $0.issued <= now }) ?? true else { throw Failure.invalid }
        let baseline = (newest?.serial ?? 0) > (previous?.serial ?? 0) ? newest : previous
        guard let list = VGuardCatalogue.verify(data, at: now, current: baseline) else { throw Failure.invalid }
        guard !Task.isCancelled, consent(), current() == expected else { throw Failure.interrupted }
        if newest?.digest != list.digest {
            var folder = directory
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true,
                                                     attributes: [.protectionKey: FileProtectionType.complete])
            var flags = URLResourceValues()
            flags.isExcludedFromBackup = true
            try folder.setResourceValues(flags)
            try data.write(to: folder.appending(path: filename), options: [.atomic, .completeFileProtection])
            NotificationCenter.default.post(name: VGuardToolProfile.changed, object: nil)
        }
        return list
    }
}
