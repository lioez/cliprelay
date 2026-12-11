import AppKit
import ClipRelayCore

/// Executable target 入口：LSUIElement + .accessory 双保险，确保没有 Dock 图标。
@main
struct ClipRelayMenuBarApp {
    @MainActor
    static func main() {
        if let mode = DiagnosticProbe.requestedMode(from: CommandLine.arguments) {
            switch mode {
            case .dumpMenu:
                let wait = DiagnosticProbe.waitSeconds(from: CommandLine.arguments)
                DiagnosticProbe.dumpMenu(wait: wait)
            case .showMenu:
                let wait = DiagnosticProbe.waitSeconds(from: CommandLine.arguments)
                DiagnosticProbe.showMenu(wait: wait)
            case .status, .history:
                DiagnosticProbe.run(mode)
            }
            return
        }

        let application = NSApplication.shared
        let delegate = AppDelegate()
        application.delegate = delegate
        application.run()
    }
}
