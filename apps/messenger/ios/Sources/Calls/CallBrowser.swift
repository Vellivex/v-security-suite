// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import SwiftUI
import WebKit

@MainActor final class CallBrowser: NSObject, WKNavigationDelegate, WKUIDelegate, WKScriptMessageHandler {
    private static let origin = URL(string: "https://call.invalid/")!
    let view: WKWebView
    private var live = true
    private var loaded = false
    private var workerReady = false
    private var navigated = false
    private var pendingHTML: String?
    private var navigation = "waitingForWindow"
    private var bridge = "noMessage"

    // Closed labels only. Never include a URL, script message, media settings
    // or a native/WebKit error description in simulator diagnostics.
    var startupState: String {
        "nav=\(navigation) bridge=\(bridge) attached=\(view.window != nil) sized=\(!view.bounds.isEmpty)"
    }
    private let microphone: Bool
    private let camera: Bool
    private let authorized: () -> Bool
    private let event: (String, Any?) -> Void

    init(microphone: Bool, camera: Bool, authorized: @escaping () -> Bool,
         event: @escaping (String, Any?) -> Void) throws {
        pendingHTML = try CallPage.render()
        self.camera = camera
        self.microphone = microphone
        self.authorized = authorized
        self.event = event
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.allowsInlineMediaPlayback = true
        config.allowsAirPlayForMediaPlayback = false
        config.allowsPictureInPictureMediaPlayback = false
        config.mediaTypesRequiringUserActionForPlayback = []
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        view = WKWebView(frame: .zero, configuration: config)
        super.init()
        view.isOpaque = false
        view.scrollView.isScrollEnabled = false
        view.allowsLinkPreview = false
        view.navigationDelegate = self
        view.uiDelegate = self
        view.configuration.userContentController.add(self, name: "vxCall")
    }

    private func trusted(_ origin: WKSecurityOrigin) -> Bool {
        origin.protocol == "https" && origin.host == Self.origin.host && (origin.port == 0 || origin.port == 443)
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = navigationAction.request.url
        let allow = live && !navigated && webView === view && navigationAction.targetFrame?.isMainFrame == true &&
            (url == Self.origin || url?.absoluteString == "about:blank")
        if allow {
            navigated = true
            navigation = "allowed"
        } else if live && !loaded { navigation = "denied" }
        decisionHandler(allow ? .allow : .cancel)
    }

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        let mic = microphone && AVCaptureDevice.authorizationStatus(for: .audio) == .authorized
        let video = camera && AVCaptureDevice.authorizationStatus(for: .video) == .authorized
        let allowed: Bool
        switch type {
        case .microphone: allowed = mic
        case .camera: allowed = video
        case .cameraAndMicrophone: allowed = mic && video
        @unknown default: allowed = false
        }
        let ready = live && loaded && webView === view && frame.isMainFrame && trusted(frame.securityOrigin) &&
            trusted(origin) && authorized() && UIApplication.shared.applicationState == .active && !UIScreen.main.isCaptured
        decisionHandler(allowed && ready ? .grant : .deny)
    }

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard live, message.name == "vxCall", message.webView === view else { return }
        guard message.frameInfo.isMainFrame else { bridge = "rejectedFrame"; return }
        guard trusted(message.frameInfo.securityOrigin) else { bridge = "rejectedOrigin"; return }
        guard let object = message.body as? [String: Any], let kind = object["kind"] as? String
        else { bridge = "malformed"; return }
        if kind == "ready" { bridge = "ready"; loaded = true; return }
        guard loaded else { return }
        event(kind, object["value"])
    }

    func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) {
        if live && webView === view { self.navigation = "committed" }
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if live && webView === view { self.navigation = "finished" }
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
        if live && webView === view { navigation = "terminated"; event("failure", "media") }
    }

    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        if live && webView === view { self.navigation = "failed"; event("failure", "media") }
    }

    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        if live && webView === view { self.navigation = "provisionalFailure"; event("failure", "media") }
    }

    func waitUntilReady(preview: Bool) async throws {
        // Cold WebKit launch on a newly booted device can take several seconds.
        // The invitation's own deadline and the foreground checks still apply.
        #if targetEnvironment(simulator)
        let deadline = ContinuousClock.now.advanced(by: .seconds(45))
        #else
        let deadline = ContinuousClock.now.advanced(by: .seconds(12))
        #endif
        while .now < deadline {
            try Task.checkCancellation()
            guard live && authorized() else { throw CallFailure.denied }
            if ["terminated","denied","failed","provisionalFailure"].contains(navigation) {
                throw CallFailure.unsupported
            }
            // The media page shuts down on visibility loss. Start only once
            // SwiftUI (or the simulator host) has attached and sized the view.
            if let html = pendingHTML, view.window != nil, !view.bounds.isEmpty {
                pendingHTML = nil
                navigation = "requested"
                view.loadHTMLString(html, baseURL: Self.origin)
            }
            if loaded && view.window != nil {
                if !preview {
                    // The cold worker check shares the page startup deadline.
                    // It receives no call key, request for capture or network data.
                    let remaining = ContinuousClock.now.duration(to: deadline).components
                    let ms = Double(remaining.seconds) * 1000 + Double(remaining.attoseconds) / 1e15
                    guard ms > 0 else { throw CallFailure.unsupported }
                    let ready = try await view.callAsyncJavaScript(
                        "return await window.vxProbeWorker(budget)",
                        arguments: ["budget": ms], in: nil, contentWorld: .page)
                    try Task.checkCancellation()
                    guard live, authorized(), view.window != nil, UIApplication.shared.applicationState == .active,
                          !UIScreen.main.isCaptured else { throw CallFailure.denied }
                    guard ready as? Bool == true, ContinuousClock.now < deadline else { throw CallFailure.unsupported }
                    workerReady = true
                }
                return
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw CallFailure.unsupported
    }

    enum Command: String {
        case start = "callStart", receive = "callReceive", camera = "callCamera"
        case mute = "callMute", flip = "callSwitchCamera", voice = "callVoice"
        case mask = "callMask", playback = "callResumeAudio", preview = "vxPreview"
        case checkAudio = "callCheckAudio", networkChanged = "callNetworkChanged"
    }

    func apply(_ command: Command, _ arguments: [Any] = []) async throws {
        try Task.checkCancellation()
        guard live && loaded && authorized(), UIApplication.shared.applicationState == .active,
              !UIScreen.main.isCaptured else { throw CallFailure.denied }
        // One data argument preserves booleans and nulls across the WebKit
        // bridge. In particular, relay-only must never become a numeric flag.
        if command == .start && !workerReady { throw CallFailure.unsupported }
        let payload = try Self.argumentData(arguments)
        let body = """
        const values = JSON.parse(payload)
        if (!Array.isArray(values)) throw Error('Invalid call options')
        if ('\(command.rawValue)' === 'callStart') {
            const flags = [0,1,2,4,5,6,7,8,11]
            if (values.length !== 12 || flags.some(i => typeof values[i] !== 'boolean') ||
                (values[4] && !values[3])) throw Error('Invalid call options')
        }
        await window.\(command.rawValue)(...values)
        return true
        """
        _ = try await view.callAsyncJavaScript(body, arguments: ["payload": payload], in: nil, contentWorld: .page)
    }

    static func argumentData(_ values: [Any]) throws -> String {
        guard JSONSerialization.isValidJSONObject(values) else { throw CallFailure.denied }
        let data = try JSONSerialization.data(withJSONObject: values)
        return String(decoding: data, as: UTF8.self)
    }

    func stop() {
        guard live else { return }
        live = false
        workerReady = false
        pendingHTML = nil
        view.configuration.userContentController.removeScriptMessageHandler(forName: "vxCall")
        view.setMicrophoneCaptureState(.none, completionHandler: nil)
        view.setCameraCaptureState(.none, completionHandler: nil)
        view.evaluateJavaScript("window.vxClose?.()", completionHandler: nil)
        view.stopLoading()
        view.navigationDelegate = nil
        view.uiDelegate = nil
        view.removeFromSuperview()
    }
}

struct CallSurface: UIViewRepresentable {
    let browser: CallBrowser
    func makeUIView(context: Context) -> WKWebView { browser.view }
    func updateUIView(_ uiView: WKWebView, context: Context) {}
}
