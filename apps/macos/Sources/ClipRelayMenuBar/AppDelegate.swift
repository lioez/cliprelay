import AppKit
import ClipRelayCore

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem?
    private var store: AppStore?
    private var windowController: MainWindowController?
    private var menuController: MenuController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let appStore = AppStore()
        self.store = appStore

        let mainWindow = MainWindowController(store: appStore)
        self.windowController = mainWindow

        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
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

    func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        if !flag {
            windowController?.show(tab: nil)
        }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }
}
