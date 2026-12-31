import AppKit
import SwiftUI

@MainActor
final class IncomingTransferPanelController: NSObject, NSWindowDelegate {
    private let store: AppStore
    private let onOpenTransfers: () -> Void
    private var window: NSWindow?
    private var queue: [Delivery] = []

    init(store: AppStore, onOpenTransfers: @escaping () -> Void) {
        self.store = store
        self.onOpenTransfers = onOpenTransfers
        super.init()
    }

    func show(item: Delivery) {
        guard !item.mine && !item.report else { return }
        if !queue.contains(where: { $0.id == item.id }) {
            queue.append(item)
        }
        render()
        if let window {
            window.makeKeyAndOrderFront(nil)
            window.orderFrontRegardless()
            NSApp.activate(ignoringOtherApps: true)
        }
        NSSound(named: "Pop")?.play()
    }

    func dismiss(id: String) {
        let before = queue.count
        queue.removeAll { $0.id == id }
        guard queue.count != before else { return }
        if queue.isEmpty {
            window?.orderOut(nil)
        } else {
            render()
        }
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        queue.removeAll()
        sender.orderOut(nil)
        return false
    }

    private func accept(_ item: Delivery, route: String) {
        guard let url = store.resolveReceiveDestination(for: item) else { return }
        dismiss(id: item.id)
        onOpenTransfers()
        store.startReceive(item, route: route, destination: url)
    }

    private func reject(_ item: Delivery) {
        dismiss(id: item.id)
        store.cancelOffer(item.id)
    }

    private func saveLocationNote() -> String {
        if store.defaultSaveFolder.isEmpty {
            return "选择接收方式后需要选择保存位置；直连失败不会自动切换公网中转。"
        }
        if !store.isSaveFolderValid {
            return "默认保存目录当前不可用，接受后将提示另存；直连失败不会自动切换公网中转。"
        }
        return "将保存至「\(store.saveFolderDisplayName)」（不覆盖同名文件）；直连失败不会自动切换公网中转。"
    }

    private func render() {
        guard let current = queue.first else { return }
        let root = IncomingOfferView(
            item: current,
            remainingCount: queue.count,
            saveLocationNote: saveLocationNote(),
            onAcceptLan: { [weak self] in self?.accept(current, route: "lan") },
            onAcceptRelay: { [weak self] in self?.accept(current, route: "relay") },
            onReject: { [weak self] in self?.reject(current) },
            onLater: { [weak self] in
                self?.dismiss(id: current.id)
            }
        )

        if let window, let hosting = window.contentViewController as? NSHostingController<IncomingOfferView> {
            hosting.rootView = root
            return
        }

        let hosting = NSHostingController(rootView: root)
        let win = NSWindow(contentViewController: hosting)
        win.title = "收到文件请求"
        win.styleMask = [.titled, .closable]
        win.titlebarAppearsTransparent = false
        win.titleVisibility = .visible
        win.isMovable = true
        win.isMovableByWindowBackground = false
        win.level = .floating
        win.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        win.setContentSize(NSSize(width: 460, height: 222))
        win.isReleasedWhenClosed = false
        win.delegate = self
        win.center()
        self.window = win
    }
}

private func offerFileSymbol(for name: String) -> String {
    let ext = (name as NSString).pathExtension.lowercased()
    switch ext {
    case "mp4", "mov", "mkv", "avi", "webm", "m4v": return "film"
    case "jpg", "jpeg", "png", "webp", "heic", "gif": return "photo"
    case "zip", "rar", "7z", "tar", "gz": return "archivebox"
    default: return "doc.text"
    }
}

private struct IncomingOfferView: View {
    let item: Delivery
    let remainingCount: Int
    let saveLocationNote: String
    let onAcceptLan: () -> Void
    let onAcceptRelay: () -> Void
    let onReject: () -> Void
    let onLater: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 9, style: .continuous)
                        .fill(RelayPalette.tealSoft)
                        .frame(width: 30, height: 30)
                    Image(systemName: "arrow.down.circle")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(RelayPalette.teal)
                }
                Text("\(item.device) 想发送文件")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundStyle(RelayPalette.ink)
                Spacer()
                if remainingCount > 1 {
                    RelayPill(
                        text: "+\(remainingCount - 1)",
                        foreground: RelayPalette.teal,
                        background: RelayPalette.tealSoft,
                        monospaced: true
                    )
                }
            }

            HStack(spacing: 12) {
                ZStack {
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(RelayPalette.surfaceMuted)
                        .frame(width: 40, height: 40)
                    Image(systemName: offerFileSymbol(for: item.safeFileName))
                        .font(.system(size: 17, weight: .medium))
                        .foregroundStyle(RelayPalette.teal)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(item.safeFileName)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(RelayPalette.ink)
                        .lineLimit(1)
                    Text(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .binary))
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(RelayPalette.inkSecondary)
                }
                Spacer(minLength: 8)
                if item.host != nil {
                    RelayPill(
                        text: item.supportsLan2 ? "局域网加密直连" : "局域网兼容模式",
                        systemImage: "lock.fill",
                        foreground: RelayPalette.green,
                        background: RelayPalette.greenSoft
                    )
                } else {
                    RelayPill(
                        text: "公网中转",
                        foreground: RelayPalette.amber,
                        background: RelayPalette.amberSoft
                    )
                }
            }
            .padding(12)
            .background(RelayPalette.surface, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 12, style: .continuous)
                    .stroke(RelayPalette.border, lineWidth: 1)
            )

            Text(saveLocationNote)
                .font(.caption)
                .foregroundStyle(RelayPalette.inkSecondary)

            HStack(spacing: 10) {
                Button("拒绝", action: onReject)
                    .buttonStyle(RelayDestructiveButtonStyle())
                Button("稍后处理", action: onLater)
                    .buttonStyle(.plain)
                    .font(.callout.weight(.medium))
                    .foregroundStyle(RelayPalette.inkSecondary)
                    .padding(.horizontal, 6)
                Spacer()
                Button("中转接收", action: onAcceptRelay)
                    .buttonStyle(RelaySecondaryButtonStyle())
                if item.host != nil {
                    Button("局域网接收", action: onAcceptLan)
                        .buttonStyle(RelayPrimaryButtonStyle())
                }
            }
        }
        .padding(18)
        .frame(width: 460)
        .background(RelayPalette.canvas)
    }
}
