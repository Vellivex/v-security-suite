// SPDX-License-Identifier: AGPL-3.0-only
import UIKit
import SwiftUI

/// UIKit dispatches keyboard shortcuts as well as the selection menu
/// through these responders. Never send an unprotected cut to UIKit.
@MainActor
final class ProtectionDraftTextView: UITextView {
    var transfer: ((String,NSRange) -> Bool)?

    func configure() {
        font = .preferredFont(forTextStyle:.body)
        adjustsFontForContentSizeCategory = true
        backgroundColor = .clear
        textColor = .label
        textContainer.lineFragmentPadding = 0
        textContainerInset = UIEdgeInsets(top:8,left:8,bottom:8,right:8)
        autocorrectionType = .no
        spellCheckingType = .no
        autocapitalizationType = .none
        smartQuotesType = .no
        smartDashesType = .no
        smartInsertDeleteType = .no
        inlinePredictionType = .no
        if #available(iOS 18.0, *) { writingToolsBehavior = .none }
        allowsEditingTextAttributes = false
        textDragInteraction?.isEnabled = false
        setContentCompressionResistancePriority(.defaultLow,for:.horizontal)
    }

    override func canPerformAction(_ action: Selector, withSender sender: Any?) -> Bool {
        let allowed = [
            #selector(UIResponderStandardEditActions.copy(_:)), #selector(UIResponderStandardEditActions.cut(_:)),
            #selector(UIResponderStandardEditActions.select(_:)), #selector(UIResponderStandardEditActions.selectAll(_:)),
            #selector(UIResponderStandardEditActions.paste(_:)), #selector(UIResponderStandardEditActions.delete(_:))
        ]
        return allowed.contains(action) && super.canPerformAction(action,withSender:sender)
    }

    override func copy(_ sender: Any?) {
        guard isSelectable, markedTextRange == nil, selectedRange.length > 0 else { return }
        _ = transfer?(text,selectedRange)
    }

    override func cut(_ sender: Any?) {
        let before = text ?? ""
        let range = selectedRange
        guard isEditable, isSelectable, markedTextRange == nil, range.length > 0,
              transfer?(before,range) == true, selectedRange == range,
              before.utf8.elementsEqual(text.utf8), let selection = selectedTextRange else { return }
        replace(selection,withText:"")
        delegate?.textViewDidChange?(self)
    }

    func resetDraft(_ value: String) {
        // An edit in a different chat must never be undoable here.
        undoManager?.removeAllActions(withTarget:self)
        text = value
        selectedRange = NSRange(location:value.utf16.count,length:0)
    }

    func discard() {
        transfer = nil
        delegate = nil
        resignFirstResponder()
        resetDraft("")
    }
}

@MainActor
struct ProtectionDraftField: UIViewRepresentable {
    @Binding var text: String
    let prompt: String
    let protection: DeviceProtection
    @Environment(\.isEnabled) private var enabled

    init(text: Binding<String>, prompt: String, protection: DeviceProtection) {
        _text = text
        self.prompt = prompt
        self.protection = protection
    }

    @MainActor
    final class Coordinator: NSObject, UITextViewDelegate {
        var owner: ProtectionDraftField?
        func textViewDidChange(_ textView: UITextView) {
            guard let owner, owner.enabled, owner.protection.isUnlocked, !owner.protection.captured,
                  textView.isEditable, let value = textView.text else { return }
            if !owner.text.utf8.elementsEqual(value.utf8) { owner.text = value }
            // A bounded binding may decline input. The caller's value wins.
            if textView.markedTextRange == nil, !owner.text.utf8.elementsEqual(value.utf8) {
                (textView as? ProtectionDraftTextView)?.resetDraft(owner.text)
            }
        }

        func copy(from field: ProtectionDraftTextView, text: String, range: NSRange) -> Bool {
            guard let owner, owner.enabled, let window = field.window,
                  ProtectionCopyPolicy.allowed(unlocked:owner.protection.isUnlocked,
                    maximum:owner.protection.maximumRequested(),
                    captured:owner.protection.captured || UIScreen.main.isCaptured,
                    foreground:window.windowScene?.activationState == .foregroundActive,
                    focused:window.isKeyWindow && field.isFirstResponder,marked:field.markedTextRange != nil),
                  let selected = ProtectionCopyPolicy.selection(range,in:text,expected:owner.text)
            else { return false }
            return ProtectionClipboard.copy(selected)
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }
    func makeUIView(context: Context) -> ProtectionDraftTextView {
        let field = ProtectionDraftTextView()
        let bridge = context.coordinator
        field.configure()
        field.delegate = bridge
        field.transfer = { [weak field, weak bridge] value, range in
            guard let field, let bridge else { return false }
            return bridge.copy(from:field,text:value,range:range)
        }
        return field
    }
    func updateUIView(_ field: ProtectionDraftTextView,context: Context) {
        context.coordinator.owner = self
        field.accessibilityLabel = prompt
        if field.isEditable != enabled { field.isEditable = enabled }
        if field.isSelectable != enabled { field.isSelectable = enabled }
        if !field.text.utf8.elementsEqual(text.utf8) { field.resetDraft(text) }
    }

    func sizeThatFits(_ proposal: ProposedViewSize,uiView: ProtectionDraftTextView,
                      context: Context) -> CGSize? {
        guard let width = proposal.width, width > 0, width.isFinite else { return nil }
        let line = (uiView.font ?? .preferredFont(forTextStyle:.body)).lineHeight
        let height = uiView.sizeThatFits(CGSize(width:width,height:.greatestFiniteMagnitude)).height
        return CGSize(width:width,height:ceil(min(5*line+16,max(line+16,height))))
    }
    static func dismantleUIView(_ uiView: ProtectionDraftTextView,coordinator: Coordinator) {
        coordinator.owner = nil
        uiView.discard()
    }
}
