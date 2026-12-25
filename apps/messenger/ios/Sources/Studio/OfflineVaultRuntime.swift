// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import WebKit

/// A throwaway, non-displayed local WebCrypto context. It has no app message
/// handler, HTML input, external navigation, cookie store, camera or file picker.
@MainActor
final class OfflineVaultRuntime: NSObject, WKNavigationDelegate {
    struct Identity {
        let card: VCipherTransfer
        let fingerprint: String
        let backup: String?
    }

    private var view: WKWebView?
    private var directory: StudioDirectory?
    private var loading: CheckedContinuation<Void, Error>?
    private var allowed: URL?
    private var timer: Task<Void, Never>?

    func start() async throws {
        guard view == nil else { throw OfflineVaultFailure.invalid }
        let program = try OfflineVaultScript.source()
        let dir = try StudioDirectory()
        let local = dir.file("vault.html")
        let html = """
        <!doctype html><html><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; connect-src 'none'; form-action 'none'; base-uri 'none'">
        <meta name="referrer" content="no-referrer"></head><body></body></html>
        """
        try Data(html.utf8).write(to: local, options: .completeFileProtection)
        let configuration = WKWebViewConfiguration()
        configuration.websiteDataStore = .nonPersistent()
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        configuration.dataDetectorTypes = []
        let browser = WKWebView(frame: .zero, configuration: configuration)
        browser.navigationDelegate = self
        browser.allowsLinkPreview = false
        view = browser
        directory = dir
        allowed = local
        timer = Task { [weak self] in
            try? await Task.sleep(for: .seconds(12))
            guard !Task.isCancelled else { return }
            self?.finishLoading(false)
        }
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            loading = continuation
            if browser.loadFileURL(local, allowingReadAccessTo: local) == nil { finishLoading(false) }
        }
        guard try await execute(program) as? String == "ready" else { throw OfflineVaultFailure.unavailable }
    }

    func close() {
        finishLoading(false)
        view?.stopLoading()
        view?.navigationDelegate = nil
        view = nil
        directory = nil
        allowed = nil
    }

    private func finishLoading(_ ready: Bool) {
        timer?.cancel()
        timer = nil
        let continuation = loading
        loading = nil
        if ready { continuation?.resume() } else { continuation?.resume(throwing: OfflineVaultFailure.closed) }
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let expected = allowed, navigationAction.targetFrame?.isMainFrame == true,
              navigationAction.request.url?.standardizedFileURL == expected.standardizedFileURL
        else { decisionHandler(.cancel); return }
        allowed = nil
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { finishLoading(true) }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        finishLoading(false)
    }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        finishLoading(false)
    }
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { close() }

    private func execute(_ source: String, _ arguments: [String] = []) async throws -> Any {
        guard let browser = view else { throw OfflineVaultFailure.closed }
        let value: Any = try await withCheckedThrowingContinuation { continuation in
            browser.callAsyncJavaScript(source, arguments: ["inputs": arguments], in: nil, in: .defaultClient) { reply in
                switch reply {
                case .success(let output): continuation.resume(returning: output)
                case .failure: continuation.resume(throwing: OfflineVaultFailure.failed)
                }
            }
        }
        guard browser === view else { throw OfflineVaultFailure.closed }
        return value
    }

    func identity(password: String, encrypted: String?) async throws -> Identity {
        guard (14...1_024).contains(password.utf16.count) else { throw OfflineVaultFailure.invalid }
        let result: Any
        if let encrypted {
            guard encrypted.utf8.count <= 20_000 else { throw OfflineVaultFailure.invalid }
            result = try await execute("return await globalThis.offlineVault.unlock(...inputs)", [password, encrypted])
        } else {
            result = try await execute("return await globalThis.offlineVault.create(...inputs)", [password])
        }
        guard let dict = result as? [String: String], let card = dict["card"], let digest = dict["fingerprint"],
              let transfer = try? VCipherTransfer(card), transfer.kind == .card,
              Data(base64Encoded: digest)?.count == 32, (dict["backup"] != nil) == (encrypted == nil)
        else { throw OfflineVaultFailure.invalid }
        return Identity(card: transfer, fingerprint: digest, backup: dict["backup"])
    }

    func fingerprint(_ card: VCipherTransfer) async throws -> String {
        guard card.kind == .card,
              let digest = try await execute("return await globalThis.offlineVault.fingerprint(...inputs)", [card.text]) as? String,
              Data(base64Encoded: digest)?.count == 32 else { throw OfflineVaultFailure.invalid }
        return digest
    }

    func seal(card: VCipherTransfer, message: String, secret: String) async throws -> VCipherTransfer {
        guard card.kind == .card, (1...2048).contains(message.utf8.count), (14...1024).contains(secret.utf16.count),
              let result = try await execute("return await globalThis.offlineVault.seal(...inputs)",
                                             [card.text, message, secret]) as? String else { throw OfflineVaultFailure.invalid }
        let transfer = try VCipherTransfer(result)
        guard transfer.kind == .message else { throw OfflineVaultFailure.invalid }
        return transfer
    }

    func open(card: VCipherTransfer, transfer: VCipherTransfer, secret: String) async throws -> String {
        guard card.kind == .card, transfer.kind == .message, (14...1024).contains(secret.utf16.count),
              let result = try await execute("return await globalThis.offlineVault.read(...inputs)",
                                              [card.text, transfer.text, secret]) as? String,
              (1...2048).contains(result.utf8.count) else { throw OfflineVaultFailure.invalid }
        return result
    }
}
