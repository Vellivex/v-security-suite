// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit
import WebKit
import AVFoundation

@MainActor
final class ToolBrowser: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate {
    @Published private(set) var view: WKWebView?
    @Published private(set) var signIn = false
    @Published private(set) var origin = ""
    @Published private(set) var failed = false
    @Published private(set) var loading = false
    @Published private(set) var signingIn = false
    @Published private(set) var issue = ""
    private var supportsMic = false
    private var tool: OnlineTool?
    private var run = UUID()
    private var attempt: Task<Void,Never>?
    private var current: @MainActor () -> Bool = { false }

    static func compile(_ tool: OnlineTool) async throws -> WKContentRuleList {
        let specification = try tool.contentRules()
        let store: WKContentRuleListStore? = WKContentRuleListStore.default()
        guard let store else { throw VxFailure.unsupported }
        return try await withCheckedThrowingContinuation { continuation in
            store.compileContentRuleList(forIdentifier:"Vellivex-Tool-" + tool.host + "-" + String(tool.id.prefix(8)),
                                         encodedContentRuleList:specification) { result,error in
                if let result { continuation.resume(returning:result) }
                else { continuation.resume(throwing:VxFailure.invalid) }
            }
        }
    }

    func start(_ selected: OnlineTool, allowMic: Bool, live: @escaping @MainActor () -> Bool) async {
        guard !loading, view == nil, live() else { return }
        failed = false
        loading = true
        tool = selected
        current = live
        let id = run
        do {
            let rules = try await Self.compile(selected)
            guard run == id, current(), !Task.isCancelled, let url = URL(string:selected.entry),
                  selected.permits(url,main:true) else { if run == id { stop() }; return }
            let config = WKWebViewConfiguration()
            config.websiteDataStore = .nonPersistent()
            config.preferences.javaScriptCanOpenWindowsAutomatically = false
            config.dataDetectorTypes = []
            config.allowsAirPlayForMediaPlayback = false
            config.allowsPictureInPictureMediaPlayback = false
            config.mediaTypesRequiringUserActionForPlayback = .all
            config.userContentController.add(rules)
            let content = WKWebView(frame:.zero,configuration:config)
            content.allowsLinkPreview = false
            content.navigationDelegate = self
            content.uiDelegate = self
            view = content
            supportsMic = allowMic && selected.allowsMic
            origin = selected.host
            guard content.load(URLRequest(url:url,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:22)) != nil
            else { throw VxFailure.offline }
        } catch { if run == id { stop(failure:true) } }
    }

    func stop(failure: Bool = false) {
        run = UUID()
        current = { false }
        attempt?.cancel()
        attempt = nil
        supportsMic = false
        signIn = false
        signingIn = false
        issue = ""
        if let view {
            view.navigationDelegate = nil
            view.uiDelegate = nil
            view.stopLoading()
            view.setMicrophoneCaptureState(.none,completionHandler:nil)
            view.setCameraCaptureState(.none,completionHandler:nil)
            view.removeFromSuperview()
        }
        view = nil
        tool = nil
        loading = false
        origin = ""
        failed = failure
    }

    private func flow(_ web: WKWebView, _ chosen: OnlineTool) async -> ToolAccess? {
        let cookies: [HTTPCookie] = await withCheckedContinuation { reply in
            web.configuration.websiteDataStore.httpCookieStore.getAllCookies { reply.resume(returning:$0) }
        }
        guard view === web, current(), tool == chosen, !Task.isCancelled else { return nil }
        return ToolAccess(tool:chosen,address:web.url,cookies:cookies)
    }

    func authorise(_ email: String, model: VxMessenger) {
        guard let view, let tool, signIn, current(), !signingIn else { return }
        let id = run
        signingIn = true
        issue = ""
        attempt = Task { [weak self, weak model] in
            guard let self, let model else { return }
            defer { if run == id { signingIn = false; attempt = nil } }
            do {
                guard let account = model.voiceAccount, let start = await flow(view,tool),
                      run == id, current(), model.entitlementCurrent else { throw VxFailure.access }
                let body = try start.proofRequest(email)
                let data = try await model.request("POST",VxHTTP.service+"hardened/web-access",body,true)
                guard let same = await flow(view,tool), same == start, account == model.voiceAccount,
                      run == id, current(), model.entitlementCurrent else { throw VxFailure.access }
                try await ToolAccess.submit(data)
                if run == id && signIn { issue = "Approved. Continue in the tool." }
            } catch {
                if run == id && signIn { issue = "Couldn’t link this session. Use the tool’s own email sign-in." }
            }
        }
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard webView === view, current(), let tool, let frame = navigationAction.targetFrame,
              !navigationAction.shouldPerformDownload,
              tool.permits(navigationAction.request.url,main:frame.isMainFrame) else {
            decisionHandler(.cancel)
            return
        }
        if frame.isMainFrame {
            signIn = false
            issue = ""
            loading = true
            origin = navigationAction.request.url?.host ?? ""
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let allowed = webView === view && current() && navigationResponse.canShowMIMEType &&
            tool?.permits(navigationResponse.response.url,main:navigationResponse.isForMainFrame) == true
        decisionHandler(allowed ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === view, current(), tool?.permits(webView.url,main:true) == true else {
            if view === webView { stop(failure:true) }
            return
        }
        origin = webView.url?.host ?? ""
        loading = false
        signIn = ToolAccess.identifier(webView.url) != nil
    }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if webView === view { stop(failure:true) }
    }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if webView === view { stop(failure:true) }
    }
    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if webView === view { stop(failure:true) }
    }
    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        let allow = current() && webView === view && frame.isMainFrame && supportsMic &&
            type == .microphone && origin.protocol == "https" && origin.host == tool?.host &&
            (origin.port == 0 || origin.port == 443) && tool?.isPage(webView.url) == true &&
            AVCaptureDevice.authorizationStatus(for:.audio) == .authorized
        decisionHandler(allow ? .prompt : .deny)
    }
}

struct OnlineSurface: UIViewRepresentable {
    let page: WKWebView
    func makeUIView(context: Context) -> WKWebView { page }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
