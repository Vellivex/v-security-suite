// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

/// The decoy receives only a relock action. Its notes are fixed in the app,
/// with no account, message store, network session or edit/persistence path.
struct ProtectionDecoyInbox: View {
    let relock: () -> Void

    private struct Note: Identifiable {
        let title: String
        let lines: [String]
        var id: String { title }
    }

    private static let notes = [
        Note(title: "Shopping", lines: ["Bread and coffee", "Pasta, tomatoes and basil", "Washing up liquid"]),
        Note(title: "Weekend", lines: ["Return library books", "Collect the bike", "Walk by the river"]),
        Note(title: "Garden", lines: ["Water the herbs", "Pick up some compost"])
    ]

    var body: some View {
        NavigationStack {
            List {
                Section("Saved notes") {
                    ForEach(Self.notes) { note in
                        DisclosureGroup {
                            ForEach(note.lines, id: \.self) { line in
                                Label(line, systemImage: "circle").padding(.vertical, 4)
                            }
                        } label: {
                            Label(note.title, systemImage: "note.text").padding(.vertical, 8)
                        }
                    }
                }
            }
            .navigationTitle("Messages")
            .toolbar {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("Lock", systemImage: "lock.fill", action: relock)
                }
            }
        }
        .privacySensitive()
    }
}
