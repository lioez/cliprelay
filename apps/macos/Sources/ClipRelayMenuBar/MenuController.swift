import AppKit
import ClipRelayCore

/// NSStatusItem 的极速菜单栏控制器：直接读取 AppStore（127.0.0.1 HTTP 毫秒级刷新），
/// 复杂操作直接打开原生 SwiftUI 主界面，不卡顿、不套娃弹窗。
@MainActor
final class MenuController: NSObject, NSMenuDelegate {
    private let statusItem: NSStatusItem
    private let store: AppStore
    private let onOpenWindow: (DashboardTab?) -> Void

    private let menu = NSMenu()
    private let statusLineItem = NSMenuItem(title: "正在连接后台…", action: nil, keyEquivalent: "")
    private let historySlots: [NSMenuItem]
    private let historyEmptyItem = NSMenuItem(title: "暂无同步记录", action: nil, keyEquivalent: "")
    private let historyUnavailableItem = NSMenuItem(title: "后台内核未运行", action: nil, keyEquivalent: "")
    private let pauseItem = NSMenuItem(title: "暂停同步", action: nil, keyEquivalent: "")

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
        for slot in historySlots {
            slot.isEnabled = false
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

    private func makeItem(_ title: String, _ action: Selector, key: String = "") -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
        item.target = self
        item.isEnabled = true
        return item
    }

    private func buildMenu() {
        menu.autoenablesItems = false
        menu.delegate = self
        menu.removeAllItems()

        menu.addItem(statusLineItem)
        for slot in historySlots {
            menu.addItem(slot)
        }
        menu.addItem(historyEmptyItem)
        menu.addItem(historyUnavailableItem)
        menu.addItem(NSMenuItem.separator())

        menu.addItem(makeItem("打开主界面", #selector(openDashboard), key: "o"))

        pauseItem.action = #selector(togglePause)
        pauseItem.target = self
        pauseItem.isEnabled = false
        menu.addItem(pauseItem)

        menu.addItem(makeItem("房间与二维码…", #selector(openRoomTab)))
        menu.addItem(makeItem("故障日志…", #selector(openFaultsTab)))
        menu.addItem(makeItem("设置…", #selector(openSettingsTab)))
        menu.addItem(NSMenuItem.separator())

        menu.addItem(makeItem("进入轻量模式（后台继续同步）", #selector(enterLightweightMode)))
        menu.addItem(makeItem("重启后台内核", #selector(restartKernel)))
        menu.addItem(NSMenuItem.separator())
        menu.addItem(makeItem("停止后台并退出", #selector(stopAndQuit)))
    }

    func menuWillOpen(_ menu: NSMenu) {
        Task { @MainActor [weak self] in
            await self?.store.refreshFast()
        }
    }

    private func applyAll() {
        statusLineItem.title = store.statusLine
        statusItem.button?.image = StatusIcon.image(for: store.statusTint)
        statusItem.button?.toolTip = "剪贴桥 · \(store.statusLine)"

        pauseItem.title = (store.status?.phase == .paused) ? "恢复同步" : "暂停同步"
        pauseItem.isEnabled = (store.status != nil)

        if !store.historyAvailable {
            for slot in historySlots { slot.isHidden = true }
            historyEmptyItem.isHidden = true
            historyUnavailableItem.isHidden = false
            return
        }

        let lines = HistoryFormatter.lines(for: store.history, limit: 3)
        for (index, slot) in historySlots.enumerated() {
            if index < lines.count {
                slot.title = lines[index]
                slot.isHidden = false
            } else {
                slot.isHidden = true
            }
        }
        historyEmptyItem.isHidden = !lines.isEmpty
        historyUnavailableItem.isHidden = true
    }

    @objc private func openDashboard() {
        onOpenWindow(.overview)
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
