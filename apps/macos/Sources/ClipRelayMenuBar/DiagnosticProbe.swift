import AppKit
import Foundation
import ClipRelayCore

/// 调试/验收用：不启动 UI，直接跑一次 CLI 并打印解析结果。
/// 用法：ClipRelayMenuBar --probe-status / --probe-history
enum DiagnosticProbe {
    enum Mode {
        case status
        case history
        case dumpMenu
        case showMenu
    }

    static func requestedMode(from arguments: [String]) -> Mode? {
        if arguments.contains("--probe-status") { return .status }
        if arguments.contains("--probe-history") { return .history }
        if arguments.contains("--dump-menu") { return .dumpMenu }
        if arguments.contains("--show-menu") { return .showMenu }
        return nil
    }

    static func waitSeconds(from arguments: [String]) -> TimeInterval {
        guard let index = arguments.firstIndex(of: "--wait"), arguments.count > index + 1,
              let value = TimeInterval(arguments[index + 1]) else {
            return 1.5
        }
        return value
    }

    static func run(_ mode: Mode) {
        let path = CLILocator.resolveDefault()
        print("cli=\(path ?? "missing")")

        let client = CLIClient(executablePath: path, timeout: 3.0)
        let semaphore = DispatchSemaphore(value: 0)

        Task {
            switch mode {
            case .status:
                let outcome = await client.run(["status", "--json"])
                switch outcome {
                case .success(let data):
                    do {
                        let status = try StatusDecoder.decode(data)
                        print("state=\(status.state) paused=\(status.paused) device=\(status.device)")
                        print("line=\(status.statusLine)")
                        print("tint=\(status.tint.rawValue)")
                    } catch {
                        print("decode_error=\(error)")
                        print("line=未运行")
                        print("tint=gray")
                    }
                case .failure(let error):
                    print("cli_error=\(error)")
                    print("line=\(path == nil ? "CLI 未安装" : "未运行")")
                    print("tint=gray")
                }
            case .dumpMenu, .showMenu:
                break
            case .history:
                let outcome = await client.run(["history", "--json", "--limit", "3"])
                switch outcome {
                case .success(let data):
                    let events = (try? HistoryDecoder.decode(data)) ?? []
                    for (index, line) in HistoryFormatter.lines(for: events, limit: 3).enumerated() {
                        print("history[\(index)]=\(line)")
                    }
                case .failure(let error):
                    print("cli_error=\(error)")
                }
            }
            semaphore.signal()
        }

        semaphore.wait()
        exit(0)
    }

    /// 真的弹出菜单，方便外部截图验收。
    @MainActor
    static func showMenu(wait seconds: TimeInterval) {
        let application = NSApplication.shared
        application.setActivationPolicy(.accessory)
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        let controller = MenuController(statusItem: item)
        controller.start()
        if let menu = item.menu {
            controller.menuWillOpen(menu)
        }
        RunLoop.main.run(until: Date().addingTimeInterval(seconds))
        guard let menu = item.menu else { exit(1) }
        menu.popUp(positioning: nil, at: NSPoint(x: 760, y: 420), in: nil)
        exit(0)
    }

    /// 构建真实菜单树并打印，用来在无人值守环境里验证菜单结构。
    @MainActor
    static func dumpMenu(wait seconds: TimeInterval) {
        let application = NSApplication.shared
        application.setActivationPolicy(.accessory)
        let item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        let controller = MenuController(statusItem: item)
        controller.start()
        if let menu = item.menu {
            // 和真实打开菜单一样：触发一次 history 拉取（菜单关闭时不拉）。
            controller.menuWillOpen(menu)
        }
        RunLoop.main.run(until: Date().addingTimeInterval(seconds))
        guard let menu = item.menu else {
            print("menu=missing")
            exit(1)
        }
        print("tooltip=\(item.button?.toolTip ?? "nil")")
        dump(menu: menu, depth: 0)
        exit(0)
    }

    static func dump(menu: NSMenu, depth: Int) {
        let indent = String(repeating: "  ", count: depth)
        for item in menu.items {
            if item.isSeparatorItem {
                print(indent + "---")
                continue
            }
            var flags: [String] = []
            if !item.isEnabled { flags.append("disabled") }
            if item.isHidden { flags.append("hidden") }
            if item.state == NSControl.StateValue.on { flags.append("on") }
            let suffix = flags.isEmpty ? "" : " [" + flags.joined(separator: ",") + "]"
            print(indent + "- " + item.title + suffix)
            if let submenu = item.submenu {
                dump(menu: submenu, depth: depth + 1)
            }
        }
    }
}
