import AppKit
import ClipRelayCore

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem?
    private var menuController: MenuController?

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSApp.setActivationPolicy(.accessory)
        AppLog.app.info(
            "launched activationPolicy=\(NSApp.activationPolicy().rawValue, privacy: .public) cli=\(CLILocator.resolveDefault() ?? "missing", privacy: .public)"
        )

        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        item.button?.image = StatusIcon.image(for: .gray)
        item.button?.toolTip = "剪贴桥"
        statusItem = item

        let controller = MenuController(statusItem: item)
        menuController = controller
        controller.start()
        AppLog.app.info("status item ready")
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }
}
