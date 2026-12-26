// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import CFNetwork
import CoreLocation
import Security
import CryptoKit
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
                         photos: photoAccess(.readWrite), history: history(model), hardware: hardware(),
                         photoExport: photoAccess(.addOnly), location: locationAccess())
        }
    }

    private static func history(_ model: VxMessenger) -> VGuardHistory {
        model.lockedOut ? .conflict : ((model.logSize ?? 0) > 0 ? .observed : .unknown)
    }

    // No persistent key, device identifier, authentication prompt or remote
    // attestation. This checks a hardware operation only, never the OS.
    private static func hardware() -> VGuardHardware {
        #if targetEnvironment(simulator)
        return .unavailable
        #else
        guard SecureEnclave.isAvailable else { return .unavailable }
        let context = LAContext()
        context.interactionNotAllowed = true
        defer { context.invalidate() }
        guard let policy = SecAccessControlCreateWithFlags(nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
                                                           .privateKeyUsage, nil) else { return .inconclusive }
        do {
            let key = try SecureEnclave.P256.Signing.PrivateKey(compactRepresentable: false,
                                                              accessControl: policy, authenticationContext: context)
            let challenge = Data(UUID().uuidString.utf8)
            let signature = try key.signature(for: challenge)
            return key.publicKey.isValidSignature(signature, for: challenge) ? .verifiedOperation : .inconclusive
        } catch { return .inconclusive }
        #endif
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

    // Snapshot only the app's permission and precision. Never request
    // authorisation, start updates, or read a location from the manager.
    private static func locationAccess() -> VGuardLocation {
        let manager = CLLocationManager()
        let status = manager.authorizationStatus
        switch status {
        case .authorizedWhenInUse, .authorizedAlways:
            let always = status == .authorizedAlways
            switch manager.accuracyAuthorization {
            case .fullAccuracy: return .allowed(precise: true, always: always)
            case .reducedAccuracy: return .allowed(precise: false, always: always)
            @unknown default: return .unknown
            }
        case .denied: return .denied
        case .restricted: return .restricted
        case .notDetermined: return .unrequested
        @unknown default: return .unknown
        }
    }

    private static func photoAccess(_ level: PHAccessLevel) -> VGuardPermission {
        switch PHPhotoLibrary.authorizationStatus(for: level) {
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

    struct ProxySnapshot {
        let setting: VGuardProxy
        var result: VGuardCatalogue.Finding = .unavailable
        // A scan-specific comparison token lives only in the foreground task.
        var token: String?
    }

    /// Consult local rules only. No PAC execution, DNS lookup, address logging
    /// or hostname exposure to the view, report, disk or update service.
    static func inspect(_ rules: [[String: Any]], nonce: String, list: VGuardCatalogue?) -> ProxySnapshot {
        guard !rules.isEmpty else { return ProxySnapshot(setting: .unknown) }
        var observations = [String]()
        var match = false, incomplete = false
        for rule in rules {
            guard let type = rule[kCFProxyTypeKey as String] as? String else { return ProxySnapshot(setting: .unknown) }
            if type == (kCFProxyTypeNone as String) { continue }
            let host = rule[kCFProxyHostNameKey as String] as? String
            let port = (rule[kCFProxyPortNumberKey as String] as? NSNumber)?.stringValue ?? ""
            observations.append([type, host?.lowercased() ?? "", port].joined(separator: "|"))
            guard let host, let list else { incomplete = true; continue }
            switch list.lookup(host) {
            case .match: match = true
            case .absent: break
            case .unavailable, .invalid: incomplete = true
            }
        }
        guard !observations.isEmpty else { return ProxySnapshot(setting: .direct) }
        let token = VGuardCatalogue.hash(Data(([nonce] + observations).joined(separator: "\n").utf8))
        return ProxySnapshot(setting: .configured, result: match ? .match : (incomplete ? .unavailable : .absent),
                             token: token)
    }

    private static func proxy(_ path: VGuardRoute, nonce: String, list: VGuardCatalogue?) -> ProxySnapshot {
        guard case .connected = path else { return ProxySnapshot(setting: .unknown) }
        return preferredProxy(nonce: nonce, list: list)
    }

    private static func preferredProxy(nonce: String, list: VGuardCatalogue?) -> ProxySnapshot {
        guard let url = URL(string: VxMatrixRules.home),
              let settings = CFNetworkCopySystemProxySettings()?.takeRetainedValue(),
              let rules = CFNetworkCopyProxiesForURL(url as CFURL, settings)
                .takeRetainedValue() as? [[String: Any]] else { return ProxySnapshot(setting: .unknown) }
        return inspect(rules, nonce: nonce, list: list)
    }

    // Recheck local proxy selection immediately before a protected operation.
    static func directNow() -> Bool {
        preferredProxy(nonce: UUID().uuidString, list: nil).setting == .direct
    }

    private enum Signal: Sendable {
        case path(VGuardRoute)
        case notices(VGuardPreview)
        case resample
    }

    /// Every read requires a current signed grant. A new scan or departure
    /// cancels both observation and periodic sampling, including on lock.
    static func observe(scope expected: VGuardScope, model: VxMessenger, protection: DeviceProtection,
                        routeOnly: Bool = false,
                        catalogue: @MainActor () -> VGuardCatalogue? = { nil },
                        receive: @MainActor (VGuardEvent) -> Bool) async {
        guard !Task.isCancelled, scope(model, protection) == expected else { return }
        let (events, sink) = AsyncStream<Signal>.makeStream(bufferingPolicy: .bufferingNewest(8))
        let monitor = NWPathMonitor()
        let timer = Task {
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(routeOnly ? 10 : VGuardReport.sampleSeconds)) } catch { return }
                sink.yield(.resample)
            }
        }
        defer {
            timer.cancel()
            monitor.cancel()
            sink.finish()
        }
        monitor.pathUpdateHandler = { path in sink.yield(.path(route(path))) }
        monitor.start(queue: DispatchQueue(label: "com.vellivex.vguard.path"))
        func notices() {
            UNUserNotificationCenter.current().getNotificationSettings { settings in
                sink.yield(.notices(previews(settings)))
            }
        }
        if !routeOnly { notices() }
        let nonce = UUID().uuidString
        var last: String?
        for await event in events {
            guard !Task.isCancelled, scope(model, protection) == expected else { return }
            let path: VGuardRoute
            switch event {
            case .path(let new): path = new
            case .notices(let preview):
                guard receive(.previews(preview)) else { return }
                continue
            case .resample:
                if !routeOnly {
                    let values = VGuardAccess(microphone: permission(.audio), camera: permission(.video),
                                              photos: photoAccess(.readWrite), history: history(model),
                                              photoExport: photoAccess(.addOnly), location: locationAccess(),
                                              authentication: authentication(), pin: protection.isEnabled)
                    guard receive(.access(values)) else { return }
                    notices()
                }
                path = route(monitor.currentPath)
            }
            guard !Task.isCancelled, scope(model, protection) == expected else { return }
            let next = proxy(path, nonce: nonce, list: catalogue())
            guard receive(.route(path, next.setting)) else { return }
            if next.setting == .configured {
                let replaced = last != nil && last != next.token
                guard receive(.proxyHost(next.result, replaced: replaced)) else { return }
            }
            last = next.token
        }
    }
}
