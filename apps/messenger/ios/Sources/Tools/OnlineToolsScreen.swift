// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

@MainActor struct OnlineToolsScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection

    var body: some View {
        List {
            if model.entitlementCurrent && !model.maximumRequested {
                Section {
                    ForEach(OnlineTool.allCases) { tool in
                        NavigationLink {
                            OnlineToolSession(model:model,protection:protection,tool:tool)
                        } label: {
                            VStack(alignment:.leading,spacing:4) {
                                Text(tool.rawValue).font(.headline)
                                Text(tool.host).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                    }
                } footer: {
                    Text("Online services have their own availability and sign-in. VNumber inboxes are public. Never use them for private codes. For offline messages use V Cipher or VVault.")
                }
            } else { Text("Online tools require active Hardened access and standard protection mode.") }
        }
        .navigationTitle("Online tools").navigationBarTitleDisplayMode(.inline)
    }
}

@MainActor private struct OnlineToolSession: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let tool: OnlineTool
    @Environment(\.scenePhase) private var phase
    @StateObject private var browser = ToolBrowser()
    @State private var opened: OnlineToolScope?
    @State private var allowMicrophone = false
    @State private var email = ""
    @State private var authorising: ToolAccess?
    @State private var load: Task<Void,Never>?

    private var scope: OnlineToolScope? {
        OnlineToolScope.current(account:model.voiceAccount,receipt:model.expiry,now:vxNow()/1000,
            active:phase == .active && protection.isUnlocked && UIApplication.shared.applicationState == .active,
            authorised:model.ready && model.entitlementCurrent && !model.lockedOut,
            captured:protection.captured || UIScreen.main.isCaptured, maximum:model.maximumRequested,
            busy:model.calls.visible || model.conference.busy || protection.busy)
    }
    private func close() {
        opened = nil
        load?.cancel()
        load = nil
        email = ""; authorising = nil
        allowMicrophone = false
        browser.stop()
    }

    private func open() {
        guard let current = scope, opened == nil || browser.failed else { return }
        opened = current
        let browser = self.browser
        let tool = self.tool
        let mic = allowMicrophone
        let model = self.model
        let protection = self.protection
        load = Task {
            await browser.start(tool,allowMic:mic) { [weak model,weak protection] in
                guard let model, let protection else { return false }
                return !Task.isCancelled && model.voiceAccount == current.session && model.expiry == current.expiry &&
                    current.expiry > vxNow()/1000 && model.ready && model.entitlementCurrent &&
                    !model.maximumRequested && !model.lockedOut && !model.calls.visible && !model.conference.busy &&
                    protection.isUnlocked && !protection.busy && !protection.captured && !UIScreen.main.isCaptured &&
                    UIApplication.shared.applicationState == .active
            }
        }
    }

    private var overview: some View {
        Form {
            Section {
                Text(tool.host).font(.headline)
                Text("Opening this tool connects to its website and may use call.vellivex.com for sign-in. The service sees your connection address and any details you submit.")
                if tool == .number {
                    Label("Every message in these inboxes is public. Never use a private account or login code.", systemImage:"exclamationmark.triangle")
                } else if tool == .mail {
                    Text("VMail may connect to Cloudflare for a browser check. Disposable mail is unsuitable for account recovery.")
                }
                Text("Messenger approval is optional and needs an updated sign-in service. If unavailable, use the website’s email form and enter the eight-digit code.")
                Text("Leaving Messenger ends this temporary session. Keep this page open and read the code on a second device.")
                if tool.allowsMic {
                    Toggle("Allow a microphone prompt for this session",isOn:$allowMicrophone)
                    Text("Grant Messenger microphone access in Settings first. This tool has its own audio. Messenger call effects are unavailable here.").font(.footnote)
                }
            }
            Section {
                Button("Open " + tool.rawValue) { open() }.disabled(scope == nil)
                if browser.failed { Text("This session closed or couldn’t load. Check access and try again.") }
                if scope == nil { Text("Unlock Messenger and check your access before opening this page.") }
            }
        }
    }

    private var access: some View {
        VStack(alignment:.leading,spacing:6) {
            if browser.signingIn { ProgressView("Checking account…") }
            else if let approval = authorising, approval == browser.offer {
                Text("Sign in to " + tool.rawValue + " with your verified Messenger email? Vellivex keeps a link to your existing tools account after this session ends.").font(.footnote)
                SecureField("Messenger email",text:$email).keyboardType(.emailAddress)
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                    .onChange(of:email) { _,value in if value.count > 254 { email = String(value.prefix(254)) } }
                HStack {
                    Button("Approve sign-in") {
                        browser.authorise(email,for:approval,model:model)
                        email = ""; authorising = nil
                    }.disabled(LinkedDeviceSignOut.email(email) == nil)
                    Spacer()
                    Button("Cancel",role:.cancel) { authorising = nil; email = "" }
                }
            } else if let approval = browser.offer {
                Button("Use my Messenger account") { authorising = approval }.font(.callout)
                Text("Requires an updated sign-in service. You can also use email below.").font(.caption)
            }
            if !browser.issue.isEmpty { Text(browser.issue).font(.caption) }
        }.padding(12).background(Brand.panel)
    }

    var body: some View {
        Group {
            if let opened, opened == scope, let page = browser.view {
                VStack(spacing:0) {
                    Text(browser.origin).font(.caption.monospaced()).padding(6)
                    if browser.offer != nil || !browser.issue.isEmpty { access }
                    if browser.loading { ProgressView().padding(8) }
                    OnlineSurface(page:page)
                }
            } else if browser.loading {
                ProgressView("Preparing private session…")
            } else { overview }
        }
        .navigationTitle(tool.rawValue).navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .toolbar { if opened != nil { Button("Close") { close() } } }
        .onChange(of:scope) { _,value in if opened != nil && value != opened { close() } }
        .onChange(of:browser.offer) { _,_ in email = ""; authorising = nil }
        .onReceive(NotificationCenter.default.publisher(for:UIApplication.willResignActiveNotification)) { _ in close() }
        .onReceive(NotificationCenter.default.publisher(for:UIScreen.capturedDidChangeNotification)) { _ in
            if UIScreen.main.isCaptured { close() }
        }
        .onDisappear { close() }
    }
}
