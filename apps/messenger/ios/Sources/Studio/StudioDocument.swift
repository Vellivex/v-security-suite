// SPDX-License-Identifier: AGPL-3.0-only
import Foundation
import CoreGraphics
import SwiftUI
import UIKit
import UniformTypeIdentifiers

/// Private documents are local to the open preview. External URLs, scripts,
/// forms, file providers and filesystem paths are never handed to a renderer.
struct StudioDocument {
    private static let textTypes: Set<String> = [
        "text/plain","text/markdown","text/x-markdown","text/csv","text/tab-separated-values",
        "application/json","text/json","application/yaml","application/x-yaml","text/yaml","text/x-yaml",
        "text/calendar","text/vcard","text/x-vcard","text/vtt","application/x-subrip","text/x-log"
    ]
    static func accepts(_ type: String, _ size: Int) -> Bool {
        if type == "application/pdf" { return (64...4_194_304).contains(size) }
        return textTypes.contains(type) && (1...StudioAttachment.maximumBytes).contains(size)
    }

    let type: String
    let data: Data
    private let offsets: [Int]
    private let pdf: CGPDFDocument?
    var count: Int { pdf?.numberOfPages ?? (offsets.count - 1) }

    init(_ data: Data, type: String) throws {
        guard Self.accepts(type,data.count) else { throw StudioError.input }
        self.data = data
        self.type = type
        if type == "application/pdf" {
            let header = Array(data.prefix(8))
            guard header.starts(with:"%PDF-".utf8), (49...50).contains(header[5]),
                  header[6] == 46, (48...57).contains(header[7]),
                  let provider = CGDataProvider(data:data as CFData),
                  let source = CGPDFDocument(provider), !source.isEncrypted,
                  (1...256).contains(source.numberOfPages)
            else { throw StudioError.input }
            pdf = source
            offsets = []
            try Task.checkCancellation()
            _ = try image(at:0)
        } else {
            pdf = nil
            var pages = [data.startIndex]
            var cursor = data.startIndex
            var seen = false
            while cursor < data.endIndex {
                try Task.checkCancellation()
                guard pages.count <= 4096 else { throw StudioError.input }
                let start = cursor
                var lines = 0
                while cursor < data.endIndex, cursor - start < 4096, lines < 256 {
                    if data[cursor] == 10 ||
                       (data[cursor] == 13 && (cursor + 1 == data.endIndex || data[cursor+1] != 10)) ||
                       (cursor >= start + 2 && (data[cursor] == 168 || data[cursor] == 169) &&
                        data[cursor - 2] == 226 && data[cursor - 1] == 128) { lines += 1 }
                    cursor += 1
                }
                while cursor < data.endIndex, cursor > start, data[cursor] & 192 == 128 { cursor -= 1 }
                if cursor > start && cursor < data.endIndex && data[cursor - 1] == 13 && data[cursor] == 10 { cursor -= 1 }
                guard cursor > start, let page = String(data:data[start..<cursor],encoding:.utf8) else { throw StudioError.input }
                for c in page.unicodeScalars {
                    if c.value == 9 || c.value == 10 || c.value == 13 { continue }
                    guard c.value >= 32, !(127...159).contains(c.value),
                          !(0x202a...0x202e).contains(c.value), !(0x2066...0x2069).contains(c.value)
                    else { throw StudioError.input }
                    if !c.properties.isWhitespace && c.properties.generalCategory != .format { seen = true }
                }
                pages.append(cursor)
            }
            guard seen else { throw StudioError.input }
            offsets = pages
        }
    }

    func text(at index: Int) -> String? {
        guard pdf == nil, (0..<count).contains(index) else { return nil }
        return String(data:data[offsets[index]..<offsets[index+1]],encoding:.utf8)
    }

    // Draw a single page, without link activation, scripts, selection or
    // handoff. Use fixed upper bounds regardless of document measurements.
    func image(at index: Int) throws -> CGImage {
        guard index >= 0, index < count, let page = pdf?.page(at:index+1) else { throw StudioError.input }
        let box = page.getBoxRect(.cropBox)
        guard box.origin.x.isFinite, box.origin.y.isFinite, abs(box.origin.x) < 100_000,
              abs(box.origin.y) < 100_000, (1...40_000).contains(box.width), (1...40_000).contains(box.height)
        else { throw StudioError.input }
        let target = CGRect(x:0,y:0,width:1152,height:1536)
        guard let context = CGContext(data:nil,width:1152,height:1536,bitsPerComponent:8,bytesPerRow:0,
            space:CGColorSpaceCreateDeviceRGB(),bitmapInfo:CGImageAlphaInfo.noneSkipLast.rawValue)
        else { throw StudioError.input }
        context.setFillColor(gray:1,alpha:1)
        context.fill(target)
        context.concatenate(page.getDrawingTransform(.cropBox,rect:target,rotate:0,preserveAspectRatio:true))
        context.drawPDFPage(page)
        guard let image = context.makeImage() else { throw StudioError.input }
        return image
    }

    static func load(_ url: URL) throws -> Self {
        guard url.isFileURL else { throw StudioError.input }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let info = try url.resourceValues(forKeys:[.isRegularFileKey,.isSymbolicLinkKey,.fileSizeKey,.contentTypeKey])
        guard info.isRegularFile == true, info.isSymbolicLink != true, let size = info.fileSize,
              let kind = info.contentType, kind.conforms(to:.plainText) || kind.conforms(to:.pdf) ||
              kind.conforms(to:.commaSeparatedText) || kind.conforms(to:.json) else { throw StudioError.input }
        let mime = kind.conforms(to:.pdf) ? "application/pdf" : "text/plain"
        guard accepts(mime,size) else { throw StudioError.input }
        let file = try FileHandle(forReadingFrom:url)
        defer { try? file.close() }
        guard let data = try file.read(upToCount:size+1), data.count == size,
              try file.read(upToCount:1)?.isEmpty != false else { throw StudioError.input }
        return try Self(data,type:mime)
    }
}

struct StudioDocumentPages: View {
    let file: StudioDocument
    @State private var page = 0
    @State private var raster: CGImage?
    @State private var failed = false
    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            HStack {
                Button("Previous") { page -= 1 }.disabled(page == 0)
                Spacer()
                Text("Page \(page + 1) of \(file.count)").font(.footnote.monospacedDigit())
                Spacer()
                Button("Next") { page += 1 }.disabled(page + 1 >= file.count)
            }.buttonStyle(.bordered)
            if let text = file.text(at:page) {
                ProtectedMessageText(text:text).font(.body.monospaced()).textSelection(.disabled)
            } else if let raster {
                Image(decorative:raster,scale:1).resizable().scaledToFit().accessibilityLabel("Document page")
            } else if failed { Text("This page could not be displayed.") }
            else { ProgressView("Preparing page…") }
        }
        .task(id:page) {
            raster = nil
            failed = false
            guard file.type == "application/pdf" else { return }
            do { raster = try file.image(at:page) }
            catch { failed = true }
        }
        .privacySensitive()
    }
}

@MainActor
struct StudioDocumentPicker: View {
    @EnvironmentObject var model: VxMessenger
    @Environment(\.scenePhase) private var scene
    let onUse: (StudioOutput) -> Void
    @State private var picking = false
    @State private var busy = false
    @State private var failed = false
    @State private var reviewed = false
    @State private var file: StudioDocument?
    @State private var job: Task<Void,Never>?
    @State private var owner: UUID?
    private var available: Bool {
        owner != nil && model.voiceAccount == owner && scene == .active && !model.maximumRequested &&
            !model.calls.visible && !model.conference.busy && !UIScreen.main.isCaptured && !model.lockedOut
    }
    private func clear() {
        job?.cancel(); job = nil
        file = nil; busy = false; failed = false; reviewed = false
    }
    var body: some View {
        ScrollView {
            VStack(alignment:.leading,spacing:16) {
                if let file, available {
                    Text("The original bytes will be shared. The name is replaced. Hidden PDF content, metadata and personal details can remain.")
                    Toggle("I reviewed the file and want to attach it",isOn:$reviewed)
                    Button("Use in chat") {
                        guard available, reviewed else { return }
                        onUse(StudioOutput(document:file))
                        clear()
                    }.buttonStyle(VxPrimary()).disabled(!reviewed)
                    Button("Discard",role:.destructive) { clear() }
                    StudioDocumentPages(file:file)
                } else if busy { ProgressView("Opening document…") }
                else {
                    Text("Choose a PDF up to 4 MiB or a UTF-8 text document up to 12 MiB. Files may download from your storage provider.")
                    Button("Choose document") { picking = true }.buttonStyle(VxPrimary()).disabled(!available)
                    if failed { Text("Couldn’t preview this file. Choose another PDF or text document.") }
                }
            }.padding()
        }
        .navigationTitle("Document")
        .onAppear { owner = model.voiceAccount }
        .onDisappear { clear(); owner = nil }
        .onChange(of:available) { _,ok in if !ok { clear() } }
        .fileImporter(isPresented:$picking,allowedContentTypes:[.plainText,.commaSeparatedText,.json,.pdf]) { result in
            guard case .success(let url) = result, available else { return }
            clear()
            busy = true
            job = Task {
                do {
                    let value = try await Task.detached(priority:.userInitiated) { try StudioDocument.load(url) }.value
                    guard available, !Task.isCancelled else { return }
                    file = value
                } catch { if !Task.isCancelled { failed = true } }
                if !Task.isCancelled { busy = false }
            }
        }
    }
}
