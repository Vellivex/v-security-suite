// SPDX-License-Identifier: AGPL-3.0-only
import AVFoundation
import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI
import UIKit

enum VCipherQR {
    static func image(_ payload: String) -> CGImage? {
        guard (1...470).contains(payload.utf8.count) else { return nil }
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(payload.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let backing = CIImage(color: CIColor.white).cropped(to: output.extent.insetBy(dx: -4, dy: -4))
        let padded = output.composited(over: backing)
        return CIContext().createCGImage(padded, from: padded.extent)
    }
}

struct VCipherScanner: UIViewRepresentable {
    let read: (String) -> Void
    let unavailable: () -> Void
    var prefix = "VCQR1|"

    final class Preview: UIView {
        override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
        var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    }

    /// The camera has only a metadata output. No movie, image or microphone data is recorded.
    final class Camera: NSObject, AVCaptureMetadataOutputObjectsDelegate {
        let session = AVCaptureSession()
        private let queue = DispatchQueue(label: "com.vellivex.studio.cipher.camera")
        private var receiver: VCipherScanner?

        init(_ owner: VCipherScanner) { receiver = owner }

        func start() {
            queue.async { [self] in
                guard AVCaptureDevice.authorizationStatus(for: .video) == .authorized,
                      let device = AVCaptureDevice.default(for: .video),
                      let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input)
                else { return fail() }
                session.addInput(input)
                let output = AVCaptureMetadataOutput()
                guard session.canAddOutput(output) else { return fail() }
                session.addOutput(output)
                guard output.availableMetadataObjectTypes.contains(.qr) else { return fail() }
                output.setMetadataObjectsDelegate(self, queue: .main)
                output.metadataObjectTypes = [.qr]
                session.startRunning()
                if !session.isRunning { fail() }
            }
        }

        private func fail() {
            DispatchQueue.main.async { [weak self] in self?.receiver?.unavailable() }
        }

        func stop() {
            receiver = nil
            queue.async { [self] in
                if session.isRunning { session.stopRunning() }
            }
        }

        func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject],
                            from connection: AVCaptureConnection) {
            guard let qr = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
                  let receiver, !receiver.prefix.isEmpty,
                  let frame = qr.stringValue, frame.hasPrefix(receiver.prefix) else { return }
            receiver.read(frame)
        }
    }

    func makeCoordinator() -> Camera { Camera(self) }

    func makeUIView(context: Context) -> Preview {
        let view = Preview()
        view.previewLayer.videoGravity = .resizeAspectFill
        view.previewLayer.session = context.coordinator.session
        context.coordinator.start()
        return view
    }

    func updateUIView(_ uiView: Preview, context: Context) {}

    static func dismantleUIView(_ uiView: Preview, coordinator: Camera) {
        coordinator.stop()
        uiView.previewLayer.session = nil
    }
}
