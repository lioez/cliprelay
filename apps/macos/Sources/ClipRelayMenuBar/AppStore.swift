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

    @Published var pendingFiles: Int = 0
    @Published var transferItems: [Delivery] = []
    @Published var transferOffline = false
    @Published var transferBusy = false
    @Published var transferNote = ""
    @Published var transferIsError = false
    @Published var transferProgress: TransferProgressEvent?
    @Published var transferReceived: URL?
    @Published var transferRetryAction: (() -> Void)?
    @Published var transferActiveName = ""
    @Published var transferActivePeer = ""
    @Published var transferActiveDirection = "" // "send" | "receive" | ""
    @Published var transferActiveRouteHint = "" // "lan2" | "lan" | "relay" | ""
    @Published var queuedSendURL: URL?
    @Published var transferHistory: [TransferHistoryEntry] = []
    @Published var transferHistoryEnabled: Bool = true {
        didSet {
            UserDefaults.standard.set(transferHistoryEnabled, forKey: Self.transferHistoryEnabledKey)
        }
    }
    @Published var transferHistoryRetentionDays: Int = 30 {
        didSet {
            UserDefaults.standard.set(transferHistoryRetentionDays, forKey: Self.transferHistoryRetentionKey)
            pruneTransferHistory()
        }
    }
    @Published var defaultSaveFolder: String = "" {
        didSet {
            UserDefaults.standard.set(defaultSaveFolder, forKey: Self.defaultSaveFolderKey)
        }
    }

    var onStatusChange: (() -> Void)?
    var onIncomingOffer: ((Delivery) -> Void)?
    var onOfferGone: ((String) -> Void)?
    var onOpenTransferUI: (() -> Void)?

    private var pollTask: Task<Void, Never>?
    private var incomingWatchTask: Task<Void, Never>?
    private var lightweightCountdownTask: Task<Void, Never>?
    private var fastRefreshInFlight = false
    private var incomingPollInFlight = false
    private var seenIncomingIDs: Set<String> = []
    private var activeTransferHandle: CLIProgressHandle?
    private var activeTransferRunId: UUID?
    private var transferCancelledByUser = false
    private var hasAutoCheckedUpdates = false
    private static let ignoredUpdateKey = "cliprelay.ignoredUpdateVersion"
    private static let defaultSaveFolderKey = "transferDefaultSaveFolder"
    private static let transferHistoryKey = "transferLocalHistory"
    private static let transferHistoryEnabledKey = "transferLocalHistoryEnabled"
    private static let transferHistoryRetentionKey = "transferLocalHistoryRetentionDays"
    private static let maxTransferHistory = 20

    static var systemDownloadsPath: String {
        FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first?.path ?? ""
    }

    init() {
        self.cliPath = CLILocator.resolveDefault()
        self.autoLightweightMinutes = UserDefaults.standard.integer(forKey: Self.autoLightweightKey)
        if let saved = UserDefaults.standard.string(forKey: Self.defaultSaveFolderKey) {
            self.defaultSaveFolder = saved
        } else {
            self.defaultSaveFolder = Self.systemDownloadsPath
        }
        if UserDefaults.standard.object(forKey: Self.transferHistoryEnabledKey) != nil {
            self.transferHistoryEnabled = UserDefaults.standard.bool(forKey: Self.transferHistoryEnabledKey)
        } else {
            self.transferHistoryEnabled = true
        }
        if UserDefaults.standard.object(forKey: Self.transferHistoryRetentionKey) != nil {
            self.transferHistoryRetentionDays = UserDefaults.standard.integer(forKey: Self.transferHistoryRetentionKey)
        } else {
            self.transferHistoryRetentionDays = 30
        }
        if let raw = UserDefaults.standard.data(forKey: Self.transferHistoryKey),
           let decoded = try? JSONDecoder().decode([TransferHistoryEntry].self, from: raw) {
            self.transferHistory = decoded
        }
        pruneTransferHistory()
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
        startIncomingWatcher()
    }

    private func startIncomingWatcher() {
        guard incomingWatchTask == nil else { return }
        incomingWatchTask = Task { @MainActor [weak self] in
            guard let self else { return }
            var lastSeq: UInt64? = nil
            while !Task.isCancelled {
                await self.pollIncomingOffersOnce()
                if self.transfersEnabled && self.status?.phase == .connected {
                    let feedRes = await self.control.waitForTransferEvents(after: lastSeq, timeoutMs: 20_000)
                    switch feedRes {
                    case .success(let feed):
                        lastSeq = feed.seq
                    case .failure:
                        lastSeq = nil
                        try? await Task.sleep(nanoseconds: 4_000_000_000)
                    }
                } else {
                    lastSeq = nil
                    try? await Task.sleep(nanoseconds: 4_000_000_000)
                }
            }
        }
    }

    private func pollIncomingOffersOnce() async {
        guard transfersEnabled,
              status?.phase == .connected,
              !transferBusy,
              !incomingPollInFlight else {
            if !transfersEnabled {
                if pendingFiles != 0 { pendingFiles = 0 }
                for id in seenIncomingIDs { onOfferGone?(id) }
                seenIncomingIDs.removeAll()
            }
            return
        }
        incomingPollInFlight = true
        defer { incomingPollInFlight = false }

        let result = await makeCLI(timeout: 8).run(["room", "transfer", "pending"])
        guard case .success(let data) = result,
              let ids = try? JSONDecoder().decode([String].self, from: data) else {
            return
        }
        let current = Set(ids)
        let gone = seenIncomingIDs.subtracting(current)
        for id in gone {
            seenIncomingIDs.remove(id)
            onOfferGone?(id)
        }
        pendingFiles = current.count

        let newIDs = current.subtracting(seenIncomingIDs)
        guard !newIDs.isEmpty else { return }

        guard await refreshTransfers() else {
            // Keep pending IDs unseen so the next poll/event retries fetching them.
            return
        }
        for id in newIDs {
            if let item = transferItems.first(where: { $0.id == id && !$0.mine && !$0.report }) {
                seenIncomingIDs.insert(id)
                onIncomingOffer?(item)
            }
        }
    }

    @discardableResult
    func refreshTransfers() async -> Bool {
        let result = await makeCLI(timeout: 12).run(["room", "transfer", "list"])
        if case .success(let data) = result,
           let list = try? JSONDecoder().decode([Delivery].self, from: data) {
            transferItems = list
            transferOffline = false
            let incoming = list.filter { !$0.mine && !$0.report }
            pendingFiles = incoming.count
            return true
        } else {
            transferOffline = true
            return false
        }
    }

    func performTransfer(
        _ args: [String],
        _ initialNote: String,
        streamProgress: Bool = false,
        destination: URL? = nil,
        allowRetry: Bool = false,
        activeName: String = "",
        activePeer: String = "",
        activeDirection: String = "",
        routeHint: String = "",
        isReport: Bool = false
    ) {
        guard !transferBusy else { return }
        transferReceived = nil
        let runId = UUID()
        activeTransferRunId = runId
        transferCancelledByUser = false
        transferBusy = true
        transferIsError = false
        transferProgress = nil
        transferNote = initialNote
        transferActiveName = activeName
        transferActivePeer = activePeer
        transferActiveDirection = activeDirection
        transferActiveRouteHint = routeHint
        let retryClosure: (() -> Void)? = allowRetry ? { [weak self] in
            self?.performTransfer(
                args, initialNote,
                streamProgress: streamProgress,
                destination: destination,
                allowRetry: true,
                activeName: activeName,
                activePeer: activePeer,
                activeDirection: activeDirection,
                routeHint: routeHint,
                isReport: isReport
            )
        } : nil
        transferRetryAction = retryClosure

        Task { @MainActor [weak self] in
            guard let self else { return }
            let cli = self.makeCLI(timeout: 7200)
            let result: CLIOutcome
            if streamProgress {
                result = await cli.runStreaming(["room", "transfer"] + args + ["--progress"], onLine: { [weak self] jsonLine in
                    guard let data = jsonLine.data(using: .utf8),
                          let evt = try? JSONDecoder().decode(TransferProgressEvent.self, from: data) else { return }
                    Task { @MainActor [weak self] in
                        guard let self, self.activeTransferRunId == runId, self.transferBusy else { return }
                        self.transferProgress = evt
                        if !evt.detail.isEmpty { self.transferNote = evt.detail }
                    }
                }, onHandle: { [weak self] handle in
                    Task { @MainActor [weak self] in
                        guard let self, self.activeTransferRunId == runId, self.transferBusy else { return }
                        self.activeTransferHandle = handle
                    }
                })
            } else {
                result = await cli.run(["room", "transfer"] + args)
            }
            self.activeTransferRunId = nil
            self.activeTransferHandle = nil
            self.transferBusy = false
            switch result {
            case .success:
                self.transferRetryAction = nil
                self.transferIsError = false
                let via = self.transferProgress?.routeBadge ?? ""
                let suffix = via.isEmpty ? "" : "（\(via)）"
                self.transferNote = "已完成" + suffix
                let finalRoute = self.transferProgress?.route ?? ""
                if let destination {
                    self.transferReceived = destination
                    self.transferNote = "已保存到 \(destination.lastPathComponent)\(suffix)"
                    if !isReport {
                        let finalSize = (try? destination.resourceValues(forKeys: [.fileSizeKey]).fileSize).map(Int64.init)
                            ?? self.transferProgress?.total ?? 0
                        self.recordTransferHistory(
                            name: destination.lastPathComponent,
                            size: finalSize,
                            direction: "receive",
                            route: finalRoute,
                            peer: activePeer,
                            filePath: destination.path
                        )
                    }
                } else if activeDirection == "send", !isReport, !activeName.isEmpty {
                    self.recordTransferHistory(
                        name: activeName,
                        size: self.transferProgress?.total ?? 0,
                        direction: "send",
                        route: finalRoute,
                        peer: activePeer,
                        filePath: ""
                    )
                }
            case .failure(let err):
                self.transferIsError = true
                if self.transferCancelledByUser {
                    self.transferNote = "已取消，可重新发起或重试"
                } else if case .nonZero(_, let stderr) = err {
                    let clean = stderr.trimmingCharacters(in: .whitespacesAndNewlines)
                    let lastLine = clean.split(separator: "\n").last.map(String.init) ?? ""
                    self.transferNote = lastLine.isEmpty ? "操作未完成。直连失败不会自动切换公网中转。" : lastLine
                } else {
                    self.transferNote = "操作未完成。请检查设备连接、保存位置或请求是否过期。"
                }
            }
            await self.refreshTransfers()
            // Catch up any incoming offers that arrived while transferBusy was true.
            await self.pollIncomingOffersOnce()
        }
    }

    func startReceive(_ item: Delivery, route: String, destination: URL) {
        seenIncomingIDs.insert(item.id)
        onOfferGone?(item.id)
        let hint = route == "lan" ? (item.supportsLan2 ? "lan2" : "lan") : "relay"
        performTransfer(
            ["receive", item.id, route, destination.path],
            "正在连接并接收校验…",
            streamProgress: !item.report,
            destination: destination,
            allowRetry: !item.report,
            activeName: item.safeFileName,
            activePeer: item.device,
            activeDirection: "receive",
            routeHint: hint,
            isReport: item.report
        )
    }

    func startSend(to memberId: String, fileURL: URL) {
        let peerName = roomInfo?.otherMembers.first(where: { $0.id == memberId })?.device ?? "目标设备"
        queuedSendURL = nil
        performTransfer(
            ["send", memberId, fileURL.path],
            "正在校验原文件…",
            streamProgress: true,
            allowRetry: true,
            activeName: fileURL.lastPathComponent,
            activePeer: peerName,
            activeDirection: "send",
            routeHint: "lan2"
        )
    }

    func cancelActiveTransfer() {
        transferCancelledByUser = true
        activeTransferHandle?.cancel()
    }

    func cancelOffer(_ id: String) {
        seenIncomingIDs.remove(id)
        onOfferGone?(id)
        performTransfer(["cancel", id], "正在拒绝…")
    }

    func queueFileForSend(_ url: URL) {
        var isDir: ObjCBool = false
        guard url.isFileURL,
              FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir),
              !isDir.boolValue else {
            return
        }
        if !transfersEnabled {
            transfersEnabled = true
        }
        queuedSendURL = url
        selectedTab = .transfers
        onOpenTransferUI?()
        if roomInfo == nil {
            Task { @MainActor [weak self] in
                await self?.refreshRoomInfo()
            }
        }
    }

    var isSaveFolderValid: Bool {
        guard !defaultSaveFolder.isEmpty else { return false }
        var isDir: ObjCBool = false
        return FileManager.default.fileExists(atPath: defaultSaveFolder, isDirectory: &isDir)
            && isDir.boolValue
            && FileManager.default.isWritableFile(atPath: defaultSaveFolder)
    }

    var isCustomSaveFolder: Bool {
        !defaultSaveFolder.isEmpty && defaultSaveFolder != Self.systemDownloadsPath
    }

    func resetDefaultSaveFolder() {
        defaultSaveFolder = Self.systemDownloadsPath
    }

    var saveFolderDisplayName: String {
        guard !defaultSaveFolder.isEmpty else { return "每次接收时询问" }
        let home = NSHomeDirectory()
        if defaultSaveFolder == home + "/Downloads" { return "下载（~/Downloads）" }
        if defaultSaveFolder.hasPrefix(home) {
            return "~" + String(defaultSaveFolder.dropFirst(home.count))
        }
        return defaultSaveFolder
    }

    func chooseDefaultSaveFolder() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.canCreateDirectories = true
        panel.prompt = "设为默认"
        if isSaveFolderValid {
            panel.directoryURL = URL(fileURLWithPath: defaultSaveFolder)
        }
        if panel.runModal() == .OK, let url = panel.url {
            defaultSaveFolder = url.path
        }
    }

    func openDefaultSaveFolder() {
        guard isSaveFolderValid else { return }
        NSWorkspace.shared.open(URL(fileURLWithPath: defaultSaveFolder))
    }

    func resolveReceiveDestination(for item: Delivery) -> URL? {
        if !item.report, isSaveFolderValid {
            let folderURL = URL(fileURLWithPath: defaultSaveFolder, isDirectory: true)
            return uniqueDestinationURL(in: folderURL, fileName: item.safeFileName)
        }
        let dialog = NSSavePanel()
        dialog.nameFieldStringValue = item.safeFileName
        if !item.report && !defaultSaveFolder.isEmpty && !isSaveFolderValid {
            dialog.message = "默认保存文件夹当前不可用（已移动、无权限或磁盘未挂载），请重新选择保存位置。"
        } else {
            dialog.message = "请选择保存位置（已有文件不会被覆盖）。"
        }
        if isSaveFolderValid {
            dialog.directoryURL = URL(fileURLWithPath: defaultSaveFolder, isDirectory: true)
        }
        guard dialog.runModal() == .OK else { return nil }
        return dialog.url
    }

    private func uniqueDestinationURL(in folder: URL, fileName: String) -> URL {
        let fm = FileManager.default
        let candidate = folder.appendingPathComponent(fileName)
        if !fm.fileExists(atPath: candidate.path) { return candidate }
        let ext = (fileName as NSString).pathExtension
        let stem = (fileName as NSString).deletingPathExtension
        for n in 1...999 {
            let nextName = ext.isEmpty ? "\(stem) (\(n))" : "\(stem) (\(n)).\(ext)"
            let nextURL = folder.appendingPathComponent(nextName)
            if !fm.fileExists(atPath: nextURL.path) { return nextURL }
        }
        return folder.appendingPathComponent("\(UUID().uuidString.prefix(8))-\(fileName)")
    }

    func recommendedApps(for url: URL) -> [URL] {
        guard FileManager.default.fileExists(atPath: url.path) else { return [] }
        return NSWorkspace.shared.urlsForApplications(toOpen: url)
            .filter { $0.path != Bundle.main.bundleURL.path }
            .prefix(8)
            .map { $0 }
    }

    func openFile(_ url: URL, withApplicationAt appURL: URL? = nil) {
        guard FileManager.default.fileExists(atPath: url.path) else {
            transferNote = "文件已移动或删除，无法打开"
            transferIsError = true
            return
        }
        if let appURL {
            NSWorkspace.shared.open([url], withApplicationAt: appURL, configuration: .init()) { [weak self] _, err in
                if let err {
                    Task { @MainActor [weak self] in
                        self?.transferNote = "无法打开：\(err.localizedDescription)"
                        self?.transferIsError = true
                    }
                }
            }
        } else {
            if !NSWorkspace.shared.open(url) {
                transferNote = "没有找到可打开此文件的应用"
                transferIsError = true
            }
        }
    }

    func openWithChooser(for url: URL) {
        guard FileManager.default.fileExists(atPath: url.path) else {
            transferNote = "文件已移动或删除，无法打开"
            transferIsError = true
            return
        }
        let panel = NSOpenPanel()
        panel.title = "选择打开方式"
        panel.prompt = "打开"
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        panel.allowsMultipleSelection = false
        panel.directoryURL = URL(fileURLWithPath: "/Applications", isDirectory: true)
        if panel.runModal() == .OK, let appURL = panel.url {
            openFile(url, withApplicationAt: appURL)
        }
    }

    @discardableResult
    func copyFileReference(_ url: URL) -> Bool {
        let board = NSPasteboard.general
        board.clearContents()
        let ok = board.writeObjects([url as NSURL])
        transferNote = ok ? "已复制文件引用，可在访达中粘贴" : "复制失败"
        transferIsError = !ok
        return ok
    }

    func removeTransferHistoryEntry(id: String) {
        transferHistory.removeAll { $0.id == id }
        persistTransferHistory()
    }

    func clearTransferHistory() {
        transferHistory = []
        UserDefaults.standard.removeObject(forKey: Self.transferHistoryKey)
    }

    private func pruneTransferHistory() {
        var next = transferHistory
        if transferHistoryRetentionDays > 0 {
            let cutoffMs = Int64((Date().timeIntervalSince1970 - Double(transferHistoryRetentionDays) * 86400.0) * 1000.0)
            next = next.filter { $0.timeMs >= cutoffMs }
        }
        if next.count > Self.maxTransferHistory {
            next = Array(next.prefix(Self.maxTransferHistory))
        }
        if next != transferHistory {
            transferHistory = next
            persistTransferHistory()
        }
    }

    private func persistTransferHistory() {
        if let encoded = try? JSONEncoder().encode(transferHistory) {
            UserDefaults.standard.set(encoded, forKey: Self.transferHistoryKey)
        }
    }

    private func recordTransferHistory(
        name: String,
        size: Int64,
        direction: String,
        route: String,
        peer: String,
        filePath: String
    ) {
        guard transferHistoryEnabled else { return }
        let entry = TransferHistoryEntry(
            id: UUID().uuidString,
            name: name,
            size: size,
            direction: direction,
            route: route,
            peer: peer,
            filePath: filePath,
            timeMs: Int64(Date().timeIntervalSince1970 * 1000)
        )
        transferHistory.insert(entry, at: 0)
        pruneTransferHistory()
        persistTransferHistory()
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
