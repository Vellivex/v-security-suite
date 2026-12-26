// SPDX-License-Identifier: AGPL-3.0-only
import CoreText
import SwiftUI
import UIKit
import UniformTypeIdentifiers

private struct LifePDFFile: FileDocument {
    static let readableContentTypes: [UTType] = [.pdf]
    let bytes: Data
    init(_ bytes: Data) { self.bytes = bytes }
    init(configuration: ReadConfiguration) throws { throw DayProblem.invalid }
    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents:bytes)
    }
}

extension LifeInvoice {
    @MainActor func pdf() throws -> Data {
        let paper = CGRect(x:0,y:0,width:595,height:842)
        let renderer = UIGraphicsPDFRenderer(bounds:paper)
        let ink = UIColor(red:0.07,green:0.15,blue:0.22,alpha:1)
        let accent = UIColor(red:0,green:0.34,blue:0.45,alpha:1)
        let slate = UIColor(red:0.27,green:0.36,blue:0.41,alpha:1)
        let width: CGFloat = 519
        var page = 0, failed = false
        let data = renderer.pdfData { canvas in
            var y: CGFloat = 0
            func beginPage() {
                page += 1
                canvas.beginPage()
                accent.setFill()
                UIRectFill(CGRect(x:38,y:29,width:42,height:4))
                (heading as NSString).draw(at:CGPoint(x:38,y:43),
                    withAttributes:[.font:UIFont.boldSystemFont(ofSize:12),.foregroundColor:accent])
                slate.withAlphaComponent(0.4).setFill()
                UIRectFill(CGRect(x:38,y:793,width:width,height:1))
                let footer = heading + "     /     " + String(page)
                (footer as NSString).draw(at:CGPoint(x:38,y:804),
                    withAttributes:[.font:UIFont.systemFont(ofSize:9),.foregroundColor:slate])
                y = 76
            }
            beginPage()
            for paragraph in paragraphs {
                let style = paragraph.style
                let size: CGFloat
                switch style {
                case .title: size = 23
                case .heading: size = 10
                case .total: size = 18
                case .amount,.terms: size = 11
                default: size = 12
                }
                let bold = [.title,.line,.total,.heading].contains(style)
                let font = UIFont.systemFont(ofSize:size,weight:bold ? .bold : .regular)
                let color = style == .heading || style == .total ? accent : style == .amount ? slate : ink
                let attributes: [NSAttributedString.Key:Any] = [.font:font,.foregroundColor:color]
                if (style == .line || style == .total) && y > 693 { beginPage() }
                if style == .line || style == .total {
                    slate.withAlphaComponent(0.25).setFill()
                    UIRectFill(CGRect(x:38,y:y,width:width,height:1))
                    y += 10
                }
                let text = NSAttributedString(string:paragraph.text,attributes:attributes)
                let typesetter = CTTypesetterCreateWithAttributedString(text as CFAttributedString)
                var index = 0
                let lineHeight = ceil(font.lineHeight) + 3
                while index < text.length {
                    if y + lineHeight > 778 { beginPage() }
                    let count = CTTypesetterSuggestLineBreak(typesetter,index,Double(width))
                    guard count > 0, index + count <= text.length, page <= 40 else { failed = true; return }
                    let part = text.attributedSubstring(from:NSRange(location:index,length:count))
                    part.draw(at:CGPoint(x:38,y:y))
                    y += lineHeight
                    index += count
                }
                y += style == .heading || style == .line ? 2 : 10
            }
        }
        guard !failed, data.count <= 8*1024*1024, data.starts(with:Data("%PDF".utf8)) else { throw DayProblem.capacity }
        return data
    }
}

@MainActor struct LifeExportSheet: View {
    @ObservedObject var model: VxMessenger
    let item: LifeEntry
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var scene
    @AppStorage(ProtectionReadPreference.key) private var hold = false
    @State private var initial: UUID?
    @State private var document: LifePDFFile?
    @State private var exporting = false
    @State private var notice: String?
    @State private var preview: LifeInvoice?

    private var owner: UUID? {
        guard scene == .active, !hold, !model.maximumRequested, !model.lockedOut, model.ready,
              !model.calls.visible, !model.conference.busy, !UIScreen.main.isCaptured else { return nil }
        return model.voiceAccount
    }
    private func current() throws -> LifeInvoice {
        guard initial != nil, owner == initial, try DayArchive.decode(model.readDay()).office.rows.contains(item)
        else { throw DayProblem.stale }
        return try LifeInvoice(item)
    }
    private func clear() {
        exporting = false
        document = nil
        preview = nil
        initial = nil
    }
    private func save() {
        do {
            let record = try current()
            guard record == preview else { throw DayProblem.stale }
            let bytes = try record.pdf()
            guard owner == initial else { throw DayProblem.stale }
            document = LifePDFFile(bytes)
            exporting = true
        } catch { notice = "Couldn’t prepare the PDF. Reopen the saved document." }
    }
    var body: some View {
        NavigationStack {
            List {
                if let preview, initial != nil, owner == initial {
                    Section {
                        Text("Check every detail before exporting. Files receives an unencrypted PDF. The destination you choose may sync it to other devices. Removing your account cannot erase exported copies.")
                        Text("Private notes are excluded.").font(.footnote).foregroundStyle(.secondary)
                    }
                    Section(preview.heading) {
                        ForEach(preview.paragraphs.indices,id:\.self) { n in
                            let row = preview.paragraphs[n]
                            Text(verbatim:row.text).font(row.style == .total || row.style == .title ? .headline : .body)
                        }
                    }
                    Button("Save PDF to Files",systemImage:"doc.badge.arrow.up") { save() }
                        .disabled(exporting)
                } else {
                    Text("Unlock Messenger and reopen a saved document to export it. Hold to read pauses PDF exports.")
                }
                if let notice { Text(notice).foregroundStyle(.secondary) }
            }
            .navigationTitle("Review PDF").navigationBarTitleDisplayMode(.inline)
            .privacySensitive()
            .toolbar { Button("Close") { dismiss() } }
        }
        .onAppear { initial = owner; preview = try? current() }
        .onChange(of:owner) { _,next in if next != initial { clear() } }
        .onDisappear { clear() }
        .fileExporter(isPresented:$exporting,document:document,contentType:.pdf,defaultFilename:preview?.filename) { result in
            document = nil
            switch result {
            case .success: dismiss()
            case .failure: notice = "The PDF could not be saved."
            }
        }
    }
}
