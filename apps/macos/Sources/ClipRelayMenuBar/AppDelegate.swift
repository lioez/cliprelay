import AppKit
import ClipRelayCore

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem?
    private var store: AppStore?
    private var windowController: MainWindowController?
    private var incomingPanel: IncomingTransferPanelController?
    private var menuController: MenuController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        installMainMenu()
        let appStore = AppStore()
        self.store = appStore

        let mainWindow = MainWindowController(store: appStore)
        self.windowController = mainWindow

        let incoming = IncomingTransferPanelController(store: appStore) { [weak mainWindow] in
            mainWindow?.show(tab: .transfers)
        }
        self.incomingPanel = incoming
        appStore.onIncomingOffer = { [weak incoming] item in
            incoming?.show(item: item)
        }
        appStore.onOfferGone = { [weak incoming] id in
            incoming?.dismiss(id: id)
        }
        appStore.onOpenTransferUI = { [weak mainWindow] in
            mainWindow?.show(tab: .transfers)
        }

        NSApp.servicesProvider = self
        NSUpdateDynamicServices()

        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.autosaveName = "ClipRelayStatusItem"
        item.isVisible = true
        item.button?.image = StatusIcon.image(for: .gray)
        item.button?.toolTip = "剪贴桥"
        self.statusItem = item

        let controller = MenuController(statusItem: item, store: appStore) { [weak mainWindow] tab in
            mainWindow?.show(tab: tab)
        }
        self.menuController = controller
        controller.start()

        AppLog.app.info(
            "launched cli=\(appStore.cliPath ?? "missing", privacy: .public)"
        )

        if CommandLine.arguments.contains("--background") {
            NSApp.setActivationPolicy(.accessory)
        } else {
            mainWindow.show(tab: .overview)
        }
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        guard let appStore = store else { return }
        for url in urls {
            if url.isFileURL {
                appStore.queueFileForSend(url)
                return
            }
            if url.scheme?.lowercased() == "cliprelay",
               url.host?.lowercased() == "send",
               let comps = URLComponents(url: url, resolvingAgainstBaseURL: false),
               let path = comps.queryItems?.first(where: { $0.name == "path" })?.value,
               !path.isEmpty {
                appStore.queueFileForSend(URL(fileURLWithPath: path))
                return
            }
        }
    }

    @objc func sendFileService(
        _ pboard: NSPasteboard,
        userData: String?,
        error: AutoreleasingUnsafeMutablePointer<NSString?>
    ) {
        guard let appStore = store else { return }
        if let urls = pboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL],
           let first = urls.first {
            appStore.queueFileForSend(first)
            return
        }
        if let names = pboard.propertyList(forType: NSPasteboard.PasteboardType("NSFilenamesPboardType")) as? [String],
           let first = names.first {
            appStore.queueFileForSend(URL(fileURLWithPath: first))
            return
        }
        error.pointee = "未找到可发送的文件路径" as NSString
    }

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if !flag {
            windowController?.show(tab: nil)
        }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }

    private func installMainMenu() {
        let mainMenu = NSMenu()

        // 应用菜单：剪贴桥
        let appMenuItem = NSMenuItem()
        let appMenu = NSMenu(title: "剪贴桥")
        appMenu.addItem(withTitle: "关于剪贴桥", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(NSMenuItem.separator())
        appMenu.addItem(withTitle: "隐藏剪贴桥", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        let hideOthers = NSMenuItem(title: "隐藏其他", action: #selector(NSApplication.hideOtherApplications(_:)), keyEquivalent: "h")
        hideOthers.keyEquivalentModifierMask = [.command, .option]
        appMenu.addItem(hideOthers)
        appMenu.addItem(withTitle: "全部显示", action: #selector(NSApplication.unhideAllApplications(_:)), keyEquivalent: "")
        appMenu.addItem(NSMenuItem.separator())
        appMenu.addItem(withTitle: "退出剪贴桥", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appMenuItem.submenu = appMenu
        mainMenu.addItem(appMenuItem)

        // 编辑菜单：确保输入框支持 ⌘C / ⌘V / ⌘X / ⌘A / ⌘Z
        let editMenuItem = NSMenuItem()
        let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "撤销", action: Selector(("undo:")), keyEquivalent: "z")
        let redo = NSMenuItem(title: "重做", action: Selector(("redo:")), keyEquivalent: "Z")
        redo.keyEquivalentModifierMask = [.command, .shift]
        editMenu.addItem(redo)
        editMenu.addItem(NSMenuItem.separator())
        editMenu.addItem(withTitle: "剪切", action: #selector(NSText.cut(_:)), keyEquivalent: "x")
        editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editMenuItem.submenu = editMenu
        mainMenu.addItem(editMenuItem)

        // 窗口菜单
        let windowMenuItem = NSMenuItem()
        let windowMenu = NSMenu(title: "窗口")
        windowMenu.addItem(withTitle: "关闭窗口", action: #selector(NSWindow.performClose(_:)), keyEquivalent: "w")
        windowMenu.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        windowMenu.addItem(withTitle: "缩放", action: #selector(NSWindow.performZoom(_:)), keyEquivalent: "")
        let fullScreen = NSMenuItem(title: "进入全屏幕", action: #selector(NSWindow.toggleFullScreen(_:)), keyEquivalent: "f")
        fullScreen.keyEquivalentModifierMask = [.command, .control]
        windowMenu.addItem(fullScreen)
        windowMenu.addItem(NSMenuItem.separator())
        windowMenu.addItem(withTitle: "前置全部窗口", action: #selector(NSApplication.arrangeInFront(_:)), keyEquivalent: "")
        windowMenuItem.submenu = windowMenu
        mainMenu.addItem(windowMenuItem)

        NSApp.mainMenu = mainMenu
        NSApp.windowsMenu = windowMenu
    }
}
