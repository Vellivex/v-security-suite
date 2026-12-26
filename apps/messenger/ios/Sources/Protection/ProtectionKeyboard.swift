// SPDX-License-Identifier: AGPL-3.0-only
import SwiftUI

/// Direct binding keeps shuffled input out of a system text field. Only
/// non-sensitive layout choices persist. Fixed layout is temporary.
struct ShuffledKeyboard: View {
    typealias Layout = ProtectionTypingLayout
    @Binding var text: String
    let canPersonalize: Bool
    var secret = false
    @State private var layout = Layout()
    @AppStorage("vellivex.keys.language") private var language = Layout.Language.english
    @AppStorage("vellivex.keys.timing") private var timing = Layout.Timing.each
    @AppStorage("vellivex.keys.theme") private var theme = Layout.Theme.dark

    private var ink: Color { theme == .light ? .black : .white }
    private var panel: Color { theme == .light ? .white : ProtectionStyle.panel }

    var body: some View {
        VStack(spacing: 4) {
            HStack(spacing: 10) {
                Button { layout.toggleConcealment() } label: {
                    Label(layout.concealed ? "Show keys" : "Hide keys", systemImage: layout.concealed ? "eye" : "eye.slash")
                }
                Spacer(minLength: 0)
                Button { layout.shuffle() } label: {
                    Label(layout.shuffled ? "Shuffle" : "Fixed", systemImage: "shuffle")
                }
                .disabled(!layout.shuffled)
                Menu {
                    Picker("Language", selection: $language) {
                        ForEach(Layout.Language.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }
                    if !secret {
                        Picker("Shuffle", selection: $timing) {
                            ForEach(Layout.Timing.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                        }
                    }
                    Picker("Theme", selection: $theme) {
                        ForEach(Layout.Theme.allCases, id: \.self) { Text($0.rawValue).tag($0) }
                    }
                    if !secret {
                        Button(layout.shuffled ? "Use fixed keys this time" : "Use shuffled keys") {
                            layout.toggleShuffle()
                        }
                    }
                } label: {
                    Image(systemName: "slider.horizontal.3").frame(width: 36, height: 36)
                }
                .disabled(!canPersonalize).accessibilityLabel("Keyboard settings")
            }
            .font(.footnote.weight(.medium)).lineLimit(1).minimumScaleFactor(0.7)
            if !layout.concealed {
                let rows = layout.rows
                ForEach(rows.indices, id: \.self) { row in
                    HStack(spacing: 3) {
                        ForEach(rows[row].indices, id: \.self) { column in
                            let key = rows[row][column]
                            Button {
                                text.append(key)
                                layout.committed()
                            } label: {
                                Text(verbatim: key).lineLimit(1).minimumScaleFactor(0.55)
                                    .frame(maxWidth: .infinity, minHeight: 42)
                                    .background(panel, in: RoundedRectangle(cornerRadius: 7))
                            }
                        }
                    }
                }
                controls
            }
        }
        .buttonStyle(.plain).foregroundStyle(ink).padding(5)
        .background(theme == .black ? Color.black : (theme == .light ? Color(.systemGray4) : ProtectionStyle.ink),
                    in: RoundedRectangle(cornerRadius: 15))
        .privacySensitive()
        .onChange(of: language, initial: true) { _, value in layout.select(value) }
        .onChange(of: timing, initial: true) { _, value in layout.select(secret ? .each : value) }
        .onChange(of: canPersonalize) { _, allowed in
            if !allowed && !layout.shuffled { layout.toggleShuffle() }
        }
        .onChange(of: text.isEmpty) { _, empty in if empty { layout.sent() } }
        .onAppear { layout.opened() }
    }

    private var controls: some View {
        HStack(spacing: 2) {
            Button(layout.page == .letters ? "123" : "ABC") {
                layout.show(layout.page == .letters ? .numbers : .letters)
            }
            .frame(minWidth: 36)
            if layout.page == .letters {
                Button { layout.shift() } label: {
                    Image(systemName: layout.upper ? "shift.fill" : "shift").frame(width: 34, height: 44)
                }.accessibilityLabel("Shift")
            } else {
                Button(layout.page == .numbers ? "#+=" : "123") {
                    layout.show(layout.page == .numbers ? .symbols : .numbers)
                }.frame(minWidth: 36)
            }
            Button { layout.show(.emoji) } label: {
                Image(systemName: "face.smiling").frame(width: 32, height: 44)
            }.accessibilityLabel("Emoji")
            Button { text.append(" "); layout.committed() } label: {
                Text("Space").lineLimit(1).minimumScaleFactor(0.55)
                    .frame(maxWidth: .infinity, minHeight: 40)
                    .background(panel, in: RoundedRectangle(cornerRadius: 7))
            }
            Button {
                if !text.isEmpty { text.removeLast() }
            } label: { Image(systemName: "delete.left").frame(width: 36, height: 44) }
                .accessibilityLabel("Delete character")
            Button { text.append("\n"); layout.committed() } label: {
                Image(systemName: "return").frame(width: 34, height: 44)
            }.accessibilityLabel("New line")
        }
        .font(.system(size: 16, weight: .medium))
    }
}

private enum PrivateChatTypingKey: EnvironmentKey {
    static let defaultValue = false
}

extension EnvironmentValues {
    var privateChatTyping: Bool {
        get { self[PrivateChatTypingKey.self] }
        set { self[PrivateChatTypingKey.self] = newValue }
    }
}

@MainActor
struct ProtectedTextComposer: View {
    @Binding var text: String
    @ObservedObject var protection: DeviceProtection
    let hardened: Bool
    let prompt: String
    var scope: ProtectionTypingScope? = nil
    var visit: Binding<Bool>? = nil
    @Environment(\.privateChatTyping) private var inherited
    @State private var hidden = false
    @State private var wasPrivate = false
    @State private var confirmStandard = false
    @State private var change: ProtectionChange?

    private var saved: Bool {
        guard let scope else { return protection.shuffledTextEnabled }
        return protection.protectedTyping(in:scope)
    }
    private var usePrivate: Bool { saved || inherited || visit?.wrappedValue == true }

    @ViewBuilder private var shield: some View {
        if let scope, let visit, protection.isEnabled,
           usePrivate || (hardened && protection.canEnableCover) {
            Menu {
                if protection.shuffledTextEnabled {
                    Text("Shuffled typing is on for all chats. Change it in Device privacy.")
                } else {
                    if !usePrivate {
                        Button("Type privately until I leave") {
                            guard protection.isUnlocked, protection.isEnabled, !protection.busy,
                                  hardened, protection.canEnableCover else { return }
                            visit.wrappedValue = true
                        }
                    }
                    if let action = protection.typingChange(for:scope,enabled:!saved) {
                        Button(saved ? "Restore iPhone keyboard" : "Always type privately here") {
                            change = action
                        }
                    } else if !saved && hardened && protection.canEnableCover {
                        Text("To protect more chats, turn on shuffled typing for all chats.")
                    }
                    if !saved && visit.wrappedValue {
                        Button("Restore iPhone keyboard") { confirmStandard = true }
                    }
                }
            } label: {
                Image(systemName:usePrivate ? "checkmark.shield.fill" : "shield")
                    .frame(width:36,height:44)
            }
            .accessibilityLabel(usePrivate ? "Private keyboard on" : "Private keyboard")
            .disabled(protection.busy)
        }
    }

    var body: some View {
        VStack(spacing:6) {
            if protection.isUnlocked {
                // Never mount a standard text input with a private draft, even
                // for the update immediately following a confirmed switch.
                if usePrivate || wasPrivate {
                    HStack {
                        shield
                        ScrollView {
                            Text(verbatim:text.isEmpty ? prompt : (hidden ? "Draft hidden" : text))
                                .frame(maxWidth:.infinity,alignment:.leading)
                                .foregroundStyle(text.isEmpty ? Color.secondary : .primary)
                                .textSelection(.disabled)
                                .privacySensitive()
                        }
                        .defaultScrollAnchor(.bottom).frame(minHeight:40,maxHeight:96)
                        Button { hidden.toggle() } label: {
                            Image(systemName:hidden ? "eye" : "eye.slash").frame(width:36,height:44)
                        }
                        .accessibilityLabel(hidden ? "Show draft" : "Hide draft")
                    }
                    ShuffledKeyboard(text:$text,canPersonalize:hardened && protection.canEnableCover)
                        .disabled(!usePrivate)
                } else {
                    HStack(spacing:2) {
                        shield
                        ProtectionDraftField(text:$text,prompt:prompt,protection:protection)
                            .frame(minWidth:48,maxWidth:.infinity,minHeight:40)
                            .overlay(alignment:.topLeading) {
                                if text.isEmpty {
                                    Text(verbatim:prompt).lineLimit(1).foregroundStyle(.secondary)
                                        .padding(8).allowsHitTesting(false).accessibilityHidden(true)
                                }
                            }
                            .background(.quaternary,in:RoundedRectangle(cornerRadius:10))
                            .privacySensitive()
                    }
                }
            }
        }
        .onChange(of:usePrivate,initial:true) { _,on in
            if on { ProtectionClipboard.clearOwned() }
            if wasPrivate && !on { text = ""; hidden = false }
            wasPrivate = on
        }
        .onChange(of:saved) { _,on in
            if on { visit?.wrappedValue = false }
        }
        .sheet(item:$change) { action in
            ProtectionEditor(protection:protection,change:action,replace:nil)
        }
        .confirmationDialog("Restore the iPhone keyboard and clear the private draft?",
                            isPresented:$confirmStandard,titleVisibility:.visible) {
            Button("Clear draft and switch",role:.destructive) {
                guard !saved, visit?.wrappedValue == true else { return }
                text = ""
                visit?.wrappedValue = false
            }
            Button("Cancel",role:.cancel) {}
        }
    }
}
