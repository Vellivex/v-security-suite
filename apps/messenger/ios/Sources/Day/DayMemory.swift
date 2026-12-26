// SPDX-License-Identifier: AGPL-3.0-only
import ImageIO
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

enum DayMemory {
    static let perPhoto = 32 * 1024
    static let album = 512 * 1024

    static func valid(_ data: Data) -> Bool {
        guard (4...perPhoto).contains(data.count), data.starts(with:[0xff,0xd8]),
              data.suffix(2).elementsEqual([0xff,0xd9]),
              let source = CGImageSourceCreateWithData(data as CFData,nil),
              CGImageSourceGetCount(source) == 1,
              let fields = CGImageSourceCopyPropertiesAtIndex(source,0,nil) as? [CFString:Any],
              let width = fields[kCGImagePropertyPixelWidth] as? Int,
              let height = fields[kCGImagePropertyPixelHeight] as? Int,
              fields[kCGImagePropertyGPSDictionary] == nil,
              (1...480).contains(width), (1...480).contains(height) else { return false }
        return true
    }

    // Copy only rendered pixels onto an opaque background. Never copy a
    // source file, original metadata, location or a Photos identifier.
    static func preview(_ image: CGImage) throws -> Data {
        for size in [480,360,240,160] {
            let scale = min(1,Double(size) / Double(max(image.width,image.height)))
            let width = max(1,Int(Double(image.width)*scale)), height = max(1,Int(Double(image.height)*scale))
            guard let context = CGContext(data:nil,width:width,height:height,bitsPerComponent:8,bytesPerRow:0,
                                          space:CGColorSpaceCreateDeviceRGB(),
                                          bitmapInfo:CGImageAlphaInfo.noneSkipLast.rawValue) else { throw DayProblem.invalid }
            let rect = CGRect(x:0,y:0,width:CGFloat(width),height:CGFloat(height))
            context.setFillColor(gray:1,alpha:1)
            context.fill(rect)
            context.interpolationQuality = .high
            context.draw(image,in:rect)
            let bytes = NSMutableData()
            guard let opaque = context.makeImage(),
                  let dest = CGImageDestinationCreateWithData(bytes as CFMutableData,UTType.jpeg.identifier as CFString,1,nil)
            else { throw DayProblem.invalid }
            let options = [kCGImageDestinationLossyCompressionQuality:0.78] as CFDictionary
            CGImageDestinationAddImage(dest,opaque,options)
            if CGImageDestinationFinalize(dest), valid(bytes as Data) { return bytes as Data }
        }
        throw DayProblem.capacity
    }

    static func make(_ input: StudioInput) async throws -> Data {
        guard input.kind == .photo else { throw DayProblem.invalid }
        try Task.checkCancellation()
        let image = try StudioRenderer.sourcePhoto(input.url)
        try Task.checkCancellation()
        return try preview(image)
    }
}

@MainActor struct DayMemoryPicker: View {
    @Binding var photo: Data?
    @Binding var busy: Bool
    @State private var selection: PhotosPickerItem?
    @State private var failed = false
    @Environment(\.scenePhase) private var scene

    var body: some View {
        Section {
            if let photo, let image = UIImage(data:photo) {
                Image(uiImage:image).resizable().scaledToFit()
                    .frame(maxHeight:300).clipShape(RoundedRectangle(cornerRadius:12))
                    .accessibilityLabel("Private photo preview")
            }
            PhotosPicker(selection:$selection,matching:.images,preferredItemEncoding:.current) {
                Label(photo == nil ? "Choose photo" : "Replace photo",systemImage:"photo")
            }.disabled(busy)
            if busy { ProgressView("Preparing a small copy…") }
            if failed { Text("Couldn’t load this photo. Choose another one.").foregroundStyle(.orange) }
        } footer: {
            Text("Only a small copy stays in My day. The original stays in Photos. Photo memories cannot be shared in chat.")
        }
        .task(id:selection) { @MainActor in
            guard let chosen = selection else { return }
            busy = true
            failed = false
            defer { if selection == chosen { busy = false; selection = nil } }
            do {
                guard let input = try await chosen.loadTransferable(type:StudioInput.self) else { throw DayProblem.invalid }
                let copy = try await DayMemory.make(input)
                try Task.checkCancellation()
                guard scene == .active, selection == chosen, !UIScreen.main.isCaptured else { throw DayProblem.stale }
                photo = copy
            } catch { if !Task.isCancelled { failed = true } }
        }
        .onDisappear { busy = false; selection = nil }
    }
}
