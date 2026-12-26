// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import Combine
import WebKit
import CryptoKit

enum CallProbeStep: String, CaseIterable {
    case consent, settings, opening, connecting, receiving, passed
    case noSettings, noRelay, noRoute, noAudio, stopped, unavailable

    init(status: String) {
        switch status {
        case "ready", "starting": self = .settings
        case "allocating": self = .opening
        case "connecting": self = .connecting
        case "receiving": self = .receiving
        case "passed": self = .passed
        case "no-relay": self = .noRelay
        case "no-route": self = .noRoute
        case "no-audio": self = .noAudio
        case "cancelled": self = .stopped
        default: self = .unavailable
        }
    }

    var retryPair: Bool { self == .noRelay || self == .noRoute || self == .noAudio }
    var busy: Bool { self == .settings || self == .opening || self == .connecting || self == .receiving }

    var title: String {
        switch self {
        case .consent: return "Test relay audio"
        case .settings: return "Checking settings"
        case .opening: return "Contacting the relay"
        case .connecting: return "Testing the route"
        case .receiving: return "Checking audio"
        case .passed: return "Audio travelled both ways"
        case .noSettings: return "Relay settings unavailable"
        case .noRelay: return "Couldn’t reach the relay"
        case .noRoute: return "Relay route failed"
        case .noAudio: return "Connected without audio"
        case .stopped: return "Test stopped"
        case .unavailable: return "Test unavailable"
        }
    }

    var message: String {
        switch self {
        case .consent:
            return "Send two short, generated audio streams through the relay on this iPhone. The relay sees your IP address and the test uses some shared data. It uses no microphone, camera or contact. Nothing plays out loud."
        case .settings: return "Getting temporary relay access…"
        case .opening: return "Requesting two relay connections…"
        case .connecting: return "Connecting both ends through the relay…"
        case .receiving: return "Waiting for audio in both directions…"
        case .passed:
            return "The relay carried test audio on this iPhone. A call is still needed to check microphones, speakers and the link between phones. If only TCP worked, relay calls can try it first on this network for up to ten minutes."
        case .noSettings: return "Check your sign-in and internet connection, then try again."
        case .noRelay: return "The relay couldn’t open both connections. Try another network."
        case .noRoute: return "The relay assigned both connections, but they couldn’t connect to each other."
        case .noAudio: return "Audio packets didn’t arrive both ways. Try another network."
        case .stopped: return "Try again with Messenger open and unlocked, on a stable network with no call active."
        case .unavailable: return "This iPhone couldn’t complete the test. Check for iOS updates and try again."
        }
    }
}

/// Only the bundled Alpha 61 probe may see the validated TURN grant. It uses
/// two local peers, relay-only candidates and no playback or capture APIs.
enum CallProbePage {
    static func script(_ root: URL? = Bundle.main.url(forResource:"messenger-check", withExtension:nil)) throws -> String {
        guard let root, root.isFileURL else { throw CallFailure.unsupported }
        let data = try Data(contentsOf:root.appendingPathComponent("probe.js"))
        guard SHA256.hash(data:data).map({ String(format:"%02x",$0) }).joined() ==
                "c684f37e5899ee6f042e49a8b8392cc8d9b802bdffbdaceb6c09e8e135ed2020",
              let js = String(data:data, encoding:.utf8), !js.lowercased().contains("</script") else {
            throw CallFailure.unsupported
        }
        return js
    }

    static func render() throws -> String {
        let js = try script()
        let nonce = UUID().uuidString.replacingOccurrences(of:"-",with:"")
        return """
        <!doctype html><html lang="en"><head><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'nonce-\(nonce)'; connect-src 'none'; media-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'">
        </head><body><script nonce="\(nonce)">
        \(js)
        document.addEventListener('visibilitychange',()=>{if (document.hidden) window.relayProbe.stop();});
        </script></body></html>
        """
    }
}

@MainActor final class CallProbeWindow: NSObject, WKNavigationDelegate, WKUIDelegate {
    private static let origin = URL(string:"https://check.invalid/")!
    let view: WKWebView
    private var navigated = false
    private var loaded = false
    private var live = true

    override init() {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.preferences.javaScriptCanOpenWindowsAutomatically = false
        config.allowsAirPlayForMediaPlayback = false
        config.allowsPictureInPictureMediaPlayback = false
        config.mediaTypesRequiringUserActionForPlayback = []
        view = WKWebView(frame:.zero, configuration:config)
        super.init()
        view.navigationDelegate = self
        view.uiDelegate = self
        view.allowsLinkPreview = false
        view.isUserInteractionEnabled = false
    }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        let url = navigationAction.request.url
        guard live, webView === view, !navigated, navigationAction.targetFrame?.isMainFrame == true,
              url == Self.origin || url?.absoluteString == "about:blank" else {
            decisionHandler(.cancel)
            return
        }
        navigated = true
        decisionHandler(.allow)
    }

    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        if webView === view, navigated { loaded = true }
    }

    func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                 initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                 decisionHandler: @escaping (WKPermissionDecision) -> Void) {
        decisionHandler(.deny)
    }

    func webViewWebContentProcessDidTerminate(_ webView: WKWebView) { stop() }

    func stop() {
        guard live else { return }
        live = false
        view.evaluateJavaScript("window.relayProbe?.stop()",completionHandler:nil)
        view.stopLoading()
        view.removeFromSuperview()
    }

    func run(_ grant: [String:Any], permitted: @MainActor () -> Bool,
             progress: (CallProbeStep) -> Void) async throws -> CallProbeStep {
        defer { stop() }
        let html = try CallProbePage.render()
        let loadBy = ContinuousClock.now.advanced(by:.seconds(6))
        while !loaded {
            guard live, .now < loadBy else { return .unavailable }
            guard !Task.isCancelled, permitted() else { return .stopped }
            if !navigated, !view.isLoading, view.window != nil, !view.bounds.isEmpty {
                view.loadHTMLString(html,baseURL:Self.origin)
            }
            try await Task.sleep(for:.milliseconds(50))
        }
        guard live, view.window != nil, !Task.isCancelled, permitted() else { return .stopped }
        // Pass credentials as data. The page exports only a closed vocabulary
        // of progress labels, never candidate details, addresses or counters.
        let started = try await view.callAsyncJavaScript("""
            if (document.hidden || window.relayProbe.status() !== 'ready') return false
            window.relayProbe.start(grant)
            return true
            """, arguments:["grant":grant], in:nil, contentWorld:.page)
        guard started as? Bool == true else { return .unavailable }
        for _ in 0..<70 {
            try await Task.sleep(for:.milliseconds(220))
            guard live, view.window != nil, permitted() else { return .stopped }
            let reply = try await view.evaluateJavaScript("window.relayProbe.status()")
            guard live, view.window != nil, !Task.isCancelled, permitted() else { return .stopped }
            let step = CallProbeStep(status:reply as? String ?? "")
            if !step.busy { return step }
            progress(step)
        }
        return .unavailable
    }
}

@MainActor final class CallRelayProbe: ObservableObject {
    @Published private(set) var step = CallProbeStep.consent
    @Published private(set) var window: CallProbeWindow?
    private var work: Task<Void,Never>?
    private var watchdog: Task<Void,Never>?
    private var completion: ((Bool?) -> Void)?
    private var deadline = ContinuousClock.now

    func begin(_ connection: CallConnection, starting: @escaping () -> Void,
               permitted: @escaping @MainActor () -> Bool, complete: @escaping (Bool?) -> Void) {
        guard step == .consent else { return }
        completion = complete
        guard permitted() else { stop(); return }
        step = .settings
        let until = ContinuousClock.now.advanced(by:.seconds(41))
        deadline = until
        watchdog = Task { [weak self] in
            while !Task.isCancelled {
                do { try await Task.sleep(for:.milliseconds(200)) } catch { return }
                guard let self, self.step.busy else { return }
                guard permitted() else { self.stop(); return }
                if .now >= self.deadline { self.finish(.unavailable); return }
            }
        }
        work = Task { [weak self] in
            guard let self, self.step.busy, permitted() else { self?.stop(); return }
            do {
                let turn = try await CallTurn.check(connection)
                let routes = turn.probeRoutes
                guard !Task.isCancelled, self.step.busy, permitted() else { self.stop(); return }
                starting()
                for (index, grant) in routes.enumerated() {
                    guard !Task.isCancelled, self.step.busy, permitted() else { self.stop(); return }
                    guard .now < until else { self.finish(.unavailable); return }
                    let page = CallProbeWindow()
                    self.window = page
                    self.step = .opening
                    self.deadline = min(until, ContinuousClock.now.advanced(by:.seconds(22)))
                    let result = try await page.run(grant, permitted:permitted) { self.step = $0 }
                    self.window = nil
                    guard !Task.isCancelled, self.step.busy, permitted() else { self.stop(); return }
                    guard .now < self.deadline else { self.finish(.unavailable); return }
                    if result.retryPair && index + 1 < routes.count { continue }
                    let tcp: Bool? = result == .passed && routes.count == 2 ? index == 1 : nil
                    self.finish(result, tcp:tcp)
                    return
                }
                self.finish(.unavailable)
            } catch {
                self.finish(self.window == nil ? .noSettings : .unavailable)
            }
        }
    }

    func stop() { finish(.stopped) }

    private func finish(_ result: CallProbeStep, tcp: Bool? = nil) {
        guard step.busy || step == .consent else { return }
        work?.cancel()
        watchdog?.cancel()
        work = nil
        watchdog = nil
        window?.stop()
        window = nil
        step = result
        let done = completion
        completion = nil
        done?(tcp)
    }
}

private struct CallProbeSurface: UIViewRepresentable {
    let page: CallProbeWindow
    func makeUIView(context:Context) -> WKWebView { page.view }
    func updateUIView(_ view:WKWebView,context:Context) {}
}

@MainActor struct CallRelayTestScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var calls: CallCoordinator
    @ObservedObject var protection: DeviceProtection
    let owner: String
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @StateObject private var probe = CallRelayProbe()

    private var available: Bool {
        phase == .active && protection.isUnlocked && !protection.captured && !UIScreen.main.isCaptured &&
        model.ready && model.userID == owner && !model.maximumRequested && !model.lockedOut &&
        !model.busy && !model.delivering && model.selected == nil && model.forwarding == nil &&
        !model.conference.busy && !calls.visible && (model.pendingCall?.expires ?? 0) <= vxNow()
    }

    var body: some View {
        VStack(spacing:18) {
            Image(systemName:"waveform").font(.largeTitle)
            Text(probe.step.title).font(.title2.bold())
            Text(probe.step.message).multilineTextAlignment(.center)
            if let page = probe.window {
                CallProbeSurface(page:page).id(ObjectIdentifier(page))
                    .frame(width:1,height:1).accessibilityHidden(true)
            }
            if probe.step.busy { ProgressView() }
            if probe.step == .consent {
                Button("Run test") {
                    guard available, let session = model.voiceAccount else { probe.stop(); return }
                    calls.runRelayTest(probe, owner:owner) { self.available && model.voiceAccount == session }
                }.buttonStyle(.borderedProminent).disabled(!available)
            }
            Button(probe.step == .consent ? "Cancel" : probe.step.busy ? "Stop" : "Done") {
                probe.stop()
                dismiss()
            }.buttonStyle(.bordered)
        }
        .padding(22).privacySensitive()
        .onDisappear { probe.stop() }
        .onChange(of:available) { _, ok in if !ok { probe.stop(); dismiss() } }
        .onReceive(NotificationCenter.default.publisher(for:UIApplication.willResignActiveNotification)) { _ in
            probe.stop()
            dismiss()
        }
        .onReceive(NotificationCenter.default.publisher(for:UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { probe.stop(); dismiss() }
        }
    }
}
