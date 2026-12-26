// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit
import UniformTypeIdentifiers
import UserNotifications

@MainActor
enum ProtectionClipboard {
    private static var copies = ProtectionCopyPolicy()
    private static var timer: Task<Void,Never>?
    private static var now: TimeInterval { ProcessInfo.processInfo.systemUptime }
    private static var active: Bool {
        UIApplication.shared.applicationState == .active &&
            UIApplication.shared.isProtectedDataAvailable && !UIScreen.main.isCaptured
    }

    @discardableResult static func copy(_ text: String) -> Bool {
        guard !text.isEmpty, active else { return false }
        let board = UIPasteboard.general
        let before = board.changeCount
        let expiry = Date().addingTimeInterval(ProtectionCopyPolicy.lifetime)
        board.setItems([[UTType.utf8PlainText.identifier:text]],
                       options:[.localOnly:true,.expirationDate:expiry])
        guard let token = copies.wrote(before:before,after:board.changeCount,now:now) else { return false }
        timer?.cancel()
        guard active else { clearOwned(); return false }
        schedule(token.id)
        return true
    }

    // ExpirationDate works even if iOS suspends this process. A second,
    // monotonic deadline handles an active process and wall clock changes.
    private static func schedule(_ id: UUID) {
        timer = Task { @MainActor in
            do { try await Task.sleep(for:.seconds(ProtectionCopyPolicy.lifetime)) }
            catch { return }
            guard !Task.isCancelled, copies.latest?.id == id else { return }
            clearOwned()
        }
    }

    static func clearOwned() { check(immediately:true) }
    static func clearIfDue() { check(immediately:false) }

    private static func check(immediately: Bool) {
        guard let id = copies.latest?.id else { return }
        let board = UIPasteboard.general
        copies.clear(id,now:now,immediately:immediately,
                     revision:{ board.changeCount },erase:{ board.items = [] })
        if copies.latest?.due != false {
            timer?.cancel()
            timer = nil
        }
    }
}

enum ProtectionNotices {
    /// No sender, message, destination identifiers or suggested reply actions.
    static func message() -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = "Vellivex"
        content.body = "Open Messenger to check your messages."
        content.interruptionLevel = .passive
        return content
    }

    @MainActor static func clearAll() {
        ProtectionClipboard.clearOwned()
        let center = UNUserNotificationCenter.current()
        center.removeAllDeliveredNotifications()
        center.removeAllPendingNotificationRequests()
    }
}

/// Install a synchronous native cover in addition to removing sensitive SwiftUI
/// content. This covers presented sheets before the app switcher takes a snapshot.
@MainActor
private final class ProtectionShield: ObservableObject {
    private var covers: [UIView] = []
    private var generation: UInt64 = 0

    func hide() {
        generation &+= 1
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        for window in scenes.flatMap({ $0.windows }) where !window.isHidden && window.windowLevel == .normal {
            if let view = covers.first(where: { $0.superview === window }) {
                window.bringSubviewToFront(view)
                continue
            }
            let cover = UIView(frame: window.bounds)
            cover.backgroundColor = UIColor(red: 0.047, green: 0.082, blue: 0.106, alpha: 1)
            cover.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            cover.accessibilityViewIsModal = true
            cover.isAccessibilityElement = true
            cover.accessibilityLabel = "Messenger hidden"
            let icon = UIImageView(image: UIImage(systemName: "lock.fill"))
            icon.tintColor = UIColor(red: 0.647, green: 0.898, blue: 0.929, alpha: 1)
            icon.contentMode = .scaleAspectFit
            icon.frame = CGRect(x: (window.bounds.width - 36) / 2, y: (window.bounds.height - 44) / 2, width: 36, height: 44)
            icon.autoresizingMask = [.flexibleLeftMargin, .flexibleRightMargin, .flexibleTopMargin, .flexibleBottomMargin]
            cover.addSubview(icon)
            window.addSubview(cover)
            covers.append(cover)
        }
    }

    func revealAfterUpdate() {
        let scheduled = generation
        DispatchQueue.main.async { [weak self] in
            guard let self, self.generation == scheduled,
                  UIApplication.shared.applicationState == .active, !UIScreen.main.isCaptured else { return }
            self.covers.forEach { $0.removeFromSuperview() }
            self.covers.removeAll()
        }
    }
}

@MainActor
struct ProtectionGate<Content: View>: View {
    @ObservedObject var protection: DeviceProtection
    let hardened: Bool
    let eraseLocal: ProtectionOperation
    let onCapture: () -> Void
    let content: () -> Content
    @StateObject private var shield = ProtectionShield()
    @Environment(\.scenePhase) private var scene

    init(protection: DeviceProtection, hardened: Bool, eraseLocal: @escaping ProtectionOperation,
         onCapture: @escaping () -> Void = {}, @ViewBuilder content: @escaping () -> Content) {
        self.protection = protection
        self.hardened = hardened
        self.eraseLocal = eraseLocal
        self.onCapture = onCapture
        self.content = content
    }

    var body: some View {
        Group {
            if protection.mode == .open && scene == .active {
                content()
            } else {
                ZStack {
                    ProtectionStyle.ink.ignoresSafeArea()
                    switch protection.mode {
                    case .decoy:
                        ProtectionDecoyInbox(relock: protection.lock)
                    case .locked:
                        if let review = protection.currentReview {
                            VGuardSettingsChecklist(protection: protection, review: review)
                        } else {
                            ProtectionUnlock(protection: protection, eraseLocal: eraseLocal)
                        }
                    case .capture:
                        VStack(spacing: 18) {
                            ProtectionMark()
                            Text("Messenger hidden").font(.title2.bold())
                            if protection.captured {
                                Text("Stop screen recording or mirroring to continue.")
                            } else if protection.screenshotNotice {
                                Text("iOS took a screenshot before Messenger could lock. Review it in Photos.").padding(.horizontal)
                            } else {
                                Text("Screen recording or mirroring has stopped.")
                            }
                            if !protection.captured {
                                Button("Return to Messenger") { protection.returnAfterCapture() }
                                    .buttonStyle(.borderedProminent)
                            }
                        }
                    case .unavailable:
                        VStack(spacing: 18) {
                            ProtectionMark()
                            Text(ProtectionFailure.storage.message)
                            Button("Try again") { protection.reload() }.buttonStyle(.borderedProminent)
                        }
                    case .erasing:
                        VStack(spacing: 18) {
                            ProtectionMark()
                            if protection.busy {
                                if protection.serverClosing {
                                    ProgressView(protection.replacingProfile ? "Checking profile replacement" : "Checking account closure")
                                } else { ProgressView("Removing local data") }
                            } else {
                                if protection.serverClosing {
                                    Text(protection.replacingProfile
                                         ? "Data removed on this iPhone. Connect to check profile replacement, then verify the same email."
                                         : "Data removed on this iPhone. Connect to finish closing the account.")
                                } else { Text("Local removal is incomplete.") }
                                Button(protection.serverClosing ? "Check status" : "Retry removal",
                                       role: protection.serverClosing ? nil : .destructive) {
                                    Task { await protection.retryRemoval(eraseLocal) }
                                }.buttonStyle(.bordered)
                            }
                        }
                    default: ProtectionMark()
                    }
                }
                .foregroundStyle(.white).tint(ProtectionStyle.aqua)
                .multilineTextAlignment(.center).preferredColorScheme(.dark)
            }
        }
        .privacySensitive()
        .task(id: protection.settingsReview?.id) {
            guard let id = protection.settingsReview?.id else { return }
            while !Task.isCancelled && protection.settingsReview?.id == id {
                protection.retireStaleReview()
                do { try await Task.sleep(for: .seconds(1)) } catch { return }
            }
        }
        .onChange(of: protection.mode) { _, mode in
            if mode == .locked || mode == .decoy { ProtectionNotices.clearAll() }
        }
        .onChange(of: scene, initial: true) { _, phase in sync(active: phase == .active) }
        .onChange(of: hardened) { _, _ in sync(active: scene == .active) }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.willResignActiveNotification)) { _ in
            sync(active: false)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didEnterBackgroundNotification)) { _ in
            protection.backgrounded()
            sync(active:false)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            ProtectionClipboard.clearOwned()
            protection.lock()
            sync(active:false)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.didBecomeActiveNotification)) { _ in
            sync(active: scene == .active)
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in
            ProtectionClipboard.clearOwned()
            if protection.screenshotTaken() {
                shield.hide()
                ProtectionNotices.clearAll()
                onCapture()
                shield.revealAfterUpdate()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIScreen.capturedDidChangeNotification)) { _ in
            sync(active: scene == .active)
        }
    }

    private func sync(active: Bool) {
        let visible = active && UIApplication.shared.applicationState == .active
        let captured = UIScreen.main.isCaptured
        if !visible || captured { shield.hide() }
        if captured || (!visible && protection.isEnabled) { ProtectionClipboard.clearOwned() }
        else if visible { ProtectionClipboard.clearIfDue() }
        let prompt = scene != .background && UIApplication.shared.applicationState != .background
        if protection.update(active: visible, captured: captured, hardened: hardened, inactivePrompt:prompt) {
            onCapture()
        }
        if visible && !captured { shield.revealAfterUpdate() }
    }
}
