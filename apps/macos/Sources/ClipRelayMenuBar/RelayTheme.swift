import AppKit
import ClipRelayCore
import SwiftUI

enum RelayPalette {
    static let canvas = adaptive(0xFAF8F5, 0x141817)
    static let sidebar = adaptive(0xF3F0EA, 0x101413)
    static let surface = adaptive(0xFDFBFA, 0x1E2422)
    static let surfaceMuted = adaptive(0xF4F1EC, 0x252C29)
    static let border = adaptive(0xE6E0D6, 0x2E3734)

    static let teal = adaptive(0x036A71, 0x81D8D6)
    static let tealSoft = adaptive(0xE3F2F2, 0x1C3435)
    static let onTeal = adaptive(0xFFFFFF, 0x0F1D1D)

    static let ink = adaptive(0x27251E, 0xF3F1EA)
    static let inkSecondary = adaptive(0x645F54, 0xA8B0AC)

    static let green = adaptive(0x1F7A4F, 0x5CD29D)
    static let greenSoft = adaptive(0xE6F4EC, 0x193126)

    static let amber = adaptive(0xA86209, 0xF0B85A)
    static let amberSoft = adaptive(0xFDF3E1, 0x362A16)

    static let red = adaptive(0xB42318, 0xFF8A80)
    static let redSoft = adaptive(0xFDECEC, 0x3A1E1E)

    static let offline = adaptive(0x8B8478, 0x7A837F)

    static func statusColor(for tint: StatusTint) -> Color {
        switch tint {
        case .green: return green
        case .yellow: return amber
        case .orange: return amber
        case .gray: return offline
        }
    }

    static func statusBackground(for tint: StatusTint) -> Color {
        switch tint {
        case .green: return greenSoft
        case .yellow: return amberSoft
        case .orange: return amberSoft
        case .gray: return surfaceMuted
        }
    }

    private static func adaptive(_ light: Int, _ dark: Int) -> Color {
        Color(nsColor: NSColor(name: nil) { appearance in
            let rgb = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? dark : light
            return NSColor(
                srgbRed: CGFloat((rgb >> 16) & 0xFF) / 255,
                green: CGFloat((rgb >> 8) & 0xFF) / 255,
                blue: CGFloat(rgb & 0xFF) / 255,
                alpha: 1
            )
        })
    }

    static func adaptiveNSColor(_ light: Int, _ dark: Int) -> NSColor {
        NSColor(name: nil) { appearance in
            let rgb = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? dark : light
            return NSColor(
                srgbRed: CGFloat((rgb >> 16) & 0xFF) / 255,
                green: CGFloat((rgb >> 8) & 0xFF) / 255,
                blue: CGFloat(rgb & 0xFF) / 255,
                alpha: 1
            )
        }
    }
}

struct RelayCard<Content: View>: View {
    var padding: CGFloat = 16
    var background: Color = RelayPalette.surface
    var border: Color = RelayPalette.border
    @ViewBuilder var content: () -> Content

    var body: some View {
        content()
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(padding)
            .background(background, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(border, lineWidth: 1)
            )
    }
}

struct RelayPill: View {
    let text: String
    var systemImage: String?
    var dotColor: Color?
    var foreground: Color = RelayPalette.inkSecondary
    var background: Color = RelayPalette.surfaceMuted
    var monospaced: Bool = false

    var body: some View {
        HStack(spacing: 5) {
            if let dotColor {
                Circle()
                    .fill(dotColor)
                    .frame(width: 7, height: 7)
            }
            if let systemImage {
                Image(systemName: systemImage)
                    .font(.system(size: 10, weight: .semibold))
            }
            Text(text)
                .font(monospaced ? .caption.monospaced().weight(.medium) : .caption.weight(.medium))
                .lineLimit(1)
        }
        .foregroundStyle(foreground)
        .padding(.horizontal, 9)
        .padding(.vertical, 3.5)
        .background(background, in: Capsule())
    }
}

struct RelayFilterChip: View {
    let title: String
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Text(title)
                .font(.caption.weight(selected ? .semibold : .regular))
                .foregroundStyle(selected ? RelayPalette.onTeal : RelayPalette.inkSecondary)
                .padding(.horizontal, 10)
                .padding(.vertical, 4)
                .background(
                    selected ? RelayPalette.teal : RelayPalette.surfaceMuted,
                    in: Capsule()
                )
        }
        .buttonStyle(.plain)
    }
}

struct RelaySegmentedControl<T: Hashable>: View {
    let options: [(value: T, label: String)]
    @Binding var selection: T
    var monospaced: Bool = false

    var body: some View {
        HStack(spacing: 3) {
            ForEach(options, id: \.value) { option in
                let isSelected = selection == option.value
                Button {
                    selection = option.value
                } label: {
                    Text(option.label)
                        .font(monospaced ? .callout.monospaced().weight(isSelected ? .semibold : .regular) : .callout.weight(isSelected ? .semibold : .regular))
                        .foregroundStyle(isSelected ? RelayPalette.onTeal : RelayPalette.inkSecondary)
                        .padding(.horizontal, 12)
                        .padding(.vertical, 5)
                        .background(
                            RoundedRectangle(cornerRadius: 7, style: .continuous)
                                .fill(isSelected ? RelayPalette.teal : Color.clear)
                        )
                }
                .buttonStyle(.plain)
            }
        }
        .padding(3)
        .background(RelayPalette.surfaceMuted, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 9, style: .continuous)
                .stroke(RelayPalette.border, lineWidth: 1)
        )
    }
}

struct RelayPrimaryButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.callout.weight(.semibold))
            .foregroundStyle(RelayPalette.onTeal)
            .padding(.horizontal, 14)
            .padding(.vertical, 7)
            .background(
                RelayPalette.teal.opacity(isEnabled ? (configuration.isPressed ? 0.85 : 1.0) : 0.45),
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
    }
}

struct RelaySecondaryButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.callout.weight(.medium))
            .foregroundStyle(RelayPalette.ink.opacity(isEnabled ? 1.0 : 0.45))
            .padding(.horizontal, 13)
            .padding(.vertical, 6.5)
            .background(
                configuration.isPressed ? RelayPalette.surfaceMuted : RelayPalette.surface,
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 9, style: .continuous)
                    .stroke(RelayPalette.border, lineWidth: 1)
            )
    }
}

struct RelayDestructiveButtonStyle: ButtonStyle {
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.callout.weight(.medium))
            .foregroundStyle(RelayPalette.red.opacity(isEnabled ? 1.0 : 0.45))
            .padding(.horizontal, 13)
            .padding(.vertical, 6.5)
            .background(
                RelayPalette.redSoft.opacity(configuration.isPressed ? 1.0 : 0.72),
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 9, style: .continuous)
                    .stroke(RelayPalette.red.opacity(0.28), lineWidth: 1)
            )
    }
}

struct RelayBridgeGraphic: View {
    let tint: StatusTint

    var body: some View {
        HStack(spacing: 8) {
            Image(systemName: "laptopcomputer")
                .font(.system(size: 19, weight: .regular))
                .foregroundStyle(RelayPalette.ink)
            Image(systemName: "arrow.left.arrow.right")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(RelayPalette.statusColor(for: tint))
            Image(systemName: "iphone")
                .font(.system(size: 17, weight: .regular))
                .foregroundStyle(RelayPalette.ink)
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 14)
        .background(RelayPalette.surfaceMuted, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(RelayPalette.border, lineWidth: 1)
        )
    }
}

struct RelayMarkIcon: View {
    var size: CGFloat = 20

    var body: some View {
        Image(nsImage: makeImage())
            .resizable()
            .frame(width: size, height: size)
    }

    private func makeImage() -> NSImage {
        let color = RelayPalette.adaptiveNSColor(0x036A71, 0x81D8D6)
        return NSImage(size: NSSize(width: size, height: size), flipped: false) { rect in
            guard let context = NSGraphicsContext.current?.cgContext else { return false }
            RelayMark.draw(in: context, size: rect.width, color: color, compact: true)
            return true
        }
    }
}

struct RelayPageHeader<Trailing: View>: View {
    let title: String
    @ViewBuilder var trailing: () -> Trailing

    init(_ title: String, @ViewBuilder trailing: @escaping () -> Trailing) {
        self.title = title
        self.trailing = trailing
    }

    var body: some View {
        HStack(alignment: .center, spacing: 12) {
            Text(title)
                .font(.system(size: 22, weight: .bold))
                .foregroundStyle(RelayPalette.ink)
            Spacer()
            trailing()
        }
    }
}

extension RelayPageHeader where Trailing == EmptyView {
    init(_ title: String) {
        self.title = title
        self.trailing = { EmptyView() }
    }
}
