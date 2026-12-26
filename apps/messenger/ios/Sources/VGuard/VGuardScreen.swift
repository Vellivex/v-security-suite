// SPDX-License-Identifier: AGPL-3.0-only
import Combine
import SwiftUI
import UIKit

@MainActor
struct VGuardScreen: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var scene
    @Environment(\.dismiss) private var dismiss
    @State private var report: VGuardReport?
    @State private var settingsUnavailable = false
    @State private var reviewUnavailable = false
    @State private var catalogue: VGuardCatalogue?
    @State private var checking = false
    @State private var updateStatus = ""
    @State private var hostname = ""
    @State private var answer: VGuardCatalogue.Finding?

    private func clear() {
        report = nil
        settingsUnavailable = false
        reviewUnavailable = false
        hostname = ""
        answer = nil
        checking = false
        updateStatus = ""
        catalogue = nil
    }

    private var access: VGuardScope? {
        scene == .active ? VGuardPhone.scope(model, protection) : nil
    }

    var body: some View {
        Group {
            if let access {
                List {
                    Section {
                        VStack(alignment: .leading, spacing: 14) {
                            Label("Access and connection checks", systemImage: "shield.lefthalf.filled")
                                .font(.title3.bold()).foregroundStyle(Brand.ice)
                            Text("Review this iPhone’s lock, Messenger permissions and connection. Results stay here and clear when you leave.")
                            Text(VGuardReport.limit).font(.callout).foregroundStyle(.secondary)
                            Button(report == nil ? "Scan this iPhone" : "Scan again") {
                                report = VGuardPhone.scan(model, protection)
                            }.buttonStyle(VxPrimary()).accessibilityIdentifier("vguard-scan")
                        }.padding(.vertical, 8)
                    }.listRowBackground(Brand.panel)
                    VGuardMaximumControls(model: model, protection: protection)
                    VGuardToolLink(model: model, protection: protection)
                    if let report, report.scope == access {
                        summary(report)
                    }
                    indicators(access)
                    if let report, report.scope == access { results(report) }
                }
                .safeAreaInset(edge: .top) {
                    if let current = report, current.scope == access, !current.notices.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            Label("Review changes", systemImage: "bell.badge").bold().foregroundStyle(.orange)
                            if let first = current.notices.first { Text(first).font(.callout) }
                            if current.notices.count > 1 {
                                Text("See recent changes in the scan summary.").font(.footnote)
                            }
                            Button("Dismiss changes") { report?.dismissNotices() }.font(.callout)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading).padding().background(Brand.panel)
                    }
                }
                .scrollContentBackground(.hidden).background(VxBackdrop())
            } else {
                ContentUnavailableView("Check Hardened access", systemImage: "lock.shield",
                    description: Text("Return to Hardened to check access for this account."))
            }
        }
        .navigationTitle("VGuard").navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .onAppear {
            guard let access else { return }
            catalogue = VGuardUpdates.local()
            checking = !model.maximumRequested && model.vguardUpdatesFor == access
        }
        .task(id: checking) {
            guard !model.maximumRequested, checking, let expected = access, model.vguardUpdatesFor == expected else { return }
            do {
                let list = try await VGuardUpdates.refresh(expected: expected, consent: {
                    !model.maximumRequested && checking && model.vguardUpdatesFor == expected
                }, current: { access }, previous: catalogue)
                guard !Task.isCancelled, checking, access == expected, model.vguardUpdatesFor == expected else { return }
                if catalogue?.digest != list.digest {
                    report = nil
                    answer = nil
                    hostname = ""
                    updateStatus = "New signed list installed. Scan again for updated checks."
                } else { updateStatus = "The download matches the local signed list." }
                catalogue = list
            } catch {
                guard !Task.isCancelled, checking, access == expected else { return }
                updateStatus = "Could not verify a current list. The local copy was left unchanged."
            }
            checking = false
        }
        .task(id: report?.id) {
            guard let start = report, start.scope == access else { return }
            await VGuardPhone.observe(scope: start.scope, model: model, protection: protection,
                                      catalogue: { catalogue }) { event in
                guard var current = report, current.accept(event, run: start.id, current: access) else { return false }
                report = current
                return true
            }
        }
        .onChange(of: model.maximumRequested) { _, enabled in
            if enabled { checking = false; updateStatus = "" }
        }
        .onChange(of: access) { previous, next in
            if previous != next { clear(); dismiss() }
        }
        // Retire a report on expiry even if Messenger's regular tick is busy.
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in
            if report?.scope != access { report = nil }
            if access == nil { clear(); dismiss() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            clear()
        }
        .onDisappear { clear() }
    }

    @ViewBuilder private func indicators(_ expected: VGuardScope) -> some View {
        Section("Local domain check") {
            if let catalogue, catalogue.issued <= Date() {
                VStack(alignment: .leading, spacing: 6) {
                    Text(catalogue.fresh() ? "Signed list · \(catalogue.count) hostnames" : "Historical list only")
                        .font(.headline).foregroundStyle(catalogue.fresh() ? Brand.ice : Color.orange)
                    Text("Source snapshot \(catalogue.observed). Expires \(catalogue.expiryText) UTC. Exact matches only.")
                    Text("Echap · Stalkerware Indicators of Compromise · CC BY 4.0. Vellivex hashes the domain names.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                Text("Enter a bare hostname from App Privacy Report. No URL, IP address or port. VGuard never opens or sends the name.")
                SecureField("Hostname", text: $hostname)
                    .keyboardType(.asciiCapable).textInputAutocapitalization(.never).autocorrectionDisabled()
                    .accessibilityIdentifier("vguard-host")
                    .onChange(of: hostname) { _, value in
                        if value.utf8.count > 254 { hostname = ""; answer = .invalid }
                        else if !value.isEmpty { answer = nil }
                    }
                Button("Check locally") {
                    guard access == expected else { clear(); return }
                    answer = catalogue.lookup(hostname)
                    hostname = ""
                }.disabled(hostname.isEmpty).accessibilityIdentifier("vguard-host-check")
                if let answer {
                    switch answer {
                    case .match:
                        Text("Review this match. A listed domain can be shared or reassigned. Check which app contacted it and seek advice on another device if concerned.")
                            .foregroundStyle(.orange)
                    case .absent:
                        Text("No exact match in this list. It is incomplete and cannot establish whether a domain is safe.")
                    case .invalid:
                        Text("Enter just the hostname in ASCII, for example example.org.")
                    case .unavailable:
                        Text("Check your device date before using this list.")
                    }
                }
            } else {
                Text("Not checked · No verified list available. Check the date on this iPhone.")
            }
            Toggle("Check for list updates on opening VGuard", isOn: Binding(get: {
                model.vguardUpdatesFor == expected
            }, set: { enabled in
                guard !model.maximumRequested, access == expected else { clear(); return }
                model.vguardUpdatesFor = enabled ? expected : nil
                if !enabled { checking = false; updateStatus = "" }
            })).disabled(model.maximumRequested).accessibilityIdentifier("vguard-update-consent")
            if model.maximumRequested {
                Label("Maximum Protection keeps the local list and blocks optional downloads.", systemImage: "lock")
            }
            Text("Off by default. During this signed-in session, opening VGuard can download the public list from GitHub. GitHub sees your network address. No results or entered names are sent.")
                .font(.footnote).foregroundStyle(.secondary)
            if !model.maximumRequested, model.vguardUpdatesFor == expected {
                Button(checking ? "Checking signed list…" : "Check for updates now") {
                    guard access == expected else { return }
                    checking = true
                }.disabled(checking)
            }
            if !updateStatus.isEmpty { Text(updateStatus).font(.callout) }
        }
    }

    @ViewBuilder private func summary(_ report: VGuardReport) -> some View {
        let findings = report.findings
        let reviews = findings.filter { $0.status == .review }.count
        let unknown = findings.filter { $0.status == .notChecked }.count
        Section {
            VStack(alignment: .leading, spacing: 8) {
                Text(reviews == 0 ? "No review flags in the checks run" : "Items to review · \(reviews)")
                    .font(.headline).accessibilityAddTraits(.isHeader)
                Text("Not checked · \(unknown)").font(.subheadline.bold())
                Text("Scanned at \(report.scannedAt.formatted(date: .omitted, time: .standard)). While this page stays open, lock status, Messenger permissions and proxy settings are sampled about every \(VGuardReport.sampleSeconds) seconds. Connection changes can also appear between samples. A review flag alone does not mean someone is monitoring you.")
                    .font(.footnote).foregroundStyle(.secondary)
            }.accessibilityElement(children: .combine)
            if !report.changes.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Text("Recent changes").font(.headline)
                    ForEach(report.changes) { change in
                        VStack(alignment: .leading, spacing: 2) {
                            Text(change.message).font(.callout)
                            Text(change.time.formatted(date: .omitted, time: .standard) + " · " + change.status.rawValue)
                                .font(.caption).foregroundStyle(change.status == .review ? Color.orange : Color.secondary)
                        }.accessibilityElement(children: .combine)
                    }
                    if report.omitted > 0 {
                        Text("\(report.omitted) changes omitted. VGuard keeps up to \(VGuardReport.historyLimit), giving review flags priority.")
                            .font(.footnote)
                    }
                    Button("Clear changes") { self.report?.clearChanges() }
                        .accessibilityIdentifier("vguard-clear-changes")
                }
            }
            if protection.isEnabled {
                Button("Review iPhone settings", systemImage: "checklist") {
                    guard report.scope == access else { clear(); return }
                    if protection.beginVGuardReview(report.scope) { clear() }
                    else { reviewUnavailable = true }
                }
                .disabled(protection.busy || model.busy)
                .accessibilityIdentifier("vguard-review-settings")
                Text("Lock Messenger and clear this report. Review several settings for up to ten minutes, then unlock once to scan again.")
                    .font(.footnote).foregroundStyle(.secondary)
                if reviewUnavailable { Text("Check Hardened access and finish pending account changes first.") }
            } else {
                Button("Open Messenger settings", systemImage: "gearshape") {
                    guard report.scope == access, let url = URL(string: UIApplication.openSettingsURLString) else { return }
                    openURL(url) { opened in settingsUnavailable = !opened }
                }
                Text("Set a Messenger PIN to review several settings while chats stay locked.").font(.footnote)
                if settingsUnavailable { Text("Open the Settings app and search for Vellivex.") }
            }
        }
    }

    @ViewBuilder private func results(_ report: VGuardReport) -> some View {
        let findings = report.findings
        ForEach(VGuardStatus.allCases, id: \.self) { status in
            let items = findings.filter { $0.status == status }
            if !items.isEmpty {
                Section {
                    ForEach(items) { item in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(item.title).font(.headline)
                            Text(item.detail).font(.callout).foregroundStyle(.secondary)
                        }.padding(.vertical, 4).accessibilityElement(children: .combine)
                    }
                } header: {
                    Label(status.rawValue, systemImage: status.icon)
                        .foregroundStyle(status.colour).textCase(nil).font(.headline)
                }
            }
        }
    }
}

private extension VGuardStatus {
    var icon: String {
        switch self {
        case .review: return "exclamationmark.triangle"
        case .notChecked: return "questionmark.circle"
        case .checked: return "checkmark.circle"
        case .information: return "info.circle"
        }
    }
    var colour: Color {
        switch self {
        case .review: return .orange
        case .notChecked: return .white
        case .checked: return Brand.mint
        case .information: return Brand.ice
        }
    }
}
