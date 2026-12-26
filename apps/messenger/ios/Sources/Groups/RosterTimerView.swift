// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

@MainActor struct VxRosterTimerView: View {
    @Binding var timer: Int64
    @Environment(\.dismiss) private var dismiss
    @State private var amount = ""
    @State private var unit = VxRosterCompose.Unit.seconds

    private var choice: Int64? { VxRosterCompose.duration(amount,unit:unit) }
    var body: some View {
        NavigationStack {
            Form {
                Section("New group messages") {
                    TextField("Amount",text:$amount).keyboardType(.numberPad)
                    Picker("Unit",selection:$unit) {
                        ForEach(VxRosterCompose.Unit.allCases,id:\.self) { option in
                            Text(option.name).tag(option)
                        }
                    }.pickerStyle(.segmented)
                    if let choice { Text("Disappears after " + VxRosterCompose.label(choice)) }
                    Text("Choose 5 seconds to 28 days. The timer starts when you send. Other members may save a copy.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Message timer").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement:.cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement:.confirmationAction) {
                    Button("Set timer") { if let choice { timer = choice; dismiss() } }.disabled(choice == nil)
                }
            }
        }
    }
}
