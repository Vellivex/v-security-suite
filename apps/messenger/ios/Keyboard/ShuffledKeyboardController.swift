// SPDX-License-Identifier: AGPL-3.0-only
import UIKit

/// Offline keyboard extension. Never looks at text around the insertion point,
/// accesses the pasteboard, saves a transcript or requests open access.
final class ShuffledKeyboardController: UIInputViewController {
    private let alphabet = Array("qwertyuiopasdfghjklzxcvbnm")
    private let symbols = Array("1234567890@#%&-+*=!?.,'()/")
    private var layout: [Character] = []
    private var buttons: [UIButton] = []
    private let shift = UIButton(type: .system)
    private let mode = UIButton(type: .system)
    private let mix = UIButton(type: .system)
    private let globe = UIButton(type: .system)
    private var numeric = false
    private var uppercase = false
    private var shuffled = true

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = UIColor(red: 0.047, green: 0.082, blue: 0.106, alpha: 1)
        let keyboard = UIStackView()
        keyboard.axis = .vertical
        keyboard.distribution = .fillEqually
        keyboard.spacing = 6
        keyboard.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(keyboard)
        let height = view.heightAnchor.constraint(equalToConstant: 252)
        height.priority = .defaultHigh
        NSLayoutConstraint.activate([
            keyboard.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 4),
            keyboard.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -4),
            keyboard.topAnchor.constraint(equalTo: view.topAnchor, constant: 6),
            keyboard.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -6), height
        ])
        for index in 0..<3 {
            let row = makeRow()
            for _ in 0..<(index == 2 ? 8 : 9) {
                let button = UIButton(type: .system)
                button.tag = buttons.count
                buttons.append(button)
                install(button, on: row, action: #selector(input(_:)))
            }
            keyboard.addArrangedSubview(row)
        }
        let bottom = makeRow()
        install(globe, on: bottom, image: "globe", label: "Next keyboard")
        globe.addTarget(self, action: #selector(handleInputModeList(from:with:)), for: .allTouchEvents)
        install(mode, on: bottom, action: #selector(toggleMode))
        install(shift, on: bottom, image: "shift", label: "Shift", action: #selector(toggleShift))
        install(mix, on: bottom, image: "shuffle", label: "Shuffle keys", action: #selector(toggleShuffle))
        let space = UIButton(type: .system)
        install(space, on: bottom, image: "space", label: "Space", action: #selector(spaceKey))
        let delete = UIButton(type: .system)
        install(delete, on: bottom, image: "delete.left", label: "Delete", action: #selector(deleteKey))
        let enter = UIButton(type: .system)
        install(enter, on: bottom, image: "return", label: "Return", action: #selector(enterKey))
        keyboard.addArrangedSubview(bottom)
        render()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        // iOS can reuse this controller for the next app or input field.
        // Restore the protected default without reading any document text.
        numeric = false
        uppercase = false
        shuffled = true
        render()
    }

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        globe.isHidden = !needsInputModeSwitchKey
    }

    private func makeRow() -> UIStackView {
        let row = UIStackView()
        row.spacing = 4
        row.distribution = .fillEqually
        return row
    }

    private func install(_ button: UIButton, on row: UIStackView, image: String? = nil,
                         label: String? = nil, action: Selector? = nil) {
        button.backgroundColor = UIColor(red: 0.11, green: 0.19, blue: 0.24, alpha: 1)
        button.layer.cornerRadius = 7
        button.tintColor = .white
        button.titleLabel?.font = .systemFont(ofSize: 19, weight: .medium)
        if let image { button.setImage(UIImage(systemName: image), for: .normal) }
        if let label { button.accessibilityLabel = label }
        if let action { button.addTarget(self, action: action, for: .touchUpInside) }
        row.addArrangedSubview(button)
    }

    private func render(move: Bool = true) {
        let keys = numeric ? symbols : alphabet
        if move {
            var next = shuffled ? keys.shuffled() : keys
            if shuffled && next == layout { next.swapAt(0, 1) }
            layout = next
        }
        for (index, button) in buttons.enumerated() {
            let key = String(layout[index])
            button.setTitle(uppercase ? key.uppercased() : key, for: .normal)
        }
        mode.setTitle(numeric ? "ABC" : "123", for: .normal)
        shift.isEnabled = !numeric
        shift.setImage(UIImage(systemName: uppercase ? "shift.fill" : "shift"), for: .normal)
        mix.tintColor = shuffled ? UIColor(red: 0.647, green: 0.898, blue: 0.929, alpha: 1) : .lightGray
        mix.accessibilityValue = shuffled ? "On" : "Off"
    }

    @objc private func input(_ sender: UIButton) {
        guard layout.indices.contains(sender.tag) else { return }
        let key = String(layout[sender.tag])
        textDocumentProxy.insertText(uppercase ? key.uppercased() : key)
        uppercase = false
        render()
    }

    @objc private func toggleMode() { numeric.toggle(); uppercase = false; render() }
    @objc private func toggleShift() { uppercase.toggle(); render(move: false) }
    @objc private func toggleShuffle() { shuffled.toggle(); render() }
    @objc private func spaceKey() { textDocumentProxy.insertText(" "); render() }
    @objc private func enterKey() { textDocumentProxy.insertText("\n"); render() }
    @objc private func deleteKey() { textDocumentProxy.deleteBackward(); render() }
}
