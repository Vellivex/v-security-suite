// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

enum ProtectionReadPreference {
    static let key = "vellivex.hold-to-read.v1"

    // Maximum is a temporary override. Never store it as the standard choice.
    static func required(standard: Bool, maximum: Bool) -> Bool {
        maximum || standard
    }

    static func visible(held: Bool, focusedKey: Bool, foreground: Bool, captured: Bool) -> Bool {
        foreground && !captured && (held || focusedKey)
    }

    static func revealedText(_ text: String, held: Bool, focused: Bool, keyDown: Bool,
                             foreground: Bool, captured: Bool) -> String? {
        visible(held: held, focusedKey: focused && keyDown, foreground: foreground, captured: captured) ? text : nil
    }
}

/// The concealed branch never creates a Text or accessibility element for the
/// message body. Losing the touch, keyboard focus or foreground hides it.
@MainActor
struct ProtectedMessageText: View {
    let text: String
    let maximum: Bool
    @AppStorage(ProtectionReadPreference.key) private var protect = false
    @Environment(\.scenePhase) private var scene
    @GestureState private var held = false
    @FocusState private var focused: Bool
    @State private var keyDown = false

    init(text: String, maximum: Bool = false) {
        self.text = text
        self.maximum = maximum
    }

    var body: some View {
        if !ProtectionReadPreference.required(standard: protect, maximum: maximum) {
            Text(verbatim: text)
        } else {
            VStack {
                if let revealed = ProtectionReadPreference.revealedText(text, held: held, focused: focused,
                    keyDown: keyDown, foreground: scene == .active, captured: UIScreen.main.isCaptured) {
                    Text(verbatim: revealed)
                } else {
                    Label("Hold to read", systemImage: "hand.tap")
                        .accessibilityElement(children: .ignore)
                        .accessibilityLabel("Hold to read")
                        .accessibilityHint("Hold this message or hold Return or Space while focused. Release to hide.")
                }
            }
            .frame(minHeight: 44)
            .contentShape(Rectangle())
            .simultaneousGesture(hold)
            .focusable()
            .focused($focused)
            .onKeyPress(keys: [.return, .space], phases: .all) { key in
                if key.phase == .down { keyDown = true }
                if key.phase == .up { keyDown = false }
                return .handled
            }
            .onChange(of: focused) { _, value in if !value { keyDown = false } }
            .onChange(of: scene) { _, _ in keyDown = false }
            .onChange(of: maximum) { _, _ in keyDown = false }
            .onChange(of: text) { _, _ in keyDown = false }
            .onDisappear { keyDown = false }
            .textSelection(.disabled)
            .privacySensitive()
            .transaction { $0.animation = nil }
        }
    }

    private var hold: some Gesture {
        LongPressGesture(minimumDuration: 0.28, maximumDistance: 12)
            .sequenced(before: DragGesture(minimumDistance: 0))
            .updating($held) { value, pressed, _ in
                if case .second(true, let drag) = value {
                    pressed = drag.map { abs($0.translation.width) < 32 && abs($0.translation.height) < 32 } ?? true
                } else {
                    pressed = false
                }
            }
    }
}
