import AppKit
import ClipRelayCore

/// NSStatusItem 的菜单构建与刷新。所有数据只来自 cliprelay CLI。
@MainActor
final class MenuController: NSObject, NSMenuDelegate {
    private let statusItem: NSStatusItem
    private let cli: CLIClient
    private let cliMissing: Bool

    private let menu = NSMenu()
    private let copyMenu = NSMenu()
    private let configMenu = NSMenu()
    private let sizeMenu = NSMenu()

    private var timer: Timer?
    private var statusRefreshInFlight = false
    private var configRefreshInFlight = false

    private var status: AgentStatus?
    private var statusFailed = false
    private var config = AgentConfig()

    private let statusLineItem = NSMenuItem(title: "正在读取状态…", action: nil, keyEquivalent: "")
    private let historySlots: [NSMenuItem]
    private let historyEmptyItem = NSMenuItem(title: "暂无同步记录", action: nil, keyEquivalent: "")
    private let historyUnavailableItem = NSMenuItem(title: "同步记录不可用", action: nil, keyEquivalent: "")
    private let pauseItem = NSMenuItem(title: "暂停同步", action: nil, keyEquivalent: "")
    private let deviceItem = NSMenuItem(title: "设备名…", action: nil, keyEquivalent: "")
    private let imagesItem = NSMenuItem(title: "图片同步", action: nil, keyEquivalent: "")
    private let loginItem = NSMenuItem(title: "开机自启", action: nil, keyEquivalent: "")

    private let logPath: String = {
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return (home as NSString).appendingPathComponent("Library/Logs/cliprelay.err.log")
    }()


    init(statusItem: NSStatusItem) {
        self.statusItem = statusItem
        self.historySlots = (0..<3).map { _ in NSMenuItem(title: "", action: nil, keyEquivalent: "") }
        let resolvedPath = CLILocator.resolveDefault()
        self.cli = CLIClient(executablePath: resolvedPath, timeout: 3.0)
        self.cliMissing = (resolvedPath == nil)
        super.init()

        AppLog.ui.info("CLI path = \(resolvedPath ?? "missing", privacy: .public)")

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
        applyAll()
    }

    // MARK: - 生命周期

    func start() {
        refreshStatus()
        refreshConfig()
        let timer = Timer(timeInterval: 2.0, target: self, selector: #selector(onTick), userInfo: nil, repeats: true)
        RunLoop.main.add(timer, forMode: .common)
        self.timer = timer
    }

    @objc private func onTick() {
        refreshStatus()
    }

    // MARK: - 菜单结构

    private func makeItem(_ title: String, _ action: Selector) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: "")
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

        pauseItem.action = #selector(togglePause)
        pauseItem.target = self
        pauseItem.isEnabled = false
        menu.addItem(pauseItem)
        menu.addItem(NSMenuItem.separator())

        let copyItem = NSMenuItem(title: "复制连接信息", action: nil, keyEquivalent: "")
        copyItem.isEnabled = true
        copyItem.submenu = copyMenu
        menu.addItem(copyItem)

        let configItem = NSMenuItem(title: "配置", action: nil, keyEquivalent: "")
        configItem.isEnabled = true
        configItem.submenu = configMenu
        menu.addItem(configItem)

        menu.addItem(NSMenuItem.separator())
        menu.addItem(makeItem("房间与设备", #selector(showManagedRoom)))
        menu.addItem(makeItem("退出房间", #selector(leaveManagedRoom)))
        menu.addItem(makeItem("打开日志", #selector(openLog)))
        menu.addItem(makeItem("本机故障日志", #selector(openLocalFaults)))
        menu.addItem(makeItem("当前房间故障日志", #selector(openRoomFaults)))
        menu.addItem(makeItem("重启后台服务", #selector(restartService)))
        menu.addItem(NSMenuItem.separator())
        menu.addItem(makeItem("退出", #selector(quit)))

        buildCopyMenu()
        buildConfigMenu()
    }

    private func buildCopyMenu() {
        copyMenu.autoenablesItems = false
        copyMenu.removeAllItems()
        let entries: [(String, Selector)] = [
            ("连接地址", #selector(copyAddress)),
        ]
        for (title, selector) in entries {
            let item = makeItem(title, selector)
            item.isEnabled = false
            copyMenu.addItem(item)
        }
    }

    private func buildConfigMenu() {
        configMenu.autoenablesItems = false
        configMenu.removeAllItems()

        deviceItem.action = #selector(renameDevice)
        deviceItem.target = self
        deviceItem.isEnabled = false
        configMenu.addItem(deviceItem)

        imagesItem.action = #selector(toggleImages)
        imagesItem.target = self
        imagesItem.isEnabled = false
        configMenu.addItem(imagesItem)

        let sizeParent = NSMenuItem(title: "大小上限", action: nil, keyEquivalent: "")
        sizeParent.isEnabled = true
        sizeMenu.autoenablesItems = false
        sizeMenu.removeAllItems()
        for mib in SizeLimits.allMiB {
            let item = NSMenuItem(title: "\(mib) MiB", action: #selector(setSizeLimit(_:)), keyEquivalent: "")
            item.target = self
            item.tag = mib
            item.isEnabled = false
            sizeMenu.addItem(item)
        }
        sizeParent.submenu = sizeMenu
        configMenu.addItem(sizeParent)

        loginItem.action = #selector(toggleLaunchAtLogin)
        loginItem.target = self
        loginItem.isEnabled = true
        configMenu.addItem(loginItem)
    }

    // MARK: - 菜单代理

    func menuWillOpen(_ menu: NSMenu) {
        refreshStatus()
        refreshConfig()
        fetchHistory()
    }

    // MARK: - 刷新

    private func refreshStatus() {
        guard !cliMissing, !statusRefreshInFlight else { return }
        statusRefreshInFlight = true
        let cli = self.cli
        Task { @MainActor [weak self] in
            let outcome = await cli.run(["status", "--json"])
            guard let self else { return }
            self.statusRefreshInFlight = false
            switch outcome {
            case .success(let data):
                do {
                    self.status = try StatusDecoder.decode(data)
                    self.statusFailed = false
                } catch {
                    AppLog.fault("cli_response_invalid")
                    AppLog.cli.error("status decode failed: \(String(describing: error), privacy: .public)")
                    self.status = nil
                    self.statusFailed = true
                }
            case .failure(let error):
                AppLog.fault("cli_request_failed")
                AppLog.cli.error("status failed: \(String(describing: error), privacy: .public)")
                self.status = nil
                self.statusFailed = true
            }
            self.applyStatusLine()
            self.applyCopyItems()
            self.applyConfigItems()
        }
    }

    private func refreshConfig() {
        guard !cliMissing, !configRefreshInFlight else { return }
        configRefreshInFlight = true
        let cli = self.cli
        Task { @MainActor [weak self] in
            let outcome = await cli.run(["config", "show"])
            guard let self else { return }
            self.configRefreshInFlight = false
            switch outcome {
            case .success(let data):
                self.config = ConfigOutputParser.parse(String(decoding: data, as: UTF8.self))
                self.applyConfigItems()
            case .failure(let error):
                AppLog.fault("cli_request_failed")
                AppLog.cli.error("config show failed: \(String(describing: error), privacy: .public)")
            }
        }
    }

    private func fetchHistory() {
        guard !cliMissing else {
            applyHistory(nil)
            return
        }
        let cli = self.cli
        Task { @MainActor [weak self] in
            let outcome = await cli.run(["history", "--json", "--limit", "3"])
            guard let self else { return }
            switch outcome {
            case .success(let data):
                do {
                    let events = try HistoryDecoder.decode(data)
                    self.applyHistory(events)
                } catch {
                    AppLog.fault("cli_response_invalid")
                    AppLog.cli.error("history decode failed: \(String(describing: error), privacy: .public)")
                    self.applyHistory(nil)
                }
            case .failure(let error):
                AppLog.fault("cli_request_failed")
                AppLog.cli.error("history failed: \(String(describing: error), privacy: .public)")
                self.applyHistory(nil)
            }
        }
    }

    private func runCommand(_ arguments: [String], refreshConfig: Bool = false) {
        guard !cliMissing else { return }
        let cli = self.cli
        Task { @MainActor [weak self] in
            let outcome = await cli.run(arguments)
            if let error = outcome.error {
                AppLog.fault("cli_request_failed")
                AppLog.cli.error("\(arguments.joined(separator: " ")) failed: \(String(describing: error), privacy: .public)")
            }
            try? await Task.sleep(nanoseconds: 250_000_000)
            guard let self else { return }
            self.refreshStatus()
            if refreshConfig {
                self.refreshConfig()
            }
        }
    }

    // MARK: - 界面更新

    private func applyAll() {
        applyStatusLine()
        applyCopyItems()
        applyConfigItems()
    }

    private func applyStatusLine() {
        let line: String
        if cliMissing {
            line = "CLI 未安装"
        } else if let status {
            line = status.statusLine
        } else {
            line = "未运行"
        }
        statusLineItem.title = line

        let tint: StatusTint = cliMissing ? .gray : (status?.tint ?? .gray)
        if let image = StatusIcon.image(for: tint) {
            image.isTemplate = false
            statusItem.button?.image = image
        }
        statusItem.button?.toolTip = "剪贴桥 — \(line)"
        statusItem.button?.setAccessibilityLabel("剪贴桥 \(line)")

        let paused = (status?.phase == .paused)
        pauseItem.title = paused ? "恢复同步" : "暂停同步"
        pauseItem.isEnabled = !cliMissing && status != nil
    }

    private func applyCopyItems() {
        copyMenu.items.first?.isEnabled = status?.server != nil
    }

    private func applyConfigItems() {
        deviceItem.isEnabled = !cliMissing
        imagesItem.state = (config.images == true) ? .on : .off
        imagesItem.isEnabled = !cliMissing

        for item in sizeMenu.items {
            let bytes = item.tag * 1024 * 1024
            item.state = (config.maxBytes == bytes) ? .on : .off
            item.isEnabled = !cliMissing
        }

        loginItem.state = LaunchAtLogin.isEnabled ? .on : .off
        loginItem.isEnabled = true
    }

    private func applyHistory(_ events: [SyncEvent]?) {
        guard let events else {
            for slot in historySlots {
                slot.isHidden = true
            }
            historyEmptyItem.isHidden = true
            historyUnavailableItem.isHidden = false
            return
        }

        let lines = HistoryFormatter.lines(for: events, limit: 3)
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

    // MARK: - 动作

    @objc private func togglePause() {
        let resume = (status?.phase == .paused)
        runCommand([resume ? "resume" : "pause"])
    }

    private func copyToPasteboard(_ string: String, label: String) {
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(string, forType: .string)
        AppLog.ui.info("copied \(label, privacy: .public)")
    }

    @objc private func copyAddress() {
        guard let address = status?.server else { return }
        copyToPasteboard(address, label: "address")
    }

    @objc private func renameDevice() {
        NSApp.activate(ignoringOtherApps: true)
        let alert = NSAlert()
        alert.messageText = "设备名"
        alert.informativeText = "这个设备在同步网络里显示的名字。"
        alert.alertStyle = .informational

        let field = NSTextField(frame: NSRect(x: 0, y: 0, width: 260, height: 24))
        field.stringValue = status?.device ?? config.device ?? ""
        field.placeholderString = "desktop"
        field.isEditable = true
        field.isBezeled = true
        field.bezelStyle = .roundedBezel
        alert.accessoryView = field

        alert.addButton(withTitle: "保存")
        alert.addButton(withTitle: "取消")
        alert.window.initialFirstResponder = field

        guard alert.runModal() == .alertFirstButtonReturn else { return }
        let name = field.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty else { return }
        runConfigSet(device: name)
    }

    @objc private func toggleImages() {
        let next = !(config.images ?? false)
        runConfigSet(images: next)
    }

    @objc private func setSizeLimit(_ sender: NSMenuItem) {
        let bytes = sender.tag * 1024 * 1024
        runConfigSet(maxBytes: bytes)
    }

    private func runConfigSet(device: String? = nil, images: Bool? = nil, maxBytes: Int? = nil) {
        guard !cliMissing else { return }
        let arguments = ConfigSetArgs.build(device: device, images: images, maxBytes: maxBytes, merge: config)
        runCommand(arguments, refreshConfig: true)
    }

    @objc private func toggleLaunchAtLogin() {
        LaunchAtLogin.setEnabled(!LaunchAtLogin.isEnabled)
        loginItem.state = LaunchAtLogin.isEnabled ? .on : .off
    }

    @objc private func openLog() {
        let fileManager = FileManager.default
        if !fileManager.fileExists(atPath: logPath) {
            fileManager.createFile(atPath: logPath, contents: Data(), attributes: nil)
        }
        NSWorkspace.shared.open(URL(fileURLWithPath: logPath))
    }

    @objc private func openLocalFaults() {
        try? AppLog.makeJournalDirectory()
        NSWorkspace.shared.open(AppLog.journalDirectory)
    }

    @objc private func openRoomFaults() {
        Task { @MainActor in
            let result = await CLIClient.makeDefault(timeout: 10).run(["diagnostics", "--remote"])
            let alert = NSAlert()
            alert.messageText = "当前房间故障日志"
            switch result {
            case .success(let data):
                let response = try? JSONSerialization.jsonObject(with: data) as? [String: Any]
                let rows = response?["events"] as? [[String: Any]] ?? []
                let lines = rows.map { item in
                    let milliseconds = item["time_ms"] as? Double ?? 0
                    let time = Date(timeIntervalSince1970: milliseconds / 1000).formatted(
                        date: .abbreviated, time: .standard)
                    let detail = [item["source"], item["version"], item["fault"]].compactMap { $0 as? String }
                    return ([time] + detail).joined(separator: "  ")
                }
                let scroll = NSScrollView(frame: NSRect(x: 0, y: 0, width: 510, height: 240))
                let text = NSTextView(frame: scroll.bounds)
                text.isEditable = false
                text.string = lines.isEmpty ? "暂无故障记录" : lines.joined(separator: "\n")
                scroll.hasVerticalScroller = true
                scroll.documentView = text
                alert.accessoryView = scroll
            case .failure:
                alert.informativeText = "无法读取房间故障日志。请检查连接和中转版本。"
            }
            NSApp.activate(ignoringOtherApps: true)
            alert.addButton(withTitle: "关闭")
            alert.runModal()
        }
    }

    @objc private func showManagedRoom() {
        Task { @MainActor in
            let result = await CLIClient.makeDefault(timeout: 12).run(["room", "info", "--json"])
            let message: String
            switch result {
            case .success(let data):
                if let room = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let members = room["members"] as? [[String: Any]] {
                    let deviceLines = members.map { member in
                        let name = member["device"] as? String ?? "设备"
                        let role = member["admin"] as? Bool == true ? "管理员" : "成员"
                        let presence = member["online"] as? Bool == true ? "在线" : "离线"
                        let isSelf = (member["id"] as? String) == (room["self"] as? String)
                        return [name, isSelf ? "本机" : nil, role, presence].compactMap { $0 }.joined(separator: " · ")
                    }
                    message = ([room["name"] as? String ?? "房间"] + deviceLines).joined(separator: "\n")
                } else {
                    message = "无法读取成员列表。"
                }
            case .failure(let error):
                message = "无法读取房间。可在终端使用 cliprelay room join 加入。\n\(error)"
            }
            NSApp.activate(ignoringOtherApps: true)
            let alert = NSAlert()
            alert.messageText = "房间与设备"
            alert.informativeText = message
            alert.addButton(withTitle: "好")
            alert.runModal()
        }
    }

    @objc private func leaveManagedRoom() {
        NSApp.activate(ignoringOtherApps: true)
        let confirmation = NSAlert()
        confirmation.messageText = "退出房间？"
        confirmation.informativeText = "重新加入需要管理员发出新邀请。"
        confirmation.addButton(withTitle: "取消")
        confirmation.addButton(withTitle: "退出房间")
        guard confirmation.runModal() == .alertSecondButtonReturn else { return }
        Task { @MainActor in
            let result = await CLIClient.makeDefault(timeout: 12).run(["room", "leave"])
            if let error = result.error {
                self.showRoomError(String(describing: error))
            } else {
                self.refreshStatus()
            }
        }
    }

    private func showRoomError(_ message: String) {
        let alert = NSAlert()
        alert.messageText = "无法退出房间"
        alert.informativeText = message
        alert.addButton(withTitle: "好")
        alert.runModal()
    }

    @objc private func restartService() {
        runCommand(["restart"])
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }
}
