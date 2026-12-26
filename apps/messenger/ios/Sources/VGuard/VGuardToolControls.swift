// SPDX-License-Identifier: AGPL-3.0-only
import Combine
import SwiftUI
import UIKit

@MainActor
struct VGuardToolLink: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection

    var body: some View {
        Section {
            NavigationLink {
                VGuardToolControls(model: model, protection: protection)
            } label: {
                Label("VGuard online tool controls", systemImage: "network")
            }.accessibilityIdentifier("vguard-tool-controls")
        } footer: {
            Text("Block individual online tools or shared destinations inside Messenger.")
        }
    }
}

@MainActor
private struct VGuardToolControls: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Environment(\.scenePhase) private var phase
    @Environment(\.dismiss) private var dismiss
    @State private var profile: VGuardToolProfile?
    @State private var grant: VGuardScope?
    @State private var list: VGuardCatalogue?
    @State private var draft = VGuardToolRules()
    @State private var now = Date()
    @State private var status = ""

    private var scope: VGuardScope? {
        guard phase == .active, !model.lockedOut else { return nil }
        return VGuardPhone.scope(model, protection)
    }

    private func load() {
        guard let scope else { return }
        do {
            profile = try model.vguardToolProfile(scope, protection: protection)
            grant = scope
            draft = profile?.rules ?? VGuardToolRules()
            now = Date()
            list = VGuardUpdates.local(at: now)
            status = ""
        } catch {
            profile = nil
            status = "Couldn’t verify settings for this account. Online tools stay closed until they can be verified."
        }
    }

    private func clear() {
        profile = nil
        grant = nil
        draft = VGuardToolRules()
        list = nil
        status = ""
    }

    private func save() {
        guard let profile, let grant, grant == scope else { return }
        do {
            self.profile = try model.saveVGuardTools(draft, replacing: profile, expected: grant, protection: protection)
            status = "Saved for this account on this iPhone."
        } catch {
            status = "Changes weren’t saved. Reload settings and try again."
        }
    }

    private func selected<T: Hashable>(_ item: T, in key: WritableKeyPath<VGuardToolRules, Set<T>>) -> Binding<Bool> {
        Binding(get: { draft[keyPath: key].contains(item) }, set: { value in
            if value { draft[keyPath: key].insert(item) }
            else { draft[keyPath: key].remove(item) }
        })
    }

    private func destinationUse(_ host: String) -> String {
        if host == OnlineTool.broker { return "Website sign-in · Blocks every tool" }
        if host == VxHTTP.host { return "Messenger approval · Blocks every tool, leaves Messenger online" }
        return OnlineTool.allCases.filter { $0.guardHosts.contains(host) }.map(\.rawValue).joined(separator: ", ")
    }

    @ViewBuilder private func choices(_ profile: VGuardToolProfile) -> some View {
        let changed = draft != profile.rules
        let held = OnlineTool.allCases.filter { draft.hold($0, list: list, at: now) != nil }.count
        Section {
            Text("\(held) of \(OnlineTool.allCases.count) tools blocked" + (changed ? " after saving" : "")).bold()
            if model.maximumRequested { Text("Maximum protection keeps every online tool closed, regardless of these settings.") }
            Text("A blocked destination stops all tools that use it before a page opens. These choices apply only to the online tools below. They leave chats, calls in Messenger and other apps unchanged.")
            if changed { Text("Unsaved changes").foregroundStyle(.orange) }
            if !status.isEmpty { Text(status).font(.callout) }
            if changed { Button("Reload saved settings") { load() } }
        } footer: {
            Text("Saved choices stay on this device until sign-out or erasure. VGuard saves no connection history.")
        }
        Section {
            ForEach(OnlineTool.allCases) { tool in
                Toggle(isOn: selected(tool, in: \.tools)) {
                    VStack(alignment: .leading) {
                        Text(tool.rawValue)
                        Text(draft.hold(tool, list: list, at: now)?.message ?? tool.host)
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            Button("Select all tools") { draft.tools = Set(OnlineTool.allCases) }
        } header: {
            Text("Block tools")
        } footer: {
            Text("A tool can also be blocked by a shared destination or the signed indicator list.")
        }
        Section("Block destinations") {
            ForEach(VGuardToolRules.hosts.sorted(), id: \.self) { host in
                Toggle(isOn: selected(host, in: \.destinations)) {
                    VStack(alignment: .leading) {
                        Text(host)
                        Text(destinationUse(host))
                            .font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
        }
        Section {
            Toggle("Require an unexpired list", isOn: $draft.requireCurrent)
            if let list {
                Text((list.fresh(at: now) ? "Current list · Expires " : "Historical list · Expired ") +
                     list.expiryText + " UTC").font(.footnote)
            } else { Text("No verified list available. All tools are held.") }
        } header: {
            Text("Signed indicators")
        } footer: {
            Text("Before opening, VGuard checks each listed destination locally. An exact match always blocks the tool, even on a historical list. A missing match cannot establish safety. To check for updates, open VGuard.")
        }
    }

    var body: some View {
        Form {
            if let profile, grant == scope, grant != nil { choices(profile) }
            else {
                Text(status.isEmpty ? "Checking Hardened access…" : status)
                if scope != nil { Button("Reload settings") { load() } }
            }
        }
        .navigationTitle("Online tool controls").navigationBarTitleDisplayMode(.inline)
        .toolbar {
            Button("Save") { save() }
                .disabled(profile == nil || draft == profile?.rules || grant != scope || protection.busy)
                .accessibilityIdentifier("vguard-save-tools")
        }
        .privacySensitive()
        .onAppear { load() }
        .onChange(of: draft) { _, _ in status = "" }
        .onChange(of: scope) { previous, next in
            if previous != next { clear(); dismiss() }
        }
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { date in
            guard scope != nil else { clear(); dismiss(); return }
            now = date
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            clear(); dismiss()
        }
        .onDisappear { clear() }
    }
}
