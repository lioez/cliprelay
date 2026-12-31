import AppKit
import ClipRelayCore

/// NSStatusItem 极简分组菜单（方案 B）：零 SwiftUI 弹窗开销、毫秒级响应，
/// 保留清晰的状态指示、最近 3 条可点击复制记录、快捷键 ⌘O 与克制的危险项着色。
@MainActor
final class MenuController: NSObject, NSMenuDelegate {
    private let statusItem: NSStatusItem
    private let store: AppStore
    private let onOpenWindow: (DashboardTab?) -> Void

    private let menu = NSMenu()
    private let statusLineItem = NSMenuItem(title: "正在连接后台…", action: nil, keyEquivalent: "")
    private let pauseItem = NSMenuItem(title: "暂停同步", action: nil, keyEquivalent: "")
    private let recentHeaderItem = NSMenuItem(title: "最近同步", action: nil, keyEquivalent: "")
    private let historySlots: [NSMenuItem]
    private var slotEvents: [SyncEvent?] = [nil, nil, nil]
    private let historyEmptyItem = NSMenuItem(title: "暂无同步记录", action: nil, keyEquivalent: "")
    private let historyUnavailableItem = NSMenuItem(title: "后台内核未运行", action: nil, keyEquivalent: "")
    private lazy var transfersMenuItem: NSMenuItem = makeItem("文件传输…", #selector(openTransfersTab), icon: "arrow.up.arrow.down.circle")

    init(
        statusItem: NSStatusItem,
        store: AppStore? = nil,
        onOpenWindow: ((DashboardTab?) -> Void)? = nil
    ) {
        self.statusItem = statusItem
        self.store = store ?? AppStore()
        self.onOpenWindow = onOpenWindow ?? { _ in }
        self.historySlots = (0..<3).map { _ in NSMenuItem(title: "", action: nil, keyEquivalent: "") }
        super.init()

        statusLineItem.isEnabled = false
        recentHeaderItem.isEnabled = false
        recentHeaderItem.attributedTitle = NSAttributedString(
            string: "最近同步（点击复制）",
            attributes: [
                .font: NSFont.systemFont(ofSize: 11, weight: .semibold),
                .foregroundColor: NSColor.secondaryLabelColor,
            ]
        )

        for (index, slot) in historySlots.enumerated() {
            slot.tag = index
            slot.target = self
            slot.action = #selector(copyHistorySlot(_:))
            slot.isEnabled = true
            slot.isHidden = true
        }
        historyEmptyItem.isEnabled = false
        historyUnavailableItem.isEnabled = false
        historyUnavailableItem.isHidden = true

        buildMenu()
        statusItem.menu = menu
        self.store.onStatusChange = { [weak self] in
            self?.applyAll()
        }
        applyAll()
    }

    func start() {
        store.startPolling()
    }

    private func makeItem(_ title: String, _ action: Selector, key: String = "", icon: String? = nil) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
        item.target = self
        item.isEnabled = true
        if let icon, let image = NSImage(systemSymbolName: icon, accessibilityDescription: title) {
            image.isTemplate = true
            item.image = image
        }
        return item
    }

    private func buildMenu() {
        menu.autoenablesItems = false
        menu.delegate = self
        menu.minimumWidth = 286
        menu.removeAllItems()

        menu.addItem(statusLineItem)

        pauseItem.action = #selector(togglePause)
        pauseItem.target = self
        pauseItem.isEnabled = false
        menu.addItem(pauseItem)

        menu.addItem(NSMenuItem.separator())
        menu.addItem(recentHeaderItem)
        for slot in historySlots {
            menu.addItem(slot)
        }
        menu.addItem(historyEmptyItem)
        menu.addItem(historyUnavailableItem)

        menu.addItem(NSMenuItem.separator())
        menu.addItem(makeItem("打开主界面", #selector(openDashboard), key: "o", icon: "macwindow"))
        menu.addItem(transfersMenuItem)
        menu.addItem(makeItem("房间与二维码…", #selector(openRoomTab), icon: "qrcode"))
        menu.addItem(makeItem("故障日志…", #selector(openFaultsTab), icon: "exclamationmark.triangle"))
        menu.addItem(makeItem("设置…", #selector(openSettingsTab), icon: "gearshape"))

        menu.addItem(NSMenuItem.separator())
        menu.addItem(makeItem("进入轻量模式", #selector(enterLightweightMode), icon: "leaf"))
        menu.addItem(makeItem("重启后台内核", #selector(restartKernel), icon: "arrow.clockwise"))

        let quitItem = makeItem("停止后台并退出", #selector(stopAndQuit))
        quitItem.attributedTitle = NSAttributedString(
            string: "停止后台并退出",
            attributes: [
                .font: NSFont.menuFont(ofSize: 0),
                .foregroundColor: RelayPalette.adaptiveNSColor(0xB42318, 0xFF8A80),
            ]
        )
        menu.addItem(quitItem)
    }

    func menuWillOpen(_ menu: NSMenu) {
        Task { @MainActor [weak self] in
            await self?.store.refreshFast()
        }
    }

    private func applyAll() {
        statusLineItem.attributedTitle = makeStatusAttributedTitle(
            text: store.statusLine,
            tint: store.statusTint
        )
        statusItem.button?.image = StatusIcon.image(for: store.statusTint)
        statusItem.button?.toolTip = "剪贴桥 · \(store.statusLine)"

        let isPaused = (store.status?.phase == .paused)
        pauseItem.title = isPaused ? "恢复同步" : "暂停同步"
        pauseItem.state = isPaused ? .on : .off
        pauseItem.isEnabled = (store.status != nil)

        transfersMenuItem.isHidden = !store.transfersEnabled
        transfersMenuItem.title = store.pendingFiles > 0 ? "文件传输（\(store.pendingFiles) 待接收）…" : "文件传输…"

        if !store.historyAvailable {
            slotEvents = [nil, nil, nil]
            for slot in historySlots { slot.isHidden = true }
            historyEmptyItem.isHidden = true
            historyUnavailableItem.isHidden = false
            return
        }

        let events = Array(store.history.prefix(3))
        for (index, slot) in historySlots.enumerated() {
            if index < events.count {
                let event = events[index]
                slotEvents[index] = event
                slot.attributedTitle = makeHistoryAttributedTitle(event)
                slot.image = makeHistoryIcon(event.kind)
                slot.isEnabled = (event.kind == "text" && !event.preview.isEmpty)
                slot.isHidden = false
            } else {
                slotEvents[index] = nil
                slot.isHidden = true
            }
        }
        historyEmptyItem.isHidden = !events.isEmpty
        historyUnavailableItem.isHidden = true
    }

    private func makeStatusAttributedTitle(text: String, tint: StatusTint) -> NSAttributedString {
        let result = NSMutableAttributedString()
        let dotColor = StatusIcon.color(for: tint)
        result.append(NSAttributedString(
            string: "● ",
            attributes: [
                .font: NSFont.systemFont(ofSize: 10, weight: .bold),
                .foregroundColor: dotColor,
            ]
        ))
        result.append(NSAttributedString(
            string: text,
            attributes: [
                .font: NSFont.systemFont(ofSize: 13, weight: .semibold),
                .foregroundColor: NSColor.labelColor,
            ]
        ))
        if store.status != nil {
            result.append(NSAttributedString(
                string: "   端到端加密",
                attributes: [
                    .font: NSFont.systemFont(ofSize: 11, weight: .medium),
                    .foregroundColor: RelayPalette.adaptiveNSColor(0x036A71, 0x81D8D6),
                ]
            ))
        }
        return result
    }

    private func makeHistoryAttributedTitle(_ event: SyncEvent) -> NSAttributedString {
        let clock = HistoryFormatter.clockString(event.ts, timeZone: .current)
        let detail: String
        if let error = event.error, !error.isEmpty {
            detail = "同步失败"
        } else if event.kind == "image" {
            detail = "图片 · " + HistoryFormatter.bytesLabel(event.bytes)
        } else {
            detail = HistoryFormatter.truncate(event.preview, limit: 20)
        }

        let result = NSMutableAttributedString()
        result.append(NSAttributedString(
            string: detail.isEmpty ? "(空)" : detail,
            attributes: [
                .font: NSFont.menuFont(ofSize: 12.5),
                .foregroundColor: NSColor.labelColor,
            ]
        ))
        var meta = "  \(clock)"
        if let device = event.device, !device.isEmpty {
            meta += " · \(device)"
        }
        result.append(NSAttributedString(
            string: meta,
            attributes: [
                .font: NSFont.monospacedDigitSystemFont(ofSize: 11, weight: .regular),
                .foregroundColor: NSColor.secondaryLabelColor,
            ]
        ))
        return result
    }

    private func makeHistoryIcon(_ kind: String) -> NSImage? {
        let symbol = (kind == "image") ? "photo" : "doc.text"
        guard let image = NSImage(systemSymbolName: symbol, accessibilityDescription: kind) else { return nil }
        image.isTemplate = true
        return image
    }

    @objc private func copyHistorySlot(_ sender: NSMenuItem) {
        let idx = sender.tag
        guard idx >= 0, idx < slotEvents.count, let event = slotEvents[idx] else { return }
        if event.kind == "text", !event.preview.isEmpty {
            store.copyToPasteboard(event.preview)
        }
    }

    @objc private func openDashboard() {
        onOpenWindow(.overview)
    }

    @objc private func openTransfersTab() {
        onOpenWindow(.transfers)
    }

    @objc private func openRoomTab() {
        onOpenWindow(.room)
    }

    @objc private func openFaultsTab() {
        onOpenWindow(.faults)
    }

    @objc private func openSettingsTab() {
        onOpenWindow(.settings)
    }

    @objc private func togglePause() {
        Task { @MainActor [weak self] in
            await self?.store.togglePause()
        }
    }

    @objc private func enterLightweightMode() {
        Task { @MainActor [weak self] in
            await self?.store.enterLightweightMode()
        }
    }

    @objc private func restartKernel() {
        Task { @MainActor [weak self] in
            await self?.store.restartKernel()
        }
    }

    @objc private func stopAndQuit() {
        Task { @MainActor [weak self] in
            await self?.store.stopKernelAndQuit()
        }
    }
}
