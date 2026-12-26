// SPDX-License-Identifier: AGPL-3.0-only
import Foundation

/// The live account value comes from VxMessenger.accountForProtection. Its
/// entitlement is verified against the issuer, account and clock on every read.
struct VGuardScope: Equatable {
    private let user: String
    private let device: String
    private let expiry: Int64

    init?(account: (userID: String, deviceID: String, entitled: Bool)?,
          visibleUser: String?, expiry: Int64?, now: Int64, ready: Bool,
          foreground: Bool, unlocked: Bool, captured: Bool) {
        guard let account, account.entitled, account.userID == visibleUser,
              !account.userID.isEmpty, !account.deviceID.isEmpty, let expiry,
              now > 0, now < expiry, ready, foreground, unlocked, !captured else { return nil }
        self.user = account.userID
        self.device = account.deviceID
        self.expiry = expiry
    }

    // The scan requires an unlocked device. A settings checklist can only
    // compare its original grant to the still-signed account while locked.
    func allowsReview(account: ProtectionAccount?, now: Int64) -> Bool {
        guard let account, account.entitled, now > 0, now < expiry else { return false }
        return account.userID == user && account.deviceID == device
    }
}

enum VGuardStatus: String, CaseIterable {
    case review = "Review"
    case notChecked = "Not checked"
    case checked = "Checked"
    case information = "Information"
}

struct VGuardFinding: Identifiable, Equatable {
    let id: String
    let status: VGuardStatus
    let title: String
    let detail: String
    init(_ id: String, _ status: VGuardStatus, _ title: String, _ detail: String) {
        self.id = id
        self.status = status
        self.title = title
        self.detail = detail
    }
}

enum VGuardAuth: Sendable { case available, noPasscode, unknown }
enum VGuardPermission: Sendable { case allowed, selected, denied, restricted, unrequested, unknown }
enum VGuardLocation: Equatable, Sendable {
    case allowed(precise: Bool, always: Bool)
    case denied, restricted, unrequested, unknown

    func expanded(from old: Self) -> Bool {
        guard old != .unknown, case .allowed(let precise, let always) = self else { return false }
        guard case .allowed(let wasPrecise, let wasAlways) = old else { return true }
        return (precise && !wasPrecise) || (always && !wasAlways)
    }
}

enum VGuardPreview: Sendable { case always, hidden, off, unknown }
enum VGuardProxy: Sendable { case configured, direct, unknown }
enum VGuardHistory: Sendable { case conflict, observed, unknown }
enum VGuardRoute: Equatable, Sendable {
    enum Kind: String, Sendable {
        case wireless = "Wi-Fi", mobile = "Mobile data", wired = "Ethernet"
        case multiple = "Several network interfaces", other = "Other connection"
    }
    case connected(Kind, dns: Bool)
    case offline, unknown
}

enum VGuardHardware { case verifiedOperation, unavailable, inconclusive }

struct VGuardAccess: Sendable {
    let microphone, camera, photos: VGuardPermission
    let history: VGuardHistory
    var photoExport: VGuardPermission = .unknown
    var location: VGuardLocation?
    var authentication: VGuardAuth?
    var pin: Bool?
}

struct VGuardDevice {
    let system: String
    var authentication: VGuardAuth
    var pin: Bool
    var microphone, camera, photos: VGuardPermission
    var history: VGuardHistory
    var hardware: VGuardHardware = .unavailable
    var photoExport: VGuardPermission = .unknown
    var location: VGuardLocation?
}

enum VGuardEvent: Sendable {
    case route(VGuardRoute, VGuardProxy)
    case previews(VGuardPreview)
    case access(VGuardAccess)
    case proxyHost(VGuardCatalogue.Finding, replaced: Bool)
}

/// Only the foreground scan owns these values. No URLs, network names, IP
/// addresses, app lists, files, photos or notification content enter a report.
struct VGuardReport: Identifiable {
    let id = UUID()
    static let sampleSeconds = 5
    static let historyLimit = 12
    struct Change: Identifiable {
        let id = UUID()
        let time = Date()
        let status: VGuardStatus
        let message: String
    }

    let scannedAt = Date()
    let scope: VGuardScope
    private var phone: VGuardDevice
    private var proxyFinding = VGuardCatalogue.Finding.unavailable
    private(set) var notices = [String]()

    private(set) var changes = [Change]()
    private(set) var omitted = 0

    private mutating func notify(_ text: String, _ status: VGuardStatus = .information) {
        // Keep actual reversals and repeats in the foreground history. As on
        // Android, discard the oldest routine event first, then a gap, then a warning.
        changes.insert(Change(status: status, message: text), at: 0)
        if changes.count > Self.historyLimit {
            let index = changes.lastIndex { $0.status == .information }
                ?? changes.lastIndex { $0.status == .notChecked }
                ?? (changes.count - 1)
            changes.remove(at: index)
            omitted += 1
        }
        notices.removeAll { $0 == text }
        notices.insert(text, at: 0)
        if notices.count > 6 { notices.removeLast() }
    }

    mutating func dismissNotices() { notices.removeAll() }
    mutating func clearChanges() {
        changes.removeAll()
        omitted = 0
        dismissNotices()
    }
    private var route = VGuardRoute.unknown
    private var proxy = VGuardProxy.unknown
    private var previews = VGuardPreview.unknown
    private var observedRoute = false
    private(set) var changed = false

    static func start(scope: VGuardScope?, read: () -> VGuardDevice) -> Self? {
        guard let scope else { return nil }
        return Self(scope: scope, phone: read())
    }

    /// A late callback from an old monitor cannot change a replacement report.
    @discardableResult
    mutating func accept(_ event: VGuardEvent, run: UUID, current: VGuardScope?) -> Bool {
        guard run == id, current == scope else { return false }
        switch event {
        case .previews(let result):
            if previews != .unknown && result != .unknown && previews != result {
                notify(result == .always ? "Lock Screen previews now allowed" : "Lock Screen previews changed",
                       result == .always ? .review : .information)
            } else if previews != .unknown && result == .unknown {
                notify("Lock Screen preview setting unavailable", .notChecked)
            }
            previews = result
        case .access(let sample):
            for (label, old, new) in [("Microphone", phone.microphone, sample.microphone),
                                      ("Camera", phone.camera, sample.camera),
                                      ("Photos", phone.photos, sample.photos),
                                      ("Save to Photos", phone.photoExport, sample.photoExport)] {
                if old != .unknown && new != .unknown && old != new {
                    let expanded = new == .allowed || (new == .selected && old != .allowed)
                    notify(label + (expanded ? " access expanded" : " access changed"), expanded ? .review : .information)
                } else if old != .unknown && new == .unknown {
                    notify(label + " permission unavailable", .notChecked)
                }
            }
            if let location = sample.location {
                if let old = phone.location, old != .unknown && old != location {
                    if location == .unknown { notify("Location permission unavailable", .notChecked) }
                    else if location.expanded(from: old) { notify("Location access expanded", .review) }
                    else { notify("Location access changed") }
                }
                phone.location = location
            }
            if let authentication = sample.authentication, authentication != phone.authentication {
                switch authentication {
                case .available: notify("iPhone authentication available")
                case .noPasscode: notify("No iPhone passcode", .review)
                case .unknown: notify("iPhone authentication status unavailable", .notChecked)
                }
                phone.authentication = authentication
            }
            if let pin = sample.pin, pin != phone.pin {
                notify(pin ? "Messenger App Lock enabled" : "Messenger App Lock disabled", pin ? .information : .review)
                phone.pin = pin
            }
            if phone.history != .conflict && sample.history == .conflict { notify("Contact key conflict", .review) }
            phone.history = sample.history
            phone.microphone = sample.microphone
            phone.camera = sample.camera
            phone.photos = sample.photos
            phone.photoExport = sample.photoExport
        case .route(let path, let setting):
            if observedRoute && route != path {
                changed = true
                notify("Connection or DNS availability changed")
            }
            if observedRoute && proxy != setting {
                changed = true
                if setting == .configured { notify("A proxy appeared for Messenger", .review) }
                else if setting == .direct { notify("Proxy settings changed") }
            }
            if proxy != setting || route != path { proxyFinding = .unavailable }
            observedRoute = true
            route = path
            proxy = setting
        case .proxyHost(let result, let replaced):
            guard case .connected = route, proxy == .configured else { return false }
            if replaced {
                changed = true
                notify("Messenger’s proxy destination changed", .review)
            }
            if result == .match && proxyFinding != .match { notify("Proxy hostname matches an indicator", .review) }
            proxyFinding = result
        }
        return true
    }

    static let limit = "A scan can miss spyware. It cannot certify this iPhone, its router or the mobile network as safe."

    var findings: [VGuardFinding] {
        var rows = [VGuardFinding]()
        func add(_ id: String, _ status: VGuardStatus, _ title: String, _ detail: String) {
            rows.append(VGuardFinding(id, status, title, detail))
        }
        switch phone.hardware {
        case .verifiedOperation:
            add("enclave", .checked, "Secure Enclave operation", "A temporary hardware key signed a local challenge and its public key verified the result. The key was discarded. This does not verify iOS or rule out tampering.")
        case .unavailable:
            add("enclave", .notChecked, "Secure Enclave operation", "Hardware signing is unavailable in this environment. This is expected in the Simulator.")
        case .inconclusive:
            add("enclave", .notChecked, "Secure Enclave operation", "iOS could not complete the temporary key check. Unlock the iPhone and try again. This alone does not indicate compromise.")
        }
        add("integrity", .notChecked, "System integrity and jailbreaks", "Messenger cannot attest this iPhone’s operating system or determine whether it is jailbroken. Check software updates and unexpected management profiles.")
        switch phone.authentication {
        case .available:
            add("auth", .checked, "iPhone authentication", "iOS reports that device authentication is available. Passcode strength is private.")
        case .noPasscode:
            add("auth", .review, "No iPhone passcode", "Set a device passcode in Settings under Face ID & Passcode or Touch ID & Passcode.")
        case .unknown:
            add("auth", .notChecked, "iPhone authentication", "iOS could not confirm whether device authentication is available. Check Passcode in Settings.")
        }
        add("pin", phone.pin ? .checked : .review, "Messenger App Lock", phone.pin ?
            "A Messenger PIN is set." : "Add a PIN in Hardened under PIN, keyboard and erasure to protect chats on an unlocked iPhone.")
        add("capture", .checked, "Screen sharing", "iOS reported no active recording or mirroring when the scan began. Screenshots and external cameras can still capture the screen.")
        switch phone.history {
        case .conflict:
            add("keys", .review, "Contact key conflict", "Messenger blocked delivery after conflicting key records. Confirm contact codes through another trusted channel before sharing.")
        case .observed:
            add("keys", .information, "Contact key history", "Messenger has seen a signed log this session. Compare contact codes independently to check who holds each key.")
        case .unknown:
            add("keys", .notChecked, "Contact key history", "No populated key log has been observed this session. Compare contact codes independently.")
        }

        for (id, title, permission) in [("mic", "Microphone", phone.microphone),
                                        ("camera", "Camera", phone.camera),
                                        ("photos", "Read photos", phone.photos),
                                        ("photoExport", "Save to Photos", phone.photoExport)] {
            let accessTitle = "Messenger · " + title
            switch permission {
            case .allowed where id == "photos":
                add(id, .review, accessTitle, "Full photo library access is enabled. Choose selected photos in Settings if you prefer to limit access.")
            case .allowed where id == "photoExport":
                add(id, .information, accessTitle, "iOS permits saving to Photos. Exports can remain in the photo library after Messenger data is removed.")
            case .allowed:
                add(id, .information, accessTitle, "Allowed for Messenger. Permission alone does not indicate recording. Review it if you no longer use this feature.")
            case .selected:
                add(id, .information, accessTitle, "Messenger can read selected photos.")
            case .denied:
                add(id, .information, accessTitle, "Access is denied.")
            case .restricted:
                add(id, .information, accessTitle, "iOS restricts this permission.")
            case .unrequested:
                add(id, .information, accessTitle, "Access has not been requested.")
            case .unknown:
                add(id, .notChecked, accessTitle, "Open Messenger’s settings to check this permission.")
            }
        }
        let location = "Messenger · Location"
        switch phone.location {
        case nil: break
        case .allowed(let precise, let always):
            let accuracy = precise ? "Precise" : "Approximate"
            let scope = always ? "Always" : "While Using the App"
            add("location", always || precise ? .review : .information, location,
                accuracy + " location is enabled · " + scope + ". Review Location in Settings. VGuard reads the permission only and never requests a position.")
        case .denied:
            add("location", .information, location, "Location is denied or Location Services are off.")
        case .restricted:
            add("location", .information, location, "iOS restricts access to location.")
        case .unrequested:
            add("location", .information, location, "Location access has not been requested.")
        case .unknown:
            add("location", .notChecked, location, "Check Location in Messenger’s settings.")
        }
        switch previews {
        case .always:
            add("alerts", .review, "Lock Screen previews", "iOS allows previews for Messenger while locked. In Settings, open Notifications, Vellivex and Show Previews. Choose When Unlocked or Never.")
        case .off:
            add("alerts", .checked, "Lock Screen previews", "Lock Screen alerts for Messenger are off or have not been requested.")
        case .hidden:
            add("alerts", .checked, "Lock Screen previews", "iOS limits previews for Messenger while locked.")
        case .unknown:
            add("alerts", .notChecked, "Lock Screen previews", "Check Show Previews in Messenger’s notification settings.")
        }
        switch route {
        case .connected(let kind, let dns):
            add("route", .information, "Current connection", kind.rawValue + ". iOS reports an available route. No connectivity test was sent.")
            add("dns", dns ? .information : .notChecked, "Name lookup (DNS)", dns ?
                "This route has a DNS server. Its identity, privacy and answers cannot be verified here." :
                "iOS reported no DNS server for this route. This can happen on restricted networks.")
            switch proxy {
            case .configured:
                add("proxy", .review, "Proxy for Messenger", "iOS lists a proxy or automatic proxy rule for Messenger’s server. Work and school networks may require one. Check the Wi-Fi details or ask the administrator if unexpected.")
                switch proxyFinding {
                case .match:
                    add("proxyHost", .review, "Proxy hostname matches an indicator", "An exact hostname appears in the local Echap list. Check the list date. Infrastructure can be shared or change owners. Verify this network with its administrator before using it for sensitive activity.")
                case .absent:
                    add("proxyHost", .information, "Proxy hostname", "No exact match in the local list for the reported hostnames. The list is incomplete and cannot assess what a proxy does.")
                case .invalid, .unavailable:
                    add("proxyHost", .notChecked, "Proxy hostname", "A signed list or an exact static hostname is missing. Automatic proxy scripts and numeric addresses are not tested.")
                }
            case .direct:
                add("proxy", .information, "Proxy for Messenger", "iOS lists a direct route for Messenger’s server. A VPN or network filter may still be present.")
            case .unknown:
                add("proxy", .notChecked, "Proxy for Messenger", "Review Configure Proxy in the current Wi-Fi network’s details.")
            }
        case .offline, .unknown:
            add("route", .notChecked, "Connection, DNS and proxy", route == .offline ?
                "iOS has no active route. Reconnect and scan again." : "Waiting for network details from iOS. If nothing appears, check the connection and scan again.")
        }
        if changed {
            add("change", .information, "Connection changed", "The reported route, DNS availability or proxy status changed while VGuard was open. This can happen when moving between networks.")
        }
        add("updates", .notChecked, "Available updates", "This iPhone runs iOS \(phone.system). Check Settings › General › Software Update for security fixes.")
        add("spyware", .notChecked, "Other apps and spyware", "iOS keeps other apps and system files private. Review unfamiliar apps and check Safety Check and App Privacy Report in Settings › Privacy & Security.")
        add("threats", .notChecked, "Apple threat notifications", "On a trusted device, type account.apple.com yourself and sign in to check for Apple threat notifications. Never follow instructions to install software from an unexpected alert.")
        add("forensics", .notChecked, "Private logs and other apps", "VGuard cannot inspect iOS logs, backups or other apps. If you suspect targeted surveillance, use another trusted device to seek specialist help before erasing evidence or changing settings.")
        add("privacy", .notChecked, "App activity", "In Settings › Privacy & Security › App Privacy Report, review Data & Sensor Access and App Network Activity. If enabled now, the report starts collecting from now on. Check a hostname here without opening it.")
        add("otherApps", .notChecked, "Other apps’ permissions", "Review camera, microphone, location and photo access by app in Settings › Privacy & Security. VGuard only reads Vellivex’s own permissions.")
        add("mobileData", .notChecked, "Mobile data by app", "Review per-app mobile data use in Settings › Mobile Service or Cellular. Turning off mobile data for an app leaves Wi-Fi access available. VGuard cannot block other apps’ traffic.")
        add("management", .notChecked, "VPN and management profiles", "Review Settings › General › VPN & Device Management. Check with the owner or administrator before changing any unfamiliar profile.")
        add("wifi", .notChecked, "Wi-Fi and router security", "In Settings › Wi-Fi, tap the info button beside the network. Review warnings, Configure DNS and Configure Proxy. This scan cannot verify access points, mobile towers or other devices.")
        return rows
    }
}
