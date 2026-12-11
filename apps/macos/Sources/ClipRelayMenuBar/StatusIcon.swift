import AppKit
import ClipRelayCore

enum StatusIcon {
    static let symbolName = "doc.on.clipboard"

    /// 绿=已连接 / 黄=重连中 / 橙=已暂停 / 灰=未运行或 CLI 缺失。
    /// 显式 isTemplate = false，否则状态栏会把图标染成单色。
    static func image(for tint: StatusTint) -> NSImage? {
        guard let base = NSImage(systemSymbolName: symbolName, accessibilityDescription: "剪贴桥") else {
            return nil
        }
        let palette = NSImage.SymbolConfiguration(paletteColors: [color(for: tint)])
        let configuration = NSImage.SymbolConfiguration(pointSize: 15, weight: .regular).applying(palette)
        let image = base.withSymbolConfiguration(configuration) ?? base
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
