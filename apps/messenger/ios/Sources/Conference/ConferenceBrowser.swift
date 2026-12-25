// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI
import WebKit

@MainActor final class ConferenceBrowser: NSObject, WKScriptMessageHandler, WKUIDelegate, WKNavigationDelegate {
    let view: WKWebView
    private let video, capture: Bool
    private let authorized: @MainActor () -> Bool
    private let receive: @MainActor (String) -> Void
    private let failure: @MainActor () -> Void
    private var html: String?
    private var ice = false
    private var effects = false
    private var navigated = false
    private var live = true
    private var output: AsyncStream<Data>.Continuation?
    private var delivery: Task<Void,Never>?
    private(set) var started = false
    private(set) var stage = "waiting"
    private var foreground: Bool {
        live && authorized() && UIApplication.shared.applicationState == .active &&
            UIApplication.shared.isProtectedDataAvailable && !UIScreen.main.isCaptured
    }

    init(page: ConferencePage, video: Bool, effects: Bool, capture: Bool, authorized: @escaping @MainActor () -> Bool,
         receive: @escaping @MainActor (String) -> Void, failure: @escaping @MainActor () -> Void) {
        self.video = video
        self.capture = capture
        self.authorized = authorized
        self.receive = receive
        self.failure = failure
        self.effects = !effects
        html = page.html
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.allowsInlineMediaPlayback = true
        config.allowsAirPlayForMediaPlayback = false
        config.allowsPictureInPictureMediaPlayback = false
        config.mediaTypesRequiringUserActionForPlayback = []
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        config.userContentController.addUserScript(WKUserScript(source:page.setup,injectionTime:.atDocumentStart,
                                                               forMainFrameOnly:true))
        view = WKWebView(frame:.zero,configuration:config)
        super.init()
        view.uiDelegate = self
        view.navigationDelegate = self
        view.allowsLinkPreview = false
        view.allowsBackForwardNavigationGestures = false
        view.configuration.userContentController.add(self,name:"vxConference")
        // Serialize state and key deliveries. No runtime data becomes JS source.
        let (stream,pipe) = AsyncStream<Data>.makeStream(bufferingPolicy:.bufferingOldest(96))
        output = pipe
        delivery = Task { [weak self] in
            for await bytes in stream {
                guard let self, self.foreground else { self?.fail("inactive"); return }
                do {
                    let value = try vxObject(bytes,limit:512_000)
                    _ = try await self.view.callAsyncJavaScript(
                        "window.postMessage(value,'https://call.invalid'); return true",
                        arguments:["value":value],in:nil,contentWorld:.page)
                } catch { self.fail("delivery"); return }
            }
        }
    }

    func send(_ value: VXJSON) {
        guard foreground, let bytes = try? vxData(value), bytes.count <= 512_000, let output,
              case .enqueued = output.yield(bytes) else { fail("outbox"); return }
    }

    func mount() {
        guard live, let value = html, view.window != nil, !view.bounds.isEmpty else { return }
        guard foreground, let base = URL(string:ConferenceSession.entry) else { fail("inactive"); return }
        stage = "loading"
        html = nil
        view.loadHTMLString(value,baseURL:base)
    }

    private func trusted(_ origin: WKSecurityOrigin) -> Bool {
        origin.protocol == "https" && origin.host == "call.invalid" && [0,443].contains(origin.port)
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = action.request.url?.absoluteString
        let allow = live && webView === view && !navigated && action.targetFrame?.isMainFrame == true &&
            (url == ConferenceSession.entry || url == "about:blank")
        if allow { navigated = true; stage = "navigation" }
        decisionHandler(allow ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        let allow: Bool
        switch type {
        case .microphone: allow = CallAccess.current.microphone
        case .camera: allow = video && CallAccess.current.camera
        case .cameraAndMicrophone: allow = video && CallAccess.current.permits(mic:true,video:true)
        @unknown default: allow = false
        }
        let safe = capture && webView === view && foreground && ice && effects && webView.window != nil &&
            frame.isMainFrame && trusted(frame.securityOrigin) && trusted(origin)
        decisionHandler(allow && safe ? .grant : .deny)
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard live, message.name == "vxConference", message.webView === view else { return }
        guard foreground, message.frameInfo.isMainFrame, trusted(message.frameInfo.securityOrigin),
              let raw = message.body as? String, raw.utf8.count <= 512_000 else { fail("bridge"); return }
        switch raw {
        case "conference-ice-ready": ice = true; stage = "ice"
        case "conference-effects-ready": effects = true; stage = "effects"
        case "conference-hidden": fail("hidden")
        case "conference-assets-unavailable": fail("assets")
        case "conference-ice-unavailable": fail("unsupported")
        case "conference-effects-unavailable": fail("capture")
        default:
            guard ice, effects else { fail("policy"); return }
            if !started, let message = try? vxObject(Data(raw.utf8),limit:512_000),
               message["api"] as? String == "fromWidget",
               message["action"] as? String == "supported_api_versions" {
                started = true
                stage = "widget"
            }
            receive(raw)
        }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { fail("terminated") }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { fail("navigation") }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        fail("provisional")
    }
    private func fail(_ code: String) {
        guard live else { return }
        stage = code
        close()
        failure()
    }

    func close() {
        guard live else { return }
        live = false
        html = nil
        output?.finish()
        output = nil
        delivery?.cancel()
        delivery = nil
        let controller = view.configuration.userContentController
        controller.removeScriptMessageHandler(forName:"vxConference")
        controller.removeAllUserScripts()
        view.setMicrophoneCaptureState(.none,completionHandler:nil)
        view.setCameraCaptureState(.none,completionHandler:nil)
        view.stopLoading()
        view.uiDelegate = nil
        view.navigationDelegate = nil
        view.removeFromSuperview()
    }
}

struct ConferenceSurface: UIViewRepresentable {
    let browser: ConferenceBrowser
    func makeUIView(context: Context) -> WKWebView { browser.view }
    func updateUIView(_ view: WKWebView, context: Context) { browser.mount() }
}
