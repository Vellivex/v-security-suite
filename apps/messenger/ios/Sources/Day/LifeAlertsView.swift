// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct LifeAlertsView: View {
    @ObservedObject var model: VxMessenger
    @Environment(\.scenePhase) private var scene
    @State private var job: UUID?
    @State private var reading = false
    @State private var stories: [LifeStory] = []
    @State private var unavailable: [LifePublisher] = []
    @State private var checked: Date?
    @State private var periodic = false

    private var owner: UUID? {
        guard scene == .active, !model.maximumRequested, !model.lockedOut,
              model.ready, model.entitlementCurrent, !UIScreen.main.isCaptured else { return nil }
        return model.voiceAccount
    }

    var body: some View {
        List {
            if owner != nil {
                Section {
                    Text("Check GOV.UK Emergency Alerts, the Ministry of Defence and UN News for reports from the past seven days.")
                    Text("The publishers can see the time and your connection’s IP address. Requests exclude chats, account details and device location.")
                        .font(.footnote).foregroundStyle(.secondary)
                    Button("Check sources now",systemImage:"arrow.clockwise") { job = UUID() }.disabled(reading)
                    Toggle("Check hourly while this page stays open",isOn:$periodic)
                        .onChange(of:periodic) { _, enabled in
                            if enabled { job = UUID() }
                            else { job = nil; reading = false }
                        }
                    if reading { ProgressView("Checking sources…") }
                    if let checked {
                        Text("Last check \(checked.formatted(date:.abbreviated,time:.shortened))").font(.caption)
                    }
                } footer: {
                    Text("Checks can be incomplete or late. Keep official emergency channels enabled. Topic labels may cover policy or history and cannot establish an attack or your risk.")
                }
                if !unavailable.isEmpty {
                    Section("Couldn’t check") {
                        ForEach(unavailable) { Text($0.rawValue).foregroundStyle(.orange) }
                    }
                }
                if checked != nil && stories.isEmpty && unavailable.count < LifePublisher.allCases.count {
                    Text("No matching reports in the feeds retrieved.")
                }
                if !stories.isEmpty {
                    Section {
                        ForEach(stories) { story in
                            VStack(alignment:.leading,spacing:6) {
                                Text(story.topic.rawValue).font(.caption.bold()).foregroundStyle(Brand.ice)
                                Text(verbatim:story.title).font(.headline)
                                Text(story.publisher.rawValue + " · " + story.date.formatted(date:.abbreviated,time:.shortened))
                                    .font(.footnote).foregroundStyle(.secondary)
                                Link("Open source in browser",destination:story.url)
                            }.padding(.vertical,4)
                        }
                    } footer: { Text("Read the source for updates and corrections. Links open outside Messenger.") }
                }
                Text("Contains public sector information licensed under the Open Government Licence v3.0.")
                    .font(.footnote).foregroundStyle(.secondary)
            } else {
                Text("World Alerts needs an active Hardened pass and an unlocked online session.")
            }
        }
        .navigationTitle("World Alerts")
        .onChange(of:owner) { _, _ in clear() }
        .onDisappear { clear() }
        .task(id:job) { @MainActor in
            guard let run = job, let account = owner else { return }
            let current: @MainActor () -> Bool = { !Task.isCancelled && job == run && owner == account }
            while current() {
                reading = true
                var updates = [LifeStory](), failures = [LifePublisher]()
                for publisher in LifePublisher.allCases {
                    guard current() else { return }
                    do { updates += try await LifeWorld.fetch(publisher,consent:true,authorised:current) }
                    catch { failures.append(publisher) }
                }
                guard current() else { return }
                stories = updates.sorted { $0.date > $1.date }
                unavailable = failures
                checked = Date()
                reading = false
                guard periodic else { return }
                do { try await Task.sleep(for:.seconds(3600)) }
                catch { return }
            }
        }
    }

    private func clear() {
        job = nil
        periodic = false
        reading = false
        stories = []
        unavailable = []
        checked = nil
    }
}
