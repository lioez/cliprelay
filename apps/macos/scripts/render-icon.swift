import AppKit

@main
enum RenderIcon {
    static func main() throws {
        let folder = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
        for points in [16, 32, 128, 256, 512] {
            for scale in [1, 2] {
                let pixels = points * scale
                let side = CGFloat(pixels)
                let context = CGContext(data: nil, width: pixels, height: pixels, bitsPerComponent: 8,
                    bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
                let inset = side * 0.098
                let rect = CGRect(x: inset, y: inset, width: side - 2 * inset, height: side - 2 * inset)
                let radius = rect.width * 0.225
                context.saveGState()
                context.setShadow(offset: CGSize(width: 0, height: -side * 0.018),
                                  blur: side * 0.036, color: NSColor.black.withAlphaComponent(0.22).cgColor)
                context.setFillColor(NSColor(srgbRed: 250/255, green: 248/255, blue: 245/255, alpha: 1).cgColor)
                context.addPath(CGPath(roundedRect: rect, cornerWidth: radius, cornerHeight: radius, transform: nil))
                context.fillPath()
                context.restoreGState()
                context.translateBy(x: inset, y: inset)
                RelayMark.draw(in: context, size: rect.width,
                    color: NSColor(srgbRed: 3/255, green: 106/255, blue: 113/255, alpha: 1), compact: pixels <= 32)
                let image = NSBitmapImageRep(cgImage: context.makeImage()!)
                let suffix = scale == 2 ? "@2x" : ""
                let name = "icon_\(points)x\(points)\(suffix).png"
                try image.representation(using: .png, properties: [:])!.write(to: folder.appendingPathComponent(name))
            }
        }
    }
}
