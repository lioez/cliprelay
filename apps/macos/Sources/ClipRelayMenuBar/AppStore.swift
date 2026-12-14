import AppKit
import ClipRelayCore
import Foundation

struct FaultRecord: Identifiable, Equatable {
    let id: String
    let timeText: String
    let source: String
    let version: String
    let fault: String
    let summary: String
    let advice: String
    let httpStatus: Int?
}

enum DashboardTab: String, CaseIterable, Identifiable {
    case overview = "概览"
    case room = "房间与设备"
    case transfers = "文件传输"
    case settings = "设置"
    case faults = "故障日志"

    var id: String { rawValue }

    var systemImage: String {
        switch self {
        case .overview: return "bolt.horizontal.circle"
        case .room: return "qrcode"
        case .transfers: return "arrow.up.arrow.down.circle"
        case .settings: return "gearshape"
        case .faults: return "exclamationmark.triangle"
        }
    }
}

@MainActor
final class AppStore: ObservableObject {
    private static let autoLightweightKey = "autoLightweightMinutes"

    let control = AgentControlClient()
    let cliPath: String?

    @Published var transfersEnabled = UserDefaults.standard.bool(forKey: "fileTransferEnabled") {
        didSet {
            UserDefaults.standard.set(transfersEnabled, forKey: "fileTransferEnabled")
            if !transfersEnabled && selectedTab == .transfers { selectedTab = .overview }
        }
    }
    @Published var selectedTab: DashboardTab = .overview
    @Published var status: AgentStatus?
    @Published var statusFailed = false
    @Published var config = AgentConfig()
    @Published var history: [SyncEvent] = []
    @Published var historyAvailable = true

    @Published var roomInfo: RoomInfo?
    @Published var roomLoading = false
    @Published var roomMessage: String?
    @Published var inviteURI: String?
    @Published var inviteQRImage: NSImage?
    @Published var inviteLoading = false

    @Published var faults: [FaultRecord] = []
    @Published var faultsRemote = false
    @Published var faultsLoading = false
    @Published var faultsMessage: String?

    @Published var busyBanner: String?
    @Published var actionMessage: String?
    @Published var updateChecking = false
    @Published var updateReport: UpdateCheckReport?
    @Published var updateMessage: String?
    @Published var showUpdateAnnouncement = false
    @Published var launchAtLogin = LaunchAtLogin.isEnabled
    @Published var autoLightweightMinutes: Int {
        didSet {
            UserDefaults.standard.set(autoLightweightMinutes, forKey: Self.autoLightweightKey)
        }
    }

    var onStatusChange: (() -> Void)?

    private var pollTask: Task<Void, Never>?
    private var lightweightCountdownTask: Task<Void, Never>?
    private var fastRefreshInFlight = false
    private var hasAutoCheckedUpdates = false
    private static let ignoredUpdateKey = "cliprelay.ignoredUpdateVersion"

    init() {
        self.cliPath = CLILocator.resolveDefault()
        self.autoLightweightMinutes = UserDefaults.standard.integer(forKey: Self.autoLightweightKey)
    }

    var cliMissing: Bool { cliPath == nil }

    var statusLine: String {
        if cliMissing { return "未找到内置内核" }
        if let status { return status.statusLine }
        return statusFailed ? "后台服务未运行" : "正在连接后台…"
    }

    var statusTint: StatusTint {
        if cliMissing { return .gray }
        return status?.tint ?? .gray
    }

    func startPolling() {
        guard pollTask == nil else { return }
        pollTask = Task { @MainActor [weak self] in
            guard let self else { return }
            _ = await AgentDaemon.ensureRunning(cliPath: self.cliPath, control: self.control)
            await self.refreshFast()
            await self.autoCheckUpdatesIfNeeded()
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                if Task.isCancelled { break }
                await self.refreshFast()
            }
        }
    }

    func makeCLI(timeout: TimeInterval = 12) -> CLIClient {
        CLIClient(executablePath: cliPath ?? CLILocator.resolveDefault(), timeout: timeout)
    }

    /// Ultra-fast loopback HTTP poll (no subprocess fork).
    func refreshFast() async {
        guard !fastRefreshInFlight else { return }
        fastRefreshInFlight = true
        defer { fastRefreshInFlight = false }

        async let stateRes = control.fetchState()
        async let configRes = control.fetchConfig()
        async let historyRes = control.fetchHistory(limit: 20)

        let (s, c, h) = await (stateRes, configRes, historyRes)
        switch s {
        case .success(let value):
            status = value
            statusFailed = false
        case .failure:
            status = nil
            statusFailed = true
        }
        if case .success(let cfg) = c {
            config = cfg
        }
        switch h {
        case .success(let events):
            history = events
            historyAvailable = true
        case .failure:
            history = []
            historyAvailable = false
        }
        launchAtLogin = LaunchAtLogin.isEnabled
        onStatusChange?()
    }

    func togglePause() async {
        let shouldPause = (status?.phase != .paused)
        let result = await control.setPaused(shouldPause)
        if case .failure = result {
            _ = await makeCLI(timeout: 5).run([shouldPause ? "pause" : "resume"])
        }
        await refreshFast()
    }

    func restartKernel() async {
        busyBanner = "正在重启后台同步内核…"
        defer { busyBanner = nil }
        let ok = await AgentDaemon.restart(cliPath: cliPath, control: control)
        actionMessage = ok ? "后台内核已重启并连接。" : "后台内核未能启动，请先创建或加入房间。"
        await refreshFast()
    }

    func enterLightweightMode() async {
        cancelAutoLightweight()
        await AgentDaemon.enterLightweightMode(cliPath: cliPath, control: control)
    }

    func stopKernelAndQuit() async {
        cancelAutoLightweight()
        await AgentDaemon.stop(control: control)
        NSApp.terminate(nil)
    }

    func scheduleAutoLightweightIfNeeded() {
        cancelAutoLightweight()
        guard autoLightweightMinutes > 0 else { return }
        let delayNanos = UInt64(autoLightweightMinutes) * 60 * 1_000_000_000
        lightweightCountdownTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: delayNanos)
            guard let self, !Task.isCancelled else { return }
            if self.status != nil {
                await self.enterLightweightMode()
            }
        }
    }

    func cancelAutoLightweight() {
        lightweightCountdownTask?.cancel()
        lightweightCountdownTask = nil
    }

    // MARK: - 配置

    func saveConfig(device: String? = nil, images: Bool? = nil, maxBytes: Int? = nil) async {
        guard !cliMissing else { return }
        busyBanner = "正在保存配置…"
        defer { busyBanner = nil }
        let args = ConfigSetArgs.build(device: device, images: images, maxBytes: maxBytes, merge: config)
        let outcome = await makeCLI(timeout: 8).run(args)
        switch outcome {
        case .success:
            actionMessage = "配置已保存。"
            await refreshFast()
        case .failure(let error):
            actionMessage = "保存失败：\(friendlyError(error))"
        }
    }

    func setLaunchAtLogin(_ enabled: Bool) {
        LaunchAtLogin.setEnabled(enabled)
        launchAtLogin = LaunchAtLogin.isEnabled
    }

    // MARK: - 房间管理

    func refreshRoomInfo() async {
        roomLoading = true
        roomMessage = nil
        defer { roomLoading = false }
        let outcome = await makeCLI(timeout: 12).run(["room", "info", "--json"])
        switch outcome {
        case .success(let data):
            if let decoded = try? RoomDecoder.decode(data) {
                roomInfo = decoded
            } else {
                roomInfo = nil
                roomMessage = "成员列表解析失败。"
            }
        case .failure(let error):
            roomInfo = nil
            inviteURI = nil
            inviteQRImage = nil
            if case .nonZero(_, let stderr) = error, stderr.contains("No managed room configured") {
                roomMessage = nil
            } else {
                roomMessage = friendlyError(error)
            }
        }
    }

    func createRoom(server: String, name: String, generateInviteAfter: Bool) async {
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedServer = server.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedName.isEmpty else {
            roomMessage = "请输入房间名称。"
            return
        }
        roomLoading = true
        roomMessage = nil
        defer { roomLoading = false }

        var args = ["room", "create", trimmedName]
        if !trimmedServer.isEmpty {
            args.append(contentsOf: ["--server", trimmedServer])
        }
        let outcome = await makeCLI(timeout: 15).run(args)
        switch outcome {
        case .success:
            _ = await AgentDaemon.restart(cliPath: cliPath, control: control)
            await refreshFast()
            await refreshRoomInfo()
            if generateInviteAfter {
                await generateInvite()
            }
        case .failure(let error):
            roomMessage = friendlyError(error)
        }
    }

    func generateInvite() async {
        inviteLoading = true
        roomMessage = nil
        defer { inviteLoading = false }
        let outcome = await makeCLI(timeout: 12).run(["room", "invite", "--plain"])
        switch outcome {
        case .success(let data):
            let raw = String(decoding: data, as: UTF8.self)
            guard let uri = RoomInviteValidator.extractURI(from: raw),
                  let image = QRCodeTools.makeImage(from: uri, size: 220) else {
                roomMessage = "无法生成邀请二维码，请重试。"
                return
            }
            inviteURI = uri
            inviteQRImage = image
        case .failure(let error):
            roomMessage = friendlyError(error)
        }
    }

    func joinRoom(inviteText: String) async {
        guard let uri = RoomInviteValidator.extractURI(from: inviteText) else {
            roomMessage = "请粘贴有效的 cliprelay://join# 邀请链接。"
            return
        }
        roomLoading = true
        roomMessage = nil
        defer { roomLoading = false }
        let outcome = await makeCLI(timeout: 15).run(["room", "join"], stdin: Data((uri + "\n").utf8))
        switch outcome {
        case .success:
            _ = await AgentDaemon.restart(cliPath: cliPath, control: control)
            await refreshFast()
            await refreshRoomInfo()
            roomMessage = "已加入房间并开始同步。"
        case .failure(let error):
            roomMessage = friendlyError(error)
        }
    }

    func kickMember(_ member: RoomMember) async {
        roomLoading = true
        roomMessage = nil
        defer { roomLoading = false }
        let outcome = await makeCLI(timeout: 12).run(["room", "kick", member.id])
        switch outcome {
        case .success:
            roomMessage = "已移除「\(member.device)」。"
            await refreshRoomInfo()
        case .failure(let error):
            roomMessage = friendlyError(error)
        }
    }

    func leaveRoom(dissolving roomID: String? = nil) async {
        roomLoading = true
        roomMessage = nil
        defer { roomLoading = false }
        let args = roomID.map { ["room", "dissolve", "--confirm", $0] } ?? ["room", "leave"]
        let outcome = await makeCLI(timeout: 12).run(args)
        switch outcome {
        case .success:
            roomInfo = nil
            inviteURI = nil
            inviteQRImage = nil
            roomMessage = roomID == nil ? "已退出房间。" : "已解散房间，所有邀请均已失效。"
            await refreshFast()
        case .failure(let error):
            roomMessage = friendlyError(error)
        }
    }

    // MARK: - 故障日志

    func refreshFaults(remote: Bool? = nil) async {
        if let remote {
            faultsRemote = remote
        }
        faultsLoading = true
        faultsMessage = nil
        defer { faultsLoading = false }
        let args = faultsRemote ? ["diagnostics", "--remote"] : ["diagnostics"]
        let outcome = await makeCLI(timeout: 10).run(args)
        switch outcome {
        case .success(let data):
            guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let rows = json["events"] as? [[String: Any]] else {
                faults = []
                faultsMessage = "故障日志格式异常。"
                return
            }
            faults = rows.enumerated().map { idx, item in
                let ms = item["time_ms"] as? Double ?? 0
                let timeText = Date(timeIntervalSince1970: ms / 1000).formatted(
                    date: .abbreviated, time: .standard
                )
                let source = (item["source"] as? String) ?? (item["component"] as? String) ?? "-"
                let version = (item["version"] as? String) ?? "-"
                let fault = (item["fault"] as? String) ?? "unknown"
                let httpStatus = item["http_status"] as? Int
                return FaultRecord(
                    id: "\(idx)-\(Int64(ms))-\(fault)",
                    timeText: timeText,
                    source: item["device_label"] as? String ?? source,
                    version: version,
                    fault: fault,
                    summary: item["summary"] as? String ?? "未识别的故障",
                    advice: item["advice"] as? String ?? "请记下时间和故障码，更新应用后重试。",
                    httpStatus: httpStatus
                )
            }
        case .failure(let error):
            faults = []
            faultsMessage = faultsRemote
                ? "无法读取当前房间故障日志（\(friendlyError(error))）。"
                : friendlyError(error)
        }
    }

    // MARK: - 更新检查

    var appVersion: String {
        if let info = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String, !info.isEmpty {
            return info
        }
        return status?.version ?? "0.0.0"
    }

    var appBuildNumber: Int {
        if let raw = Bundle.main.infoDictionary?["CFBundleVersion"] as? String, let parsed = Int(raw) {
            return parsed
        }
        return 0
    }

    func autoCheckUpdatesIfNeeded() async {
        guard !hasAutoCheckedUpdates else { return }
        hasAutoCheckedUpdates = true
        let report = await UpdateChecker.checkAll(
            currentVersion: appVersion,
            currentBuild: appBuildNumber
        )
        guard report.hasUpdate else { return }
        updateReport = report
        updateMessage = report.summaryLine()
        let latest = report.hubUpdate?.version ?? report.githubUpdate?.version ?? ""
        let ignored = UserDefaults.standard.string(forKey: Self.ignoredUpdateKey) ?? ""
        if !latest.isEmpty && latest != ignored {
            showUpdateAnnouncement = true
        }
    }

    func dismissUpdateAnnouncement() {
        showUpdateAnnouncement = false
    }

    func ignoreCurrentUpdate() {
        if let latest = updateReport?.hubUpdate?.version ?? updateReport?.githubUpdate?.version, !latest.isEmpty {
            UserDefaults.standard.set(latest, forKey: Self.ignoredUpdateKey)
        }
        showUpdateAnnouncement = false
    }

    func checkForUpdates() async {
        guard !updateChecking else { return }
        updateChecking = true
        updateMessage = "正在同时连接下载站与 GitHub…"
        defer { updateChecking = false }
        let report = await UpdateChecker.checkAll(
            currentVersion: appVersion,
            currentBuild: appBuildNumber
        )
        updateReport = report
        updateMessage = report.summaryLine()
        if report.hasUpdate {
            showUpdateAnnouncement = true
        }
    }

    func openExternalURL(_ url: URL) {
        NSWorkspace.shared.open(url)
    }

    // MARK: - 工具

    func copyToPasteboard(_ string: String) {
        let pasteboard = NSPasteboard.general
        pasteboard.clearContents()
        pasteboard.setString(string, forType: .string)
    }

    func openRuntimeLog() {
        let fm = FileManager.default
        let url = AgentDaemon.errorLogURL
        if !fm.fileExists(atPath: url.path) {
            try? fm.createDirectory(at: AgentDaemon.logsDirectoryURL, withIntermediateDirectories: true)
            fm.createFile(atPath: url.path, contents: Data())
        }
        NSWorkspace.shared.open(url)
    }

    func openFaultDirectory() {
        try? AppLog.makeJournalDirectory()
        NSWorkspace.shared.open(AppLog.journalDirectory)
    }

    func friendlyError(_ error: CLIError) -> String {
        switch error {
        case .notInstalled:
            return "未找到内置 cliprelay 内核。"
        case .timeout:
            return "请求超时，请检查网络或中转服务状态。"
        case .launchFailed(let detail):
            return "无法启动内核：\(detail)"
        case .nonZero(_, let stderr):
            let text = stderr.trimmingCharacters(in: .whitespacesAndNewlines)
            if text.contains("No managed room configured") {
                return "当前尚未加入新版房间。"
            }
            if text.contains("Room operation unsupported") {
                return "中转尚不支持该操作，请更新服务端。"
            }
            if text.contains("Room administrator required") {
                return "只有房间管理员可以执行此操作。"
            }
            if text.contains("Room membership no longer valid") {
                return "此设备已不在房间内，请让管理员生成新邀请。"
            }
            if text.contains("Leave your current managed room") {
                return "请先退出当前房间，再创建或加入新房间。"
            }
            if text.contains("Invitation unavailable") {
                return "邀请码已失效或已被使用，请重新生成。"
            }
            if text.contains("Invalid invitation") {
                return "邀请链接无效。"
            }
            return text.isEmpty ? "操作未完成，请重试。" : text
        }
    }
}
