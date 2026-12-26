// SPDX-License-Identifier: AGPL-3.0-only
import UIKit

/// Offline keyboard extension. Never looks at text around the insertion point,
/// accesses the pasteboard, saves a transcript or requests open access.
final class ShuffledKeyboardController: UIInputViewController {
    private typealias Layout = ProtectionTypingLayout
    private var layout = Layout()
    private var theme = Layout.Theme.dark
    private var rows: [UIStackView] = []
    private var keys: [[UIButton]] = []
    private let shift = UIButton(type: .system)
    private let mode = UIButton(type: .system)
    private let mix = UIButton(type: .system)
    private let globe = UIButton(type: .system)
    private let hide = UIButton(type: .system)
    private let settings = UIButton(type: .system)
    private let bottom = UIStackView()
    private let top = UIStackView()

    override func viewDidLoad() {
        super.viewDidLoad()
        let keyboard = UIStackView()
        keyboard.axis = .vertical
        keyboard.distribution = .fillEqually
        keyboard.spacing = 5
        keyboard.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(keyboard)
        let height = view.heightAnchor.constraint(equalToConstant: 274)
        height.priority = .defaultHigh
        NSLayoutConstraint.activate([
            keyboard.leadingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leadingAnchor, constant: 4),
            keyboard.trailingAnchor.constraint(equalTo: view.safeAreaLayoutGuide.trailingAnchor, constant: -4),
            keyboard.topAnchor.constraint(equalTo: view.topAnchor, constant: 6),
            keyboard.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -6), height
        ])

        configure(top)
        install(globe, on: top, image: "globe", label: "Next keyboard")
        globe.addTarget(self, action: #selector(handleInputModeList(from:with:)), for: .allTouchEvents)
        install(hide, on: top, action: #selector(toggleLabels))
        install(mix, on: top, action: #selector(shuffle))
        install(settings, on: top, image: "slider.horizontal.3", label: "Keyboard settings")
        settings.showsMenuAsPrimaryAction = true
        keyboard.addArrangedSubview(top)
        // Reserve the largest supported page. Hidden buttons have no title,
        // action effects or accessibility content until explicitly shown.
        for rowIndex in 0..<4 {
            let row = UIStackView()
            configure(row)
            var cells: [UIButton] = []
            for column in 0..<10 {
                let button = UIButton(type: .system)
                button.tag = rowIndex * 10 + column
                install(button, on: row, action: #selector(input(_:)))
                cells.append(button)
            }
            keys.append(cells)
            rows.append(row)
            keyboard.addArrangedSubview(row)
        }
        configure(bottom)
        install(mode, on: bottom, action: #selector(toggleMode))
        install(shift, on: bottom, action: #selector(toggleShift))
        install(UIButton(type: .system), on: bottom, image: "face.smiling", label: "Emoji", action: #selector(emoji))
        install(UIButton(type: .system), on: bottom, image: "space", label: "Space", action: #selector(spaceKey))
        install(UIButton(type: .system), on: bottom, image: "delete.left", label: "Delete", action: #selector(deleteKey))
        install(UIButton(type: .system), on: bottom, image: "return", label: "Return", action: #selector(enterKey))
        keyboard.addArrangedSubview(bottom)
        render()
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        // iOS can reuse this controller across apps. Restore the protected
        // default without reading or identifying the new document.
        let language = layout.language
        let timing = layout.timing
        layout = Layout()
        layout.select(language)
        layout.select(timing)
        render()
    }

    override func viewWillLayoutSubviews() {
        super.viewWillLayoutSubviews()
        globe.isHidden = !needsInputModeSwitchKey
    }

    private func configure(_ row: UIStackView) {
        row.spacing = 3
        row.distribution = .fillEqually
    }

    private func install(_ button: UIButton, on row: UIStackView, image: String? = nil,
                         label: String? = nil, action: Selector? = nil) {
        button.layer.cornerRadius = 7
        button.titleLabel?.font = .systemFont(ofSize: row === top ? 15 : 18, weight: .medium)
        button.titleLabel?.adjustsFontSizeToFitWidth = true
        button.titleLabel?.minimumScaleFactor = 0.55
        if let image { button.setImage(UIImage(systemName: image), for: .normal) }
        if let label { button.accessibilityLabel = label }
        if let action { button.addTarget(self, action: action, for: .touchUpInside) }
        row.addArrangedSubview(button)
    }

    private func options() -> UIMenu {
        let language = Layout.Language.allCases.map { choice in
            UIAction(title: choice.rawValue, state: layout.language == choice ? .on : .off) { [weak self] _ in
                self?.layout.select(choice)
                self?.render()
            }
        }
        let timing = Layout.Timing.allCases.map { choice in
            // A keyboard extension cannot know when a host has sent a message.
            let name = choice == .send ? "After Return" : choice.rawValue
            return UIAction(title: name, state: layout.timing == choice ? .on : .off) { [weak self] _ in
                self?.layout.select(choice)
                self?.render()
            }
        }
        let colors = Layout.Theme.allCases.map { choice in
            UIAction(title: choice.rawValue, state: theme == choice ? .on : .off) { [weak self] _ in
                self?.theme = choice
                self?.render()
            }
        }
        let toggle = UIAction(title: layout.shuffled ? "Use fixed keys this time" : "Use shuffled keys") { [weak self] _ in
            self?.layout.toggleShuffle()
            self?.render()
        }
        return UIMenu(children: [UIMenu(title: "Language", children: language),
                                 UIMenu(title: "Shuffle", children: timing),
                                 UIMenu(title: "Theme", children: colors), toggle])
    }

    private func render() {
        let page = layout.rows
        for row in rows.indices {
            rows[row].isHidden = !page.indices.contains(row)
            for column in keys[row].indices {
                let button = keys[row][column]
                let visible = !layout.concealed && page.indices.contains(row) && page[row].indices.contains(column)
                button.setTitle(visible ? page[row][column] : nil, for: .normal)
                button.isHidden = !visible
            }
        }
        mode.setTitle(layout.page == .letters ? "123" : "ABC", for: .normal)
        if layout.page == .letters {
            shift.setTitle(nil, for: .normal)
            shift.setImage(UIImage(systemName: layout.upper ? "shift.fill" : "shift"), for: .normal)
            shift.accessibilityLabel = "Shift"
        } else {
            shift.setImage(nil, for: .normal)
            shift.setTitle(layout.page == .numbers ? "#+=" : "123", for: .normal)
            shift.accessibilityLabel = layout.page == .numbers ? "Symbols" : "Numbers"
        }
        mix.setTitle(layout.shuffled ? "Shuffle" : "Fixed", for: .normal)
        mix.accessibilityLabel = layout.shuffled ? "Shuffle keys" : "Switch to shuffled keys"
        hide.setTitle(layout.concealed ? "Show keys" : "Hide keys", for: .normal)
        bottom.isHidden = layout.concealed
        settings.menu = options()
        let dark = theme != .light
        let bg = UIColor(red: 0.047, green: 0.082, blue: 0.106, alpha: 1)
        view.backgroundColor = theme == .black ? .black : (dark ? bg : .systemGray4)
        for row in rows + [top, bottom] {
            for button in row.arrangedSubviews.compactMap({ $0 as? UIButton }) {
                button.backgroundColor = dark ? UIColor(red: 0.11, green: 0.19, blue: 0.24, alpha: 1) : .white
                button.tintColor = dark ? .white : .black
            }
        }
    }

    @objc private func input(_ sender: UIButton) {
        let row = sender.tag / 10, column = sender.tag % 10
        let page = layout.rows
        guard !layout.concealed, page.indices.contains(row), page[row].indices.contains(column) else { return }
        textDocumentProxy.insertText(page[row][column])
        layout.committed()
        render()
    }

    @objc private func toggleMode() { layout.show(layout.page == .letters ? .numbers : .letters); render() }
    @objc private func toggleShift() {
        if layout.page == .letters { layout.shift() }
        else { layout.show(layout.page == .numbers ? .symbols : .numbers) }
        render()
    }
    @objc private func emoji() { layout.show(.emoji); render() }
    @objc private func toggleLabels() { layout.toggleConcealment(); render() }
    @objc private func shuffle() {
        if layout.shuffled { layout.shuffle() } else { layout.toggleShuffle() }
        render()
    }
    @objc private func spaceKey() { textDocumentProxy.insertText(" "); layout.committed(); render() }
    @objc private func enterKey() { textDocumentProxy.insertText("\n"); layout.committed(); layout.sent(); render() }
    @objc private func deleteKey() { textDocumentProxy.deleteBackward() }
}
