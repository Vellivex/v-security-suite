// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import CoreLocation

// Create a manager only after a deliberate tap. The inactive/locked state,
// dismissal and timeout all detach the delegate and abandon the request.
@MainActor private final class VxPointCapture: NSObject, ObservableObject, @preconcurrency CLLocationManagerDelegate {
    @Published private(set) var fix: VxLocationFix?
    @Published private(set) var waiting = false
    @Published private(set) var note: String?
    private var manager: CLLocationManager?
    private var timeout: Task<Void,Never>?
    private var issued = false
    private var precise = false

    func reset() {
        timeout?.cancel()
        timeout = nil
        manager?.delegate = nil
        manager?.stopUpdatingLocation()
        manager = nil
        waiting = false
        issued = false
        fix = nil
        note = nil
    }
    private func refuse() {
        reset()
        note = "A fresh location is unavailable. Check location access or enter coordinates."
    }
    func request(precise: Bool) {
        reset()
        self.precise = precise
        let manager = CLLocationManager()
        self.manager = manager
        waiting = true
        manager.delegate = self
        timeout = Task { [weak self] in
            do { try await Task.sleep(nanoseconds:35_000_000_000) } catch { return }
            if self?.waiting == true { self?.refuse() }
        }
        if manager.authorizationStatus == .notDetermined { manager.requestWhenInUseAuthorization() }
        else { locationManagerDidChangeAuthorization(manager) }
    }
    private func authorized(_ manager: CLLocationManager) -> Bool {
        manager.authorizationStatus == .authorizedWhenInUse || manager.authorizationStatus == .authorizedAlways
    }
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        guard manager === self.manager, manager.authorizationStatus != .notDetermined else { return }
        guard authorized(manager), fix?.precise != true || manager.accuracyAuthorization == .fullAccuracy
        else { refuse(); return }
        guard waiting && !issued else { return }
        issued = true
        precise = precise && manager.accuracyAuthorization == .fullAccuracy
        manager.desiredAccuracy = precise ? kCLLocationAccuracyBest : kCLLocationAccuracyKilometer
        manager.requestLocation()
    }
    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        if manager === self.manager && waiting { refuse() }
    }
    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard manager === self.manager, waiting && issued else { return }
        guard let position = locations.last,
              let point = VxLocationPoint.fix(latitude:position.coordinate.latitude,longitude:position.coordinate.longitude,
                                              accuracy:position.horizontalAccuracy,precise:precise)
        else { refuse(); return }
        let stamp = position.timestamp.timeIntervalSince1970
        let uptime = ProcessInfo.processInfo.systemUptime - (Date().timeIntervalSince1970 - stamp)
        fix = VxLocationFix(point:point,precise:precise,timestamp:stamp,uptime:uptime)
        guard current() else { refuse(); return }
        waiting = false
        timeout?.cancel()
        timeout = nil
    }
    func current() -> Bool {
        guard let fix, let manager else { return false }
        return fix.usable(time:Date().timeIntervalSince1970,elapsed:ProcessInfo.processInfo.systemUptime,
                          permitted:authorized(manager),preciseGrant:manager.accuracyAuthorization == .fullAccuracy)
    }
}

@MainActor struct VxLocationComposer: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    let room: String
    let close: () -> Void
    @StateObject private var capture = VxPointCapture()
    @State private var recipient: VxPair?
    @State private var precise = false
    @State private var coordinates = ""
    @State private var visible = false
    @AppStorage(ProtectionReadPreference.key) private var protected = false
    @Environment(\.scenePhase) private var phase

    private var available: Bool {
        guard visible, phase == .active, !protected, protection.isUnlocked, !protection.captured,
              model.interactionsAvailable, model.chat?.verified == true, let recipient,
              recipient.room == room, model.selected?.id == room, recipient == model.chat?.pair
        else { return false }
        return true
    }
    private var point: VxLocationPoint? {
        if let fix = capture.fix { return capture.current() ? fix.point : nil }
        guard !capture.waiting, coordinates.utf8.count <= 96 else { return nil }
        let values = coordinates.split(separator:",",omittingEmptySubsequences:false)
        guard values.count == 2 else { return nil }
        let uri = values.map { $0.trimmingCharacters(in:.whitespaces) }.joined(separator:",")
        guard !uri.contains(";") else { return nil }
        return VxLocationPoint(uri:"geo:" + uri)
    }
    private func send(_ point: VxLocationPoint, to pair: VxPair) {
        let fix = capture.fix
        let outgoing = VxOutgoingPoint(point:point,recipient:pair,current:{
            available && recipient == pair && capture.fix == fix && self.point == point
        })
        Task {
            await model.perform {
                try await model.sendLocation(outgoing)
                close()
            }
            if model.chat?.pendingLine != nil { close() }
        }
    }
    var body: some View {
        ScrollView {
            if available, let recipient {
                VStack(alignment:.leading,spacing:16) {
                    Text("Share one location with").font(.headline)
                    Text(verbatim:recipient.peer).font(.body.monospaced())
                    Text("Only the point you review is sent. You can enter coordinates without granting location access.")
                        .font(.footnote).foregroundStyle(.secondary)
                    if capture.waiting {
                        ProgressView("Finding a recent location…")
                        Button("Cancel request") { capture.reset() }
                    } else if let fix = capture.fix {
                        Text(fix.precise ? "Precise location" : "Approximate location").font(.headline)
                        if !capture.current() { Text("This location is no longer current.") }
                        Button("Clear location") { capture.reset() }
                    } else {
                        Toggle("Use precise location if allowed",isOn:$precise)
                        Button("Find my location once",systemImage:"location") {
                            coordinates = ""
                            capture.request(precise:precise)
                        }
                        if let note = capture.note { Text(note).font(.footnote) }
                        Divider()
                        Text("Enter latitude, longitude").font(.headline)
                        ProtectedTextComposer(text:$coordinates,protection:protection,hardened:model.hardened,
                                              prompt:"Latitude, longitude")
                        if !coordinates.isEmpty && point == nil {
                            Text("Use decimal degrees separated by a comma.").font(.footnote)
                        }
                    }
                    if let point {
                        Divider()
                        Text(verbatim:point.label).font(.body.monospaced())
                        Button("Send this location") { send(point,to:recipient) }
                            .buttonStyle(VxPrimary()).disabled(!model.channelReady || model.delivering)
                    }
                    if let note = model.notice { Text(note).font(.footnote) }
                }.padding().privacySensitive().disabled(model.busy)
            }
        }
        .navigationTitle("Share a location").navigationBarTitleDisplayMode(.inline)
        .onAppear { recipient = model.chat?.pair; visible = true }
        .onDisappear { visible = false; coordinates = ""; recipient = nil; capture.reset() }
        .onChange(of:available) { _,ok in if !ok { capture.reset(); close() } }
    }
}
