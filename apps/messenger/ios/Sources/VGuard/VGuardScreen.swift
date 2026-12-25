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
                    if let report, report.scope == access {
                        results(report)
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
        .task(id: report?.id) {
            guard let start = report, start.scope == access else { return }
            await VGuardPhone.observe(scope: start.scope, model: model, protection: protection) { event in
                guard var current = report, current.accept(event, run: start.id, current: access) else { return false }
                report = current
                return true
            }
        }
        .onChange(of: access) { _, next in
            if next != report?.scope { report = nil }
        }
        // Retire a report on expiry even if Messenger's regular tick is busy.
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in
            if report?.scope != access { report = nil }
            if access == nil { dismiss() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            report = nil
        }
        .onDisappear { report = nil }
    }

    @ViewBuilder private func results(_ report: VGuardReport) -> some View {
        let findings = report.findings
        let reviews = findings.filter { $0.status == .review }.count
        let unknown = findings.filter { $0.status == .notChecked }.count
        Section {
            VStack(alignment: .leading, spacing: 8) {
                Text(reviews == 0 ? "No review flags in the checks run" : "Items to review · \(reviews)")
                    .font(.headline).accessibilityAddTraits(.isHeader)
                Text("Not checked · \(unknown)").font(.subheadline.bold())
                Text("Scanned at \(report.scannedAt.formatted(date: .omitted, time: .standard)). Connection details update while this page is open. A review flag alone does not mean someone is monitoring you.")
                    .font(.footnote).foregroundStyle(.secondary)
            }.accessibilityElement(children: .combine)
            Button("Open Messenger settings", systemImage: "gearshape") {
                guard report.scope == access, let url = URL(string: UIApplication.openSettingsURLString) else { return }
                openURL(url) { opened in settingsUnavailable = !opened }
            }
            if settingsUnavailable { Text("Open the Settings app and search for Vellivex.") }
        }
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
