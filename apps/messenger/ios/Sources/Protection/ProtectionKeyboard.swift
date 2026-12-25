// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

/// Direct binding keeps shuffled input out of a system text field.
struct ShuffledKeyboard: View {
    @Binding var text: String
    @State private var numbers = false
    @State private var upper = false
    @State private var keys = ProtectionKeyLayout.letters.shuffled()

    var body: some View {
        VStack(spacing: 6) {
            ForEach(0..<3, id: \.self) { row in
                HStack(spacing: 3) {
                    ForEach((row * 9)..<min(keys.count, (row + 1) * 9), id: \.self) { index in
                        let character = String(keys[index])
                        let label = upper ? character.uppercased() : character
                        Button {
                            text.append(label)
                            upper = false
                            shuffle()
                        } label: { Text(label).frame(maxWidth: .infinity, minHeight: 43) }
                            .background(ProtectionStyle.panel, in: RoundedRectangle(cornerRadius: 7))
                    }
                }
            }
            HStack(spacing: 6) {
                Button(numbers ? "ABC" : "123") { numbers.toggle(); upper = false; shuffle() }
                if !numbers {
                    Button { upper.toggle() } label: { Image(systemName: upper ? "shift.fill" : "shift") }
                        .accessibilityLabel("Shift")
                }
                Button { shuffle() } label: { Image(systemName: "shuffle") }.accessibilityLabel("Shuffle keys")
                Button { text.append(" "); shuffle() } label: { Text("Space").frame(maxWidth: .infinity) }
                Button { if !text.isEmpty { text.removeLast() }; shuffle() } label: { Image(systemName: "delete.left") }
                    .accessibilityLabel("Delete character")
                Button { text.append("\n"); shuffle() } label: { Image(systemName: "return") }
                    .accessibilityLabel("New line")
            }
            .frame(minHeight: 44).buttonStyle(.bordered)
        }
        .buttonStyle(.plain).foregroundStyle(.white).padding(5)
        .background(ProtectionStyle.ink, in: RoundedRectangle(cornerRadius: 15))
        .privacySensitive()
    }

    private func shuffle() {
        keys = ProtectionKeyLayout.shuffle(numbers ? ProtectionKeyLayout.symbols : ProtectionKeyLayout.letters, after: keys)
    }
}

@MainActor
struct ProtectedTextComposer: View {
    @Binding var text: String
    @ObservedObject var protection: DeviceProtection
    let hardened: Bool
    let prompt: String

    var body: some View {
        if protection.isUnlocked {
            if hardened && protection.shuffledTextEnabled {
                VStack(spacing: 8) {
                    ScrollView {
                        Text(text.isEmpty ? prompt : text)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .foregroundStyle(text.isEmpty ? Color.secondary : .primary)
                            .privacySensitive()
                    }
                    .defaultScrollAnchor(.bottom).frame(minHeight: 40, maxHeight: 96)
                    ShuffledKeyboard(text: $text)
                }
            } else {
                TextField(prompt, text: $text, axis: .vertical)
                    .lineLimit(1...5).autocorrectionDisabled().textInputAutocapitalization(.never)
                    .privacySensitive()
            }
        }
    }
}
