// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

/// No scan findings, device settings, hosts or message data. This state never
/// leaves memory and is independent of the actual Messenger unlock decision.
struct VGuardSettingsReview {
    enum Page: String, CaseIterable, Identifiable {
        case permissions, alerts, privacy, apps, mobile, sharing, management, wireless, updates, passcode
        var id: String { rawValue }
        var title: String {
            switch self {
            case .permissions: return "Vellivex permissions"
            case .alerts: return "Lock Screen previews"
            case .privacy: return "App Privacy Report"
            case .apps: return "Other apps’ permissions"
            case .mobile: return "Mobile data by app"
            case .sharing: return "Safety Check"
            case .management: return "VPN and device management"
            case .wireless: return "Wi-Fi and proxy"
            case .updates: return "iOS updates"
            case .passcode: return "Passcode and biometrics"
            }
        }
        var route: String {
            switch self {
            case .permissions: return "In Settings, search for Vellivex. Check Camera, Microphone, Photos and Location. Review Precise Location if enabled."
            case .alerts: return "Settings → Notifications → Vellivex → Show Previews. Review which alerts can appear while locked."
            case .privacy: return "Settings → Privacy & Security → App Privacy Report. Review sensor and network activity."
            case .apps: return "Settings → Privacy & Security. Check access by app for Camera, Microphone, Photos and Location Services."
            case .mobile: return "Settings → Mobile Service or Cellular. Review usage by app. Disabling mobile data still leaves access over Wi-Fi."
            case .sharing: return "Settings → Privacy & Security → Safety Check. Review who has access before making changes."
            case .management: return "Settings → General → VPN & Device Management. Confirm unfamiliar profiles with their administrator."
            case .wireless: return "Settings → Wi-Fi → info beside the connected network. Review Configure DNS and Configure Proxy."
            case .updates: return "Settings → General → Software Update. Review available updates."
            case .passcode: return "In Settings, open Face ID & Passcode or Touch ID & Passcode. Check access while locked."
            }
        }
        @MainActor var shortcut: URL? {
            switch self {
            case .permissions: return URL(string: UIApplication.openSettingsURLString)
            case .alerts: return URL(string: UIApplication.openNotificationSettingsURLString)
            default: return nil
            }
        }
    }

    let id = UUID()
    let grant: VGuardScope
    private let start: ContinuousClock.Instant
    private(set) var reviewed = Set<Page>()
    private(set) var returning = false

    init(grant: VGuardScope, start: ContinuousClock.Instant = ContinuousClock().now) {
        self.grant = grant
        self.start = start
    }
    func current(at stamp: ContinuousClock.Instant = ContinuousClock().now) -> Bool {
        stamp >= start && stamp < start.advanced(by: .seconds(600))
    }
    mutating func toggle(_ page: Page) {
        guard !returning else { return }
        if !reviewed.insert(page).inserted { reviewed.remove(page) }
    }
    mutating func finish() {
        reviewed.removeAll()
        returning = true
    }
}

@MainActor struct VGuardSettingsChecklist: View {
    @ObservedObject var protection: DeviceProtection
    let review: VGuardSettingsReview
    @Environment(\.openURL) private var openURL
    @State private var unavailable: VGuardSettingsReview.Page?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Label("Messenger locked", systemImage: "lock.fill").font(.headline).foregroundStyle(Brand.ice)
                Text("Review iPhone settings").font(.title.bold())
                Text("The scan has cleared. Open Settings and return here for each step. Mark items yourself. A tick records your review only.")
                ProgressView(value: Double(review.reviewed.count), total: Double(VGuardSettingsReview.Page.allCases.count))
                Text("\(review.reviewed.count) of \(VGuardSettingsReview.Page.allCases.count) reviewed · Ends after ten minutes or when this iPhone locks.")
                    .font(.footnote).foregroundStyle(.secondary)
                ForEach(VGuardSettingsReview.Page.allCases) { page in
                    VStack(alignment: .leading, spacing: 10) {
                        Text(page.title).font(.headline)
                        Text(page.route).font(.callout)
                        if let url = page.shortcut {
                            Button("Open in Settings", systemImage: "arrow.up.right.square") {
                                guard protection.currentReview?.id == review.id else { return }
                                openURL(url) { success in unavailable = success ? nil : page }
                            }
                            .buttonStyle(.bordered)
                            .accessibilityLabel("Open " + page.title + " in Settings")
                            if unavailable == page {
                                Text("Use the steps above to open this setting manually.").font(.footnote)
                            }
                        }
                        let checked = review.reviewed.contains(page)
                        Button(checked ? "Reviewed" : "Mark reviewed", systemImage: checked ? "checkmark.circle.fill" : "circle") {
                            protection.markReview(page, id: review.id)
                        }
                        .font(.callout.bold()).foregroundStyle(checked ? Brand.mint : Brand.ice)
                        .accessibilityLabel((checked ? "Undo review for " : "Mark reviewed, ") + page.title)
                        .accessibilityIdentifier("vguard-review-" + page.id)
                        .frame(minHeight: 44)
                    }
                    .padding().frame(maxWidth: .infinity, alignment: .leading)
                    .background(Brand.panel, in: RoundedRectangle(cornerRadius: 18))
                }
                Button("Discard checklist") { protection.finishReview(id: review.id, returnToVGuard: false) }
                    .frame(maxWidth: .infinity, minHeight: 44)
            }
            .multilineTextAlignment(.leading).padding().frame(maxWidth: 550)
        }
        .safeAreaInset(edge: .bottom) {
            Button("Unlock and return to VGuard") { protection.finishReview(id: review.id, returnToVGuard: true) }
                .buttonStyle(VxPrimary()).accessibilityIdentifier("vguard-review-finish")
                .padding().background(Brand.ink)
        }
        .privacySensitive()
    }
}
