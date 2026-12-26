// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@main @MainActor struct VellivexApp: App {
    @StateObject private var messenger = VxMessenger()
    @StateObject private var protection = DeviceProtection()
    @Environment(\.scenePhase) private var scene

    var body: some Scene {
        WindowGroup {
            ProtectionGate(protection:protection,hardened:messenger.hardened,
                           eraseLocal:{ try await messenger.purgeAccountData() },onCapture:{ messenger.conference.stop(); messenger.calls.reset() }) {
                MessengerHome(model:messenger,matrix:messenger.matrix,calls:messenger.calls,protection:protection)
                    .environmentObject(messenger)
                    .privacySensitive()
            }
            .tint(Brand.ice)
            .preferredColorScheme(.dark)
            .task {
                messenger.bindMaximum(protection)
                messenger.observeInvitations()
                messenger.start()
                protection.configureAccountActions(account:{ messenger.accountForProtection },
                    request:{ try await messenger.request($0,$1,$2,$3) },
                    eraseLocal:{ try await messenger.purgeAccountData() })
                if messenger.started { await protection.resumeAccountActions() }
                messenger.visibility(protection.isUnlocked && scene == .active)
                var checks = 0
                while !Task.isCancelled {
                    await messenger.tick(protection.isUnlocked && scene == .active)
                    checks += 1
                    if checks % 60 == 0 && messenger.started && scene == .active { await protection.resumeAccountActions() }
                    do { try await Task.sleep(nanoseconds:1_000_000_000) } catch { break }
                }
            }
            .onChange(of:protection.mode) { _,mode in
                messenger.visibility(mode == .open && scene == .active)
            }
            .onChange(of:scene) { _,phase in
                messenger.visibility(phase == .active && protection.isUnlocked)
                if phase == .active, messenger.started { Task { await protection.resumeAccountActions() } }
            }
        }
    }
}

enum Brand {
    static let ice = Color(red:0.57,green:0.88,blue:1)
    static let indigo = Color(red:0.16,green:0.41,blue:0.97)
    static let ink = Color(red:0.033,green:0.065,blue:0.104)
    static let panel = Color(red:0.073,green:0.125,blue:0.18)
    static let mint = Color(red:0.49,green:0.94,blue:0.79)
}

struct VxBackdrop: View {
    var body: some View {
        ZStack {
            Brand.ink
            RadialGradient(colors:[Brand.indigo.opacity(0.24),.clear],center:.topTrailing,startRadius:0,endRadius:440)
        }.ignoresSafeArea()
    }
}

struct VxPrimary: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.font(.headline).frame(maxWidth:.infinity).frame(minHeight:50)
            .background(Brand.ice,in:RoundedRectangle(cornerRadius:16))
            .foregroundStyle(Brand.ink)
            .opacity(!enabled ? 0.42 : (configuration.isPressed ? 0.75 : 1))
    }
}
extension View {
    func vxInput() -> some View {
        self.padding(.horizontal,16).frame(minHeight:54)
            .background(Brand.panel,in:RoundedRectangle(cornerRadius:16))
            .overlay(RoundedRectangle(cornerRadius:16).stroke(.white.opacity(0.10)))
            .textInputAutocapitalization(.never).autocorrectionDisabled()
    }
}

@MainActor struct MessengerHome: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @ObservedObject var calls: CallCoordinator
    @ObservedObject var protection: DeviceProtection
    @State private var tab = 0
    @State private var showVGuard = false

    var body: some View {
        ZStack {
            VxBackdrop()
            Group {
                if !model.started {
                    ContentUnavailableView {
                        Label("Secure storage unavailable",systemImage:"lock.trianglebadge.exclamationmark")
                    } description: { Text("Unlock your iPhone and try again. Saved information has been kept.") }
                    actions: { Button("Try again") { model.start() } }
                } else if model.userID == nil {
                    Welcome(model:model)
                } else if !model.connected || matrix.recovery != .ready || matrix.authRejected {
                    RecoveryScreen(model:model,matrix:matrix,protection:protection)
                } else {
                    TabView(selection:$tab) {
                        Inbox(model:model,matrix:matrix,protection:protection)
                            .tag(0).tabItem { Label("Chats",systemImage:"bubble.left.and.bubble.right") }
                        if !model.maximumRequested {
                            CallsScreen(model:model,matrix:matrix,calls:calls,protection:protection,returnToChat:{ tab = 0 })
                                .tag(4).tabItem { Label("Calls",systemImage:"phone") }
                            DayScreen(model:model, inbox: { tab = 0 })
                                .tag(1).tabItem { Label("My day",systemImage:"checklist") }
                        }
                        HardenedScreen(model:model,protection:protection)
                            .tag(2).tabItem { Label("Hardened",systemImage:"shield.lefthalf.filled") }
                        AccountScreen(model:model,protection:protection)
                            .tag(3).tabItem { Label("Settings",systemImage:"gearshape") }
                    }
                }
            }.allowsHitTesting(!calls.visible)
            if model.busy && !calls.visible {
                ProgressView().tint(Brand.ice).padding(18).background(.ultraThinMaterial,in:Circle())
            }
            if !model.maximumRequested, !model.conference.busy, let item = model.pendingCall, !calls.visible, model.ready, !model.lockedOut,
               !model.blocked.contains(item.peer), item.expires > model.clock, model.selected?.id != item.roomID {
                VStack {
                    HStack(spacing:12) {
                        Image(systemName:item.video ? "video.fill" : "phone.fill").foregroundStyle(Brand.mint)
                        VStack(alignment:.leading,spacing:3) {
                            Text(item.video ? "Incoming video call" : "Incoming voice call").font(.headline)
                            ProtectedMessageText(text:item.peer, maximum:model.maximumRequested).font(.caption.monospaced()).lineLimit(1).truncationMode(.middle)
                        }
                        Spacer(minLength:4)
                        Button("Review") {
                            tab = 0
                            Task { await model.reviewPending(item) }
                        }.buttonStyle(.borderedProminent).tint(Brand.indigo).disabled(model.busy || model.delivering)
                        Button { model.pendingCall = nil } label: {
                            Image(systemName:"xmark").frame(width:36,height:44)
                        }.accessibilityLabel("Dismiss invitation")
                    }
                    .padding(14).background(Brand.panel,in:RoundedRectangle(cornerRadius:18))
                    .shadow(radius:14).padding(.horizontal,12).privacySensitive()
                    Spacer()
                }.foregroundCallAlert(model: model, invitation: item)
            }
            CallOverlay(coordinator:calls)
        }
        .onAppear {
            if protection.consumeVGuardReturn(model) {
                tab = 2
                showVGuard = true
            }
        }
        .sheet(isPresented: $showVGuard) {
            NavigationStack {
                VGuardScreen(model: model, protection: protection)
                    .toolbar { Button("Done") { showVGuard = false } }
            }
        }
        .task(id: model.maximumScope(protection)) {
            await model.watchMaximum(model.maximumScope(protection), protection: protection)
        }
        .onChange(of:model.maximumRequested) { _,restricted in
            if restricted {
                calls.rememberCalls(false)
                if tab == 4 || tab == 1 { tab = 0 }
            }
        }
        .onReceive(NotificationCenter.default.publisher(for:UIApplication.willResignActiveNotification)) { _ in
            calls.rememberCalls(false)
        }
        .onChange(of:protection.isUnlocked) { _,open in if !open { calls.rememberCalls(false) } }
        .onChange(of:model.clock) { _,now in
            if let item = model.pendingCall,
               item.expires <= now || item.roomID == model.selected?.id || calls.visible || model.lockedOut {
                model.pendingCall = nil
            }
        }
        .alert("Messenger",isPresented:Binding(get:{ model.notice != nil && !calls.visible },set:{ if !$0 { model.notice = nil } })) {
            Button("OK") { model.notice = nil }
        } message: { Text(model.notice ?? "") }
    }
}

@MainActor private struct Welcome: View {
    @ObservedObject var model: VxMessenger
    @State private var email = ""
    @State private var code = ""
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment:.leading,spacing:20) {
                    HStack(spacing:7) {
                        Image(systemName:"lock.fill")
                        Text("VELLIVEX  /  MESSENGER").tracking(2.2)
                    }.font(.caption.bold()).foregroundStyle(Brand.ice).padding(.top,16)
                    ProtectionMark().padding(.vertical,16)
                    if model.challenge == nil {
                        Text("Private by\nchoice.").font(.system(size:52,weight:.bold,design:.rounded)).lineSpacing(-4)
                            .accessibilityAddTraits(.isHeader)
                        Text("Use your email to sign in or create a test account. You’ll share a contact ID with friends.").foregroundStyle(.secondary)
                        TextField("Email address",text:$email).keyboardType(.emailAddress).textContentType(.emailAddress)
                            .vxInput().accessibilityIdentifier("email")
                        Button("Send my sign-in code") {
                            Task { await model.perform { try await model.begin(email) } }
                        }.buttonStyle(VxPrimary()).disabled(email.isEmpty || model.busy)
                    } else {
                        Text("Check your email").font(.largeTitle.bold()).accessibilityAddTraits(.isHeader)
                        Text("Enter the eight digits we sent to \(email).").foregroundStyle(.secondary)
                        TextField("Eight-digit code",text:$code).keyboardType(.numberPad).textContentType(.oneTimeCode)
                            .font(.title2.monospacedDigit()).vxInput().onChange(of:code) { _,v in
                                code = String(v.filter { $0.isASCII && $0.isNumber }.prefix(8))
                            }
                        Button("Verify and continue") {
                            Task { await model.perform { try await model.finish(code); code = ""; email = "" } }
                        }.buttonStyle(VxPrimary()).disabled(code.count != 8 || model.busy)
                        Button("Change email") { code = ""; model.cancelCode() }.disabled(model.busy)
                    }
                    Text("iPhone test build · Use a new test account. One active phone per account is required for encrypted messaging. Keep your recovery key somewhere safe.")
                        .font(.footnote).foregroundStyle(.secondary)
                    Divider().padding(.top,10)
                    NavigationLink {
                        OfflineVaultView()
                    } label: {
                        Label("Open offline Vault",systemImage:"qrcode.viewfinder").font(.headline)
                        Spacer()
                        Image(systemName:"chevron.right")
                    }.accessibilityIdentifier("offline-vault")
                    Text("For a separate, disconnected phone. No sign-in required.").font(.footnote).foregroundStyle(.secondary)
                }.padding(26).frame(maxWidth:530)
            }.scrollDismissesKeyboard(.interactively).background(VxBackdrop())
        }
    }
}

@MainActor private struct RecoveryScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var matrix: VxMatrixTransport
    @ObservedObject var protection: DeviceProtection
    @State private var key = ""
    @State private var proof = ""
    @State private var logout = false
    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment:.leading,spacing:20) {
                    ProtectionMark()
                    if matrix.authRejected || !model.connected || matrix.recovery == .unavailable {
                        Text("Connection paused").font(.largeTitle.bold())
                        Text("Check your connection and this device’s access. Your saved session is still on this phone.")
                        Button("Reconnect") { Task { await model.perform { try await model.reconnect() } } }
                            .buttonStyle(VxPrimary())
                    } else if !matrix.synced || matrix.recovery == .checking {
                        ProgressView("Checking encrypted storage…")
                    } else if matrix.recovery == .newKey {
                        Text("Save your recovery key").font(.largeTitle.bold())
                        Text("Write it down before continuing. Anyone with your recovery key could recover your encrypted account keys.")
                        if key.isEmpty {
                            Button("Show recovery key") {
                                Task { await model.perform { key = try await matrix.prepareRecoveryKey() } }
                            }.buttonStyle(VxPrimary())
                        } else {
                            Text(key).font(.body.monospaced()).padding().background(Brand.panel,in:RoundedRectangle(cornerRadius:14))
                            TextField("Last four characters",text:$proof).vxInput()
                            Button("I’ve saved my key") {
                                Task { await model.perform { try await matrix.confirmRecoveryKey(lastFour:proof); key = ""; proof = "" } }
                            }.buttonStyle(VxPrimary()).disabled(proof.count != 4)
                        }
                    } else {
                        Text("Recover this device").font(.largeTitle.bold())
                        SecureField("Recovery key",text:$key).vxInput()
                        Button("Unlock encrypted chats") {
                            Task { await model.perform { try await matrix.recover(key:key); key = "" } }
                        }.buttonStyle(VxPrimary()).disabled(key.isEmpty)
                    }
                    Button("Sign out of this phone",role:.destructive) { logout = true }
                        .disabled(!protection.canSignOut || model.busy)
                    if !protection.canSignOut {
                        NavigationLink("Device protection") { ProtectionSettings(protection:protection,hardened:model.hardened) }
                    }
                }.padding(26)
            }.background(VxBackdrop())
        }
        .confirmationDialog("Remove local messages and sign out?",isPresented:$logout,titleVisibility:.visible) {
            Button("Sign out and erase this phone’s data",role:.destructive) {
                if protection.canSignOut { Task { await model.perform { try await model.logout() } } }
            }
        }
    }
}
