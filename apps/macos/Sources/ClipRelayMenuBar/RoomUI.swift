import AppKit
import CoreImage

enum QRCodeTools {
    /// Render a crisp scannable QR code onto a white quiet-zone canvas so phones
    /// can scan it immediately even in macOS dark mode.
    static func makeImage(from text: String, size: CGFloat = 240) -> NSImage? {
        guard let data = text.data(using: .utf8),
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(data, forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }

        let context = CIContext()
        guard let cgImage = context.createCGImage(output, from: output.extent) else { return nil }

        let padding: CGFloat = 16
        let canvasSize = NSSize(width: size + padding * 2, height: size + padding * 2)
        let image = NSImage(size: canvasSize)
        image.lockFocus()
        NSColor.white.setFill()
        NSRect(origin: .zero, size: canvasSize).fill()
        if let graphics = NSGraphicsContext.current {
            graphics.imageInterpolation = .none
        }
        let qrRect = NSRect(x: padding, y: padding, width: size, height: size)
        NSImage(cgImage: cgImage, size: output.extent.size).draw(in: qrRect)
        image.unlockFocus()
        return image
    }
}
