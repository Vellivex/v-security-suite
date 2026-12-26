// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

/// An optional local preview. Applying it updates the composer only. The
/// original sender action and contact verification are still required.
@MainActor struct VxShareReview: View {
    @ObservedObject var model: VxMessenger
    @ObservedObject var protection: DeviceProtection
    @Binding var text: String
    let room: String
    @Environment(\.scenePhase) private var phase
    @AppStorage(ProtectionReadPreference.key) private var hidden = false
    @State private var open: UUID?

    private var available: Bool {
        !hidden && !model.maximumRequested && phase == .active && protection.isUnlocked && !protection.captured &&
            model.interactionsAvailable && model.channelReady && model.selected?.id == room &&
            !model.delivering && !model.busy && VxScheduledText.valid(text)
    }
    private func changes(for revision: UUID) -> String? {
        guard available, let row = model.textDraft(room), row.id == revision,
              row.target.session == model.inboxSession, row.target.pair == model.chat?.pair, row.text == text,
              let value = ShareCarefully.suggestion(text), value != text, VxScheduledText.valid(value)
        else { return nil }
        return value
    }
    var body: some View {
        if available, let warning = ShareCarefully.notice(text) {
            HStack {
                Label(warning,systemImage:"exclamationmark.shield")
                    .font(.caption).foregroundStyle(.orange)
                if let revision = model.textDraft(room)?.id, changes(for:revision) != nil {
                    Button("Preview changes") { open = revision }.font(.caption)
                }
            }
            .privacySensitive()
            .sheet(isPresented:Binding(get:{ open != nil },set:{ if !$0 { open = nil } })) {
                NavigationStack {
                    ScrollView {
                        if let revision = open, let value = changes(for:revision) {
                            VStack(alignment:.leading,spacing:18) {
                                ProtectedMessageText(text:value)
                                Text("Check the wording and links. This only replaces your draft.").font(.footnote)
                                Button("Use reviewed text") {
                                    guard changes(for:revision) == value else { open = nil; return }
                                    open = nil
                                    text = value
                                }.buttonStyle(VxPrimary())
                            }.padding().privacySensitive()
                        } else {
                            Text("The draft changed or is unavailable.").padding()
                        }
                    }
                    .navigationTitle("Review changes")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar { Button("Cancel") { open = nil } }
                }
            }
        }
    }
}
