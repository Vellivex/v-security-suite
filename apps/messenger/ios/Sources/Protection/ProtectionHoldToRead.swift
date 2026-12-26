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
    @State private var keyed = false
    @State private var readerWindow = UUID()

    init(text: String, maximum: Bool = false) {
        self.text = text
        self.maximum = maximum
    }

    var body: some View {
        if !ProtectionReadPreference.required(standard:protect,maximum:maximum) {
            Text(verbatim:text)
        } else {
            ZStack(alignment:.leading) {
                if ProtectionReadSession.canBegin(active:scene == .active,keyWindow:keyed,
                                                   captured:UIScreen.main.isCaptured) {
                    ActiveHoldSurface(value:text)
                        .id(ProtectionReadIdentity(text,maximum:maximum))
                } else {
                    HoldPrompt().frame(minHeight:44)
                }
            }
            .background(ProtectionReadWindow(keyed:$keyed).id(readerWindow).allowsHitTesting(false).accessibilityHidden(true))
            .onDisappear { keyed = false; readerWindow = UUID() }
            .textSelection(.disabled)
            .privacySensitive()
            .transaction { $0.animation = nil; $0.disablesAnimations = true }
        }
    }
}

private struct HoldPrompt: View {
    var body: some View {
        Label("Hold to read", systemImage:"hand.tap")
            .accessibilityElement(children:.ignore)
            .accessibilityLabel("Hold to read")
            .accessibilityHint("Hold this message or hold Return or Space. Slide up or use arrow keys to read more. Release to hide.")
    }
}

@MainActor
private struct ActiveHoldSurface: View {
    let value: String
    @GestureState private var press: ProtectionReadSession? = nil
    @FocusState private var focused: Bool
    @State private var keyDown = false
    @State private var keyOffset: CGFloat = 0
    @State private var height: CGFloat = 0
    private var limit: CGFloat { max(0,height - ProtectionReadSession.viewport) }

    var body: some View {
        VStack(alignment:.leading,spacing:4) {
            if let visible = ProtectionReadPreference.revealedText(value,held:press?.ended == false,
                focused:focused,keyDown:keyDown,foreground:true,captured:UIScreen.main.isCaptured) {
                Text(limit > 0 ? "Slide up to read more · Release to hide" : "Release to hide")
                    .font(.caption).foregroundStyle(.secondary)
                Text(verbatim:visible)
                    .fixedSize(horizontal:false,vertical:true)
                    .background(GeometryReader { reader in
                        Color.clear.onChange(of:reader.size.height,initial:true) { _,new in height = new }
                    })
                    .offset(y:-(press?.offset(height:height) ?? min(keyOffset,limit)))
                    .frame(maxHeight:ProtectionReadSession.viewport,alignment:.topLeading)
                    .clipped()
            } else {
                HoldPrompt()
            }
        }
        .frame(minHeight:44)
        .contentShape(Rectangle())
        .highPriorityGesture(hold)
        .focusable()
        .focused($focused)
        .onKeyPress(keys:[.return,.space],phases:.all) { key in
            if key.phase == .down { keyDown = true; keyOffset = 0 }
            if key.phase == .up { keyDown = false; keyOffset = 0 }
            return .handled
        }
        .onKeyPress(keys:[.upArrow,.downArrow],phases:[.down,.repeat]) { key in
            guard focused, keyDown else { return .ignored }
            keyOffset = min(limit,max(0,keyOffset + (key.key == .upArrow ? -48 : 48)))
            return .handled
        }
        .onChange(of:focused) { _,active in if !active { keyDown = false; keyOffset = 0 } }
        .onDisappear { keyDown = false; keyOffset = 0 }
    }

    private var hold: some Gesture {
        LongPressGesture(minimumDuration:0.28,maximumDistance:12)
            .sequenced(before:DragGesture(minimumDistance:0,coordinateSpace:.global))
            .updating($press) { value,current,_ in
                guard case .second(true,let drag) = value else { current = nil; return }
                var state = current ?? ProtectionReadSession()
                if let drag {
                    state.move(x:drag.translation.width,y:drag.translation.height,start:drag.startLocation.y)
                }
                current = state
            }
    }
}

/// A second window can take focus while the scene remains active.
/// Bind only to the actual window containing this message.
@MainActor
private struct ProtectionReadWindow: UIViewRepresentable {
    @Binding var keyed: Bool

    final class Probe: UIView {
        var report: ((Bool) -> Void)?
        override func didMoveToWindow() {
            super.didMoveToWindow()
            let center = NotificationCenter.default
            center.removeObserver(self)
            if let window {
                center.addObserver(self,selector:#selector(gained),name:UIWindow.didBecomeKeyNotification,object:window)
                center.addObserver(self,selector:#selector(gained),name:UIWindow.didBecomeVisibleNotification,object:window)
                center.addObserver(self,selector:#selector(lost),name:UIWindow.didResignKeyNotification,object:window)
                center.addObserver(self,selector:#selector(lost),name:UIWindow.didBecomeHiddenNotification,object:window)
            }
            DispatchQueue.main.async { [weak self] in self?.gained() }
        }
        @objc private func gained() { report?(window?.isKeyWindow == true && window?.isHidden == false) }
        @objc private func lost() { report?(false) }
    }
    func makeUIView(context: Context) -> Probe {
        let probe = Probe()
        probe.isUserInteractionEnabled = false
        probe.report = { value in if keyed != value { keyed = value } }
        return probe
    }
    func updateUIView(_ uiView: Probe,context: Context) {}
    static func dismantleUIView(_ uiView: Probe,coordinator: ()) {
        NotificationCenter.default.removeObserver(uiView)
        uiView.report = nil
    }
}
