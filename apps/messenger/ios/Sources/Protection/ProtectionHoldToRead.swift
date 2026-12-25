// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI
import UIKit

enum ProtectionReadPreference {
    static let key = "vellivex.hold-to-read.v1"

    static func visible(held: Bool, focusedKey: Bool, foreground: Bool, captured: Bool) -> Bool {
        foreground && !captured && (held || focusedKey)
    }
}

/// The concealed branch never creates a Text or accessibility element for the
/// message body. Losing the touch, keyboard focus or foreground hides it.
@MainActor
struct ProtectedMessageText: View {
    let text: String
    @AppStorage(ProtectionReadPreference.key) private var protect = false
    @Environment(\.scenePhase) private var scene
    @GestureState private var held = false
    @FocusState private var focused: Bool
    @State private var keyDown = false

    init(text: String) { self.text = text }

    var body: some View {
        if !protect {
            Text(verbatim: text)
        } else {
            VStack {
                if ProtectionReadPreference.visible(held: held, focusedKey: focused && keyDown,
                    foreground: scene == .active, captured: UIScreen.main.isCaptured) {
                    Text(verbatim: text)
                } else {
                    Label("Hold to read", systemImage: "hand.tap")
                        .accessibilityHint("Hold this message or hold Return while it has focus. Release to hide.")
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
