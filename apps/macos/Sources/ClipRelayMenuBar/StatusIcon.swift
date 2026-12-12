import AppKit
import ClipRelayCore

enum StatusIcon {
    static func image(for tint: StatusTint) -> NSImage? {
        let color = color(for: tint)
        let image = NSImage(size: NSSize(width: 20, height: 20), flipped: false) { rect in
            guard let context = NSGraphicsContext.current?.cgContext else { return false }
            RelayMark.draw(in: context, size: rect.width, color: color, compact: true)
            return true
        }
        image.accessibilityDescription = "剪贴桥"
        image.isTemplate = false
        return image
    }

    static func color(for tint: StatusTint) -> NSColor {
        switch tint {
        case .green: return .systemGreen
        case .yellow: return .systemYellow
        case .orange: return .systemOrange
        case .gray: return .systemGray
        }
    }
}
