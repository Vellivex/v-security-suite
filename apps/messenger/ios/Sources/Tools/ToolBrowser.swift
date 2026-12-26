// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit
import WebKit
import AVFoundation

@MainActor
final class ToolBrowser: NSObject, ObservableObject, WKNavigationDelegate, WKUIDelegate, WKHTTPCookieStoreObserver {
    @Published private(set) var view: WKWebView?
    @Published private(set) var offer: ToolAccess?
    @Published private(set) var origin = ""
    @Published private(set) var failed = false
    @Published private(set) var loading = false
    @Published private(set) var signingIn = false
    @Published private(set) var issue = ""
    private var supportsMic = false
    private var tool: OnlineTool?
    private var run = UUID()
    private var page = UUID()
    private var verifiedFlow: String?
    private var approvedFlow: String?
    private var cookieStore: WKHTTPCookieStore?
    private var eligibility: Task<Void,Never>?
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

    func start(_ pass: VGuardToolPass, allowMic: Bool, live: @escaping @MainActor () -> Bool) async {
        guard !loading, view == nil, live() else { return }
        let selected = pass.tool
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
            cookieStore = content.configuration.websiteDataStore.httpCookieStore
            cookieStore?.add(self)
            supportsMic = allowMic && selected.allowsMic
            origin = selected.host
            guard content.load(URLRequest(url:url,cachePolicy:.reloadIgnoringLocalCacheData,timeoutInterval:22)) != nil
            else { throw VxFailure.offline }
        } catch { if run == id { stop(failure:true) } }
    }

    func stop(failure: Bool = false) {
        run = UUID()
        current = { false }
        cookieStore?.remove(self)
        cookieStore = nil
        clearPage()
        approvedFlow = nil
        supportsMic = false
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

    private func clearPage() {
        page = UUID()
        verifiedFlow = nil
        eligibility?.cancel()
        eligibility = nil
        attempt?.cancel()
        attempt = nil
        offer = nil
        signingIn = false
        issue = ""
    }

    private func eligible(_ web: WKWebView, _ id: UUID) -> Bool {
        guard !Task.isCancelled, id == page, view === web, !loading, current(),
              let verifiedFlow, verifiedFlow != approvedFlow else { return false }
        return ToolAccess.identifier(web.url) == verifiedFlow
    }

    private func flow(_ web: WKWebView, _ id: UUID) async -> ToolAccess? {
        guard let cookieStore, let tool, eligible(web,id) else { return nil }
        let cookies: [HTTPCookie] = await withCheckedContinuation { reply in
            cookieStore.getAllCookies { reply.resume(returning:$0) }
        }
        guard eligible(web,id) else { return nil }
        return ToolAccess(tool:tool,address:web.url,cookies:cookies)
    }

    // The website can finish loading before its bootstrap response sets
    // the challenge. Observe only this temporary profile, without polling.
    func cookiesDidChange(in cookieStore: WKHTTPCookieStore) {
        if cookieStore === self.cookieStore { checkEligibility() }
    }

    private func checkEligibility() {
        eligibility?.cancel()
        let id = page
        guard let view, eligible(view,id), !signingIn, issue.isEmpty else { return }
        eligibility = Task { [weak self] in
            guard let self else { return }
            let candidate = await flow(view,id)
            guard !Task.isCancelled, page == id, !signingIn, issue.isEmpty else { return }
            offer = candidate
        }
    }

    func authorise(_ email: String, for approval: ToolAccess, model: VxMessenger) {
        let id = page
        guard let view, eligible(view,id), approval == offer, !signingIn else { return }
        eligibility?.cancel()
        signingIn = true
        attempt = Task { [weak self, weak model] in
            guard let self, let model else { return }
            defer { if page == id { signingIn = false; attempt = nil } }
            do {
                guard let account = model.voiceAccount, await flow(view,id) == approval,
                      eligible(view,id), model.entitlementCurrent else { throw VxFailure.access }
                let body = try approval.proofRequest(email)
                let data = try await model.request("POST",VxHTTP.service+"hardened/web-access",body,true)
                guard await flow(view,id) == approval, account == model.voiceAccount,
                      eligible(view,id), model.entitlementCurrent else { throw VxFailure.access }
                try await ToolAccess.submit(data)
                guard await flow(view,id) == approval, account == model.voiceAccount,
                      eligible(view,id), model.entitlementCurrent else { throw VxFailure.access }
                // A fresh bootstrap consumes the grant. The web page still
                // asks the user to continue before returning to the tool.
                approvedFlow = verifiedFlow
                offer = nil
                if view.reloadFromOrigin() == nil { issue = "Approval sent. Reopen the tool if sign-in doesn’t continue." }
            } catch {
                if page == id, current(), !Task.isCancelled {
                    offer = nil
                    issue = ToolAccess.fallback(error)
                }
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
            clearPage()
            loading = true
            origin = navigationAction.request.url?.host ?? ""
        }
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationResponse: WKNavigationResponse,
                 decisionHandler: @escaping (WKNavigationResponsePolicy) -> Void) {
        let allowed = webView === view && current() && navigationResponse.canShowMIMEType &&
            tool?.permits(navigationResponse.response.url,main:navigationResponse.isForMainFrame) == true
        if allowed && navigationResponse.isForMainFrame {
            verifiedFlow = ToolAccess.pageIdentifier(navigationResponse.response)
        }
        decisionHandler(allowed ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        guard webView === view, current(), tool?.permits(webView.url,main:true) == true else {
            if view === webView { stop(failure:true) }
            return
        }
        origin = webView.url?.host ?? ""
        loading = false
        checkEligibility()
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
