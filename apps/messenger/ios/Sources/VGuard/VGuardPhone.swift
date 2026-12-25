// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import CFNetwork
import Foundation
import LocalAuthentication
import Network
import Photos
import UIKit
import UserNotifications

/// All probes are snapshots of public system settings for this app. No
/// authorisation request, packet capture, local network scan or server call.
@MainActor
enum VGuardPhone {
    static func scope(_ model: VxMessenger, _ protection: DeviceProtection) -> VGuardScope? {
        VGuardScope(account: model.accountForProtection, visibleUser: model.userID,
                    expiry: model.expiry, now: vxNow() / 1_000,
                    ready: model.started && model.ready,
                    foreground: UIApplication.shared.applicationState == .active,
                    unlocked: protection.isUnlocked,
                    captured: protection.captured || UIScreen.main.isCaptured)
    }

    static func scan(_ model: VxMessenger, _ protection: DeviceProtection) -> VGuardReport? {
        VGuardReport.start(scope: scope(model, protection)) {
            VGuardDevice(system: UIDevice.current.systemVersion, authentication: authentication(),
                         pin: protection.isEnabled, microphone: permission(.audio), camera: permission(.video),
                         photos: photoAccess(), history: model.lockedOut ? .conflict :
                            ((model.logSize ?? 0) > 0 ? .observed : .unknown))
        }
    }

    private static func authentication() -> VGuardAuth {
        let context = LAContext()
        defer { context.invalidate() }
        var error: NSError?
        if context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) { return .available }
        if let failure = error as? LAError, failure.code == .passcodeNotSet { return .noPasscode }
        return .unknown
    }

    private static func permission(_ media: AVMediaType) -> VGuardPermission {
        switch AVCaptureDevice.authorizationStatus(for: media) {
        case .authorized: return .allowed
        case .notDetermined: return .unrequested
        case .denied: return .denied
        case .restricted: return .restricted
        @unknown default: return .unknown
        }
    }

    private static func photoAccess() -> VGuardPermission {
        switch PHPhotoLibrary.authorizationStatus(for: .readWrite) {
        case .authorized: return .allowed
        case .limited: return .selected
        case .notDetermined: return .unrequested
        case .denied: return .denied
        case .restricted: return .restricted
        @unknown default: return .unknown
        }
    }

    private nonisolated static func previews(_ settings: UNNotificationSettings) -> VGuardPreview {
        if settings.authorizationStatus == .denied || settings.authorizationStatus == .notDetermined ||
            settings.lockScreenSetting == .disabled { return .off }
        guard settings.lockScreenSetting == .enabled else { return .unknown }
        switch settings.showPreviewsSetting {
        case .always: return .always
        case .never, .whenAuthenticated: return .hidden
        @unknown default: return .unknown
        }
    }

    private nonisolated static func route(_ path: NWPath) -> VGuardRoute {
        switch path.status {
        case .satisfied:
            let interfaces: [(NWInterface.InterfaceType, VGuardRoute.Kind)] = [
                (.wifi, .wireless), (.cellular, .mobile), (.wiredEthernet, .wired)
            ]
            let kinds = interfaces.filter { path.usesInterfaceType($0.0) }.map { $0.1 }
            let kind: VGuardRoute.Kind = kinds.count > 1 ? .multiple : (kinds.first ?? .other)
            return .connected(kind, dns: path.supportsDNS)
        case .unsatisfied, .requiresConnection: return .offline
        @unknown default: return .unknown
        }
    }

    // Inspect only the recommended proxy types. Never fetch or evaluate a PAC
    // script, resolve a host, or pass a proxy address back to the report.
    private static func proxy(_ path: VGuardRoute) -> VGuardProxy {
        guard case .connected = path, let url = URL(string: VxMatrixRules.home),
              let settings = CFNetworkCopySystemProxySettings()?.takeRetainedValue(),
              let rules = CFNetworkCopyProxiesForURL(url as CFURL, settings)
                .takeRetainedValue() as? [[String: Any]], !rules.isEmpty else { return .unknown }
        let kinds = rules.compactMap { $0[kCFProxyTypeKey as String] as? String }
        guard kinds.count == rules.count else { return .unknown }
        return kinds.contains { $0 != (kCFProxyTypeNone as String) } ? .configured : .direct
    }

    private enum Signal: Sendable {
        case path(VGuardRoute)
        case notices(VGuardPreview)
    }

    /// The view owns this task. A fresh scan, departure or invalid grant
    /// cancels it. A slow system callback leaves the item marked Not checked.
    static func observe(scope expected: VGuardScope, model: VxMessenger, protection: DeviceProtection,
                        receive: @MainActor (VGuardEvent) -> Bool) async {
        guard !Task.isCancelled, scope(model, protection) == expected else { return }
        let (events, sink) = AsyncStream<Signal>.makeStream(bufferingPolicy: .bufferingNewest(8))
        let monitor = NWPathMonitor()
        defer {
            monitor.cancel()
            sink.finish()
        }
        monitor.pathUpdateHandler = { path in sink.yield(.path(route(path))) }
        monitor.start(queue: DispatchQueue(label: "com.vellivex.vguard.path"))
        UNUserNotificationCenter.current().getNotificationSettings { settings in
            sink.yield(.notices(previews(settings)))
        }
        for await event in events {
            guard !Task.isCancelled, scope(model, protection) == expected else { return }
            let update: VGuardEvent
            switch event {
            case .path(let path): update = .route(path, proxy(path))
            case .notices(let preview): update = .previews(preview)
            }
            guard receive(update) else { return }
        }
    }
}
