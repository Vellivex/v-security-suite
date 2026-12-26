// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UserNotifications

enum LifeReminderCenter {
    static func request(_ alarm: LifeAlarm,now: Date) throws -> UNNotificationRequest {
        guard alarm.id.hasPrefix(LifeAlarm.prefix), alarm.date.timeIntervalSince(now) >= 5 else { throw DayProblem.stale }
        let content = UNMutableNotificationContent()
        content.title = "Vellivex"
        content.body = "Open Messenger to check My day."
        content.interruptionLevel = .passive
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval:alarm.date.timeIntervalSince(now),repeats:false)
        return UNNotificationRequest(identifier:alarm.id,content:content,trigger:trigger)
    }

    static func cancel(_ ids: [String]) {
        let scoped = ids.filter { $0.hasPrefix(LifeAlarm.prefix) }
        guard !scoped.isEmpty else { return }
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers:scoped)
        center.removeDeliveredNotifications(withIdentifiers:scoped)
    }
}

@MainActor struct LifeAlarmView: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var library: DayLibrary
    @Environment(\.scenePhase) private var scene
    @Environment(\.dismiss) private var dismiss
    @State private var account: UUID?
    @State private var status: UNAuthorizationStatus?
    @State private var pending = Set<String>()
    @State private var notice: String?
    @State private var busy = false
    @State private var selected: LifeAlarm?

    private var owner: UUID? {
        guard !model.lockedOut, !model.maximumRequested, scene == .active,
              !UIScreen.main.isCaptured, !model.calls.visible, !model.conference.busy else { return nil }
        return model.voiceAccount
    }
    private var permitted: Bool { status == .authorized || status == .provisional || status == .ephemeral }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Text("Choose a one-time reminder. The alert says “Open Messenger to check My day.” iOS will know the time. The title and content of your entry stay in Life.")
                    Text("Notifications can be late or suppressed. Editing an entry, App Lock and sign-out can clear reminders. Repeating entries need a new choice each time.")
                        .font(.footnote).foregroundStyle(.secondary)
                    if let notice { Text(notice).foregroundStyle(.orange) }
                    if busy { ProgressView() }
                    if status == .notDetermined {
                        Button("Allow local reminders",systemImage:"bell") { permission() }
                    } else if status == .denied {
                        Text("Allow notifications in iPhone Settings to schedule a reminder.")
                    }
                }
                if account != nil && account == owner {
                    let entries = LifeAlarm.upcoming(library.book,now:Date())
                    Section("Upcoming") {
                        if entries.isEmpty {
                            Text("Save a future reminder, appointment, birthday, meal, countdown, bill, follow-up or invoice first.")
                        }
                        ForEach(entries) { alarm in
                            VStack(alignment:.leading,spacing:6) {
                                ProtectedMessageText(text:alarm.label)
                                Text(alarm.kind + " · " + alarm.date.formatted(date:.abbreviated,time:.shortened))
                                    .font(.footnote).foregroundStyle(.secondary)
                                if pending.contains(alarm.id) {
                                    Button("Cancel reminder",role:.destructive) { cancel([alarm.id]) }
                                } else {
                                    Button("Remind me once") { selected = alarm }.disabled(!permitted || busy)
                                }
                            }.buttonStyle(.bordered)
                        }
                    }
                    if !pending.isEmpty {
                        Button("Cancel all Life reminders",role:.destructive) { cancel(Array(pending)) }
                    }
                }
            }
            .navigationTitle("Local reminders").navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
            .privacySensitive()
            .alert("Schedule this reminder?",isPresented:Binding(get:{ selected != nil },
                   set:{ if !$0 { selected = nil } }),presenting:selected) { alarm in
                Button("Schedule once") { schedule(alarm) }
                Button("Cancel",role:.cancel) {}
            } message: { alarm in
                Text("You may see a generic Vellivex notification on this iPhone at " +
                     alarm.date.formatted(date:.abbreviated,time:.shortened) + ".")
            }
        }
        .task(id:owner) {
            if account == nil { account = owner }
            guard account != nil, owner == account else { selected = nil; return }
            await reload()
        }
        .onDisappear { account = nil; selected = nil }
    }

    private func reload() async {
        let center = UNUserNotificationCenter.current()
        let settings = await center.notificationSettings()
        let requests = await center.pendingNotificationRequests()
        guard !Task.isCancelled, account != nil, account == owner else { return }
        status = settings.authorizationStatus
        pending = Set(requests.map(\.identifier).filter { $0.hasPrefix(LifeAlarm.prefix) })
    }

    private func permission() {
        guard owner != nil, owner == account, !busy, status == .notDetermined else { return }
        busy = true
        Task { @MainActor in
            defer { busy = false }
            do { _ = try await UNUserNotificationCenter.current().requestAuthorization(options:[.alert]) }
            catch { notice = "Couldn’t request permission. Check Notification Settings." }
            await reload()
        }
    }

    private func current(_ alarm: LifeAlarm) -> Bool {
        guard account != nil, owner == account, let latest = try? DayArchive.decode(model.readDay()) else { return false }
        return LifeAlarm.upcoming(latest,now:Date()).contains(alarm)
    }

    private func schedule(_ alarm: LifeAlarm) {
        guard permitted, !busy, current(alarm) else { notice = DayProblem.stale.localizedDescription; return }
        busy = true
        Task { @MainActor in
            defer { busy = false }
            do {
                let center = UNUserNotificationCenter.current()
                let count = await center.pendingNotificationRequests().count
                guard count < 48 else { notice = "Cancel an existing reminder to make room."; return }
                guard current(alarm) else { throw DayProblem.stale }
                let request = try LifeReminderCenter.request(alarm,now:Date())
                try await center.add(request)
                guard current(alarm) else {
                    LifeReminderCenter.cancel([alarm.id])
                    throw DayProblem.stale
                }
                notice = nil
                await reload()
            } catch { notice = "Couldn’t schedule this reminder. Check its date and notification permission." }
        }
    }

    private func cancel(_ ids: [String]) {
        LifeReminderCenter.cancel(ids)
        pending.subtract(ids)
        notice = nil
    }
}
