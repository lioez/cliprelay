import AppKit
import ClipRelayCore
import SwiftUI

@MainActor
final class MainWindowController: NSObject, NSWindowDelegate {
    private let store: AppStore
    private var window: NSWindow?

    init(store: AppStore) {
        self.store = store
        super.init()
    }

    func show(tab: DashboardTab? = nil) {
        if let tab {
            store.selectedTab = tab
        }
        store.cancelAutoLightweight()
        NSApp.setActivationPolicy(.regular)

        if let window {
            window.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            DispatchQueue.main.async {
                window.makeKeyAndOrderFront(nil)
                NSApp.activate(ignoringOtherApps: true)
            }
        } else {
            let hosting = NSHostingController(rootView: DashboardView(store: store))
            let win = NSWindow(contentViewController: hosting)
            win.title = "剪贴桥"
            win.styleMask = [.titled, .closable, .miniaturizable, .resizable]
            win.collectionBehavior.insert(.fullScreenPrimary)
            win.titlebarAppearsTransparent = false
            win.titleVisibility = .visible
            win.isMovable = true
            win.isMovableByWindowBackground = false
            win.setContentSize(NSSize(width: 900, height: 620))
            win.minSize = NSSize(width: 780, height: 520)
            win.isReleasedWhenClosed = false
            win.delegate = self
            win.center()
            self.window = win
            win.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            DispatchQueue.main.async {
                win.makeKeyAndOrderFront(nil)
                NSApp.activate(ignoringOtherApps: true)
            }
        }

        Task { @MainActor in
            await store.refreshFast()
            if store.selectedTab == .room {
                await store.refreshRoomInfo()
            } else if store.selectedTab == .faults {
                await store.refreshFaults()
            }
        }
    }

    func windowDidBecomeKey(_ notification: Notification) {
        if NSApp.activationPolicy() != .regular {
            NSApp.setActivationPolicy(.regular)
        }
    }

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        sender.orderOut(nil)
        NSApp.setActivationPolicy(.accessory)
        store.scheduleAutoLightweightIfNeeded()
        return false
    }
}

private struct DashboardView: View {
    @ObservedObject var store: AppStore

    private var visibleTabs: [DashboardTab] {
        DashboardTab.allCases.filter { $0 != .transfers || store.transfersEnabled }
    }

    var body: some View {
        HStack(spacing: 0) {
            VStack(spacing: 0) {
                HStack(spacing: 9) {
                    RelayMarkIcon(size: 20)
                    Text("剪贴桥")
                        .font(.system(size: 16, weight: .bold))
                        .foregroundStyle(RelayPalette.ink)
                    Spacer()
                }
                .padding(.horizontal, 16)
                .padding(.top, 16)
                .padding(.bottom, 14)

                VStack(spacing: 4) {
                    ForEach(visibleTabs) { tab in
                        SidebarNavItem(
                            tab: tab,
                            selected: store.selectedTab == tab
                        ) {
                            store.selectedTab = tab
                        }
                    }
                }
                .padding(.horizontal, 10)

                Spacer()

                Divider()
                    .overlay(RelayPalette.border)
                    .padding(.horizontal, 12)

                VStack(alignment: .leading, spacing: 9) {
                    HStack(spacing: 7) {
                        Circle()
                            .fill(RelayPalette.statusColor(for: store.statusTint))
                            .frame(width: 8, height: 8)
                        Text(store.statusLine)
                            .font(.caption.weight(.medium))
                            .foregroundStyle(RelayPalette.inkSecondary)
                            .lineLimit(1)
                    }
                    Button {
                        Task { await store.enterLightweightMode() }
                    } label: {
                        Label("进入轻量模式", systemImage: "leaf")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                    .help("关闭界面释放内存，后台 Rust 内核继续静默同步剪贴板")
                }
                .padding(12)
            }
            .frame(width: 192)
            .frame(maxHeight: .infinity)
            .background(RelayPalette.sidebar)

            Rectangle()
                .fill(RelayPalette.border)
                .frame(width: 1)

            Group {
                switch store.selectedTab {
                case .overview:
                    OverviewTab(store: store)
                case .room:
                    RoomTab(store: store)
                case .settings:
                    SettingsTab(store: store)
                case .transfers:
                    if store.transfersEnabled { TransfersTab(store: store) }
                case .faults:
                    FaultsTab(store: store)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(RelayPalette.canvas)
        }
        .tint(RelayPalette.teal)
        .onChange(of: store.selectedTab) { newTab in
            Task {
                if newTab == .room {
                    await store.refreshRoomInfo()
                } else if newTab == .faults {
                    await store.refreshFaults()
                } else {
                    await store.refreshFast()
                }
            }
        }
    }
}

private struct SidebarNavItem: View {
    let tab: DashboardTab
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 9) {
                Image(systemName: tab.systemImage)
                    .font(.system(size: 13.5, weight: selected ? .semibold : .regular))
                    .frame(width: 18)
                Text(tab.rawValue)
                    .font(.system(size: 13, weight: selected ? .semibold : .regular))
                Spacer()
            }
            .foregroundStyle(selected ? RelayPalette.teal : RelayPalette.ink)
            .padding(.horizontal, 11)
            .padding(.vertical, 8)
            .background(
                selected ? RelayPalette.tealSoft : Color.clear,
                in: RoundedRectangle(cornerRadius: 9, style: .continuous)
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }
}

// MARK: - 首次配对引导

private struct PairingGuide: View {
    let openRoom: () -> Void

    var body: some View {
        RelayCard(padding: 20) {
            VStack(alignment: .leading, spacing: 16) {
                HStack(alignment: .top, spacing: 16) {
                    VStack(alignment: .leading, spacing: 8) {
                        RelayPill(
                            text: "端到端加密",
                            systemImage: "lock.fill",
                            foreground: RelayPalette.teal,
                            background: RelayPalette.tealSoft
                        )
                        Text("让手机和电脑共享剪贴板")
                            .font(.system(size: 19, weight: .bold))
                            .foregroundStyle(RelayPalette.ink)
                        Text("只需三步完成首次配对，复制内容即刻跨设备同步。")
                            .font(.callout)
                            .foregroundStyle(RelayPalette.inkSecondary)
                    }
                    Spacer()
                    RelayBridgeGraphic(tint: .green)
                }

                HStack(alignment: .top, spacing: 12) {
                    OnboardingStepCard(number: "1", text: "在这台 Mac 上创建房间，生成邀请二维码。")
                    OnboardingStepCard(number: "2", text: "打开安卓手机上的剪贴桥，点「扫码加入房间」。")
                    OnboardingStepCard(number: "3", text: "在 Mac 复制一句话，到手机便签中长按粘贴。")
                }

                Divider().overlay(RelayPalette.border)

                HStack(spacing: 12) {
                    Text("同一房间的设备会收到你复制的内容。只邀请你信任的设备。")
                        .font(.caption)
                        .foregroundStyle(RelayPalette.inkSecondary)
                    Spacer()
                    Button("打开房间与设备", action: openRoom)
                        .buttonStyle(RelayPrimaryButtonStyle())
                }
            }
        }
    }
}

private struct OnboardingStepCard: View {
    let number: String
    let text: String

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(number)
                .font(.caption.weight(.bold))
                .foregroundStyle(RelayPalette.onTeal)
                .frame(width: 22, height: 22)
                .background(RelayPalette.teal, in: Circle())
            Text(text)
                .font(.callout)
                .foregroundStyle(RelayPalette.ink)
                .fixedSize(horizontal: false, vertical: true)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(14)
        .background(RelayPalette.surfaceMuted, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .stroke(RelayPalette.border, lineWidth: 1)
        )
    }
}

// MARK: - 概览

private struct OverviewTab: View {
    private enum HistoryFilter: String, CaseIterable {
        case all = "全部"
        case text = "文本"
        case image = "图片"
        case sent = "发送"
        case received = "接收"
    }

    @State private var pendingFiles = 0
    @AppStorage("hasSeenAgentStatus") private var hasSeenAgentStatus = false
    @State private var showGuide = false
    @State private var historyQuery = ""
    @State private var historyFilter: HistoryFilter = .all
    @State private var copiedIndex: Int?
    @ObservedObject var store: AppStore

    private var filteredHistory: [SyncEvent] {
        store.history.filter { event in
            let matchFilter: Bool
            switch historyFilter {
            case .all: matchFilter = true
            case .text: matchFilter = event.kind != "image"
            case .image: matchFilter = event.kind == "image"
            case .sent: matchFilter = event.dir == "out"
            case .received: matchFilter = event.dir != "out"
            }
            let q = historyQuery.trimmingCharacters(in: .whitespacesAndNewlines)
            if q.isEmpty { return matchFilter }
            return matchFilter && (
                event.preview.localizedCaseInsensitiveContains(q) ||
                (event.device?.localizedCaseInsensitiveContains(q) ?? false)
            )
        }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RelayPageHeader("同步概览") {
                    if hasSeenAgentStatus || !store.statusFailed {
                        Button(showGuide ? "收起指南" : "配对指南") {
                            showGuide.toggle()
                        }
                        .buttonStyle(.plain)
                        .font(.callout.weight(.medium))
                        .foregroundStyle(RelayPalette.teal)
                    } else if let version = store.status?.version {
                        RelayPill(text: "v\(version)", monospaced: true)
                    }
                }

                if store.showUpdateAnnouncement, let report = store.updateReport, report.hasUpdate {
                    UpdateBanner(report: report, store: store)
                }

                if store.transfersEnabled && pendingFiles > 0 {
                    RelayCard(padding: 12, background: RelayPalette.tealSoft, border: RelayPalette.teal.opacity(0.28)) {
                        HStack(spacing: 10) {
                            Image(systemName: "arrow.down.circle.fill")
                                .foregroundStyle(RelayPalette.teal)
                            Text("有 \(pendingFiles) 个文件等待接收，请选择保存位置。")
                                .font(.callout.weight(.medium))
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            Button("去接收") { store.selectedTab = .transfers }
                                .buttonStyle(RelayPrimaryButtonStyle())
                        }
                    }
                }

                if (!hasSeenAgentStatus && store.statusFailed) || showGuide {
                    PairingGuide { store.selectedTab = .room }
                }

                if hasSeenAgentStatus || !store.statusFailed {
                    RelayCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 14) {
                            HStack(alignment: .center, spacing: 16) {
                                RelayBridgeGraphic(tint: store.statusTint)

                                VStack(alignment: .leading, spacing: 5) {
                                    HStack(spacing: 8) {
                                        RelayPill(
                                            text: statusLabel,
                                            dotColor: RelayPalette.statusColor(for: store.statusTint),
                                            foreground: RelayPalette.statusColor(for: store.statusTint),
                                            background: RelayPalette.statusBackground(for: store.statusTint)
                                        )
                                        RelayPill(
                                            text: "端到端加密",
                                            systemImage: "lock.fill",
                                            foreground: RelayPalette.teal,
                                            background: RelayPalette.tealSoft
                                        )
                                    }

                                    if let info = store.roomInfo {
                                        Button {
                                            store.selectedTab = .room
                                        } label: {
                                            Text("\(info.name) · \(info.members.count) 台设备 · 本机是\(info.isSelfAdmin ? "管理员" : "成员")")
                                                .font(.system(size: 14.5, weight: .semibold))
                                                .foregroundStyle(RelayPalette.ink)
                                        }
                                        .buttonStyle(.plain)
                                    } else {
                                        Text(store.statusLine)
                                            .font(.system(size: 14.5, weight: .semibold))
                                            .foregroundStyle(RelayPalette.ink)
                                    }

                                    if let server = store.status?.server {
                                        Text(server)
                                            .font(.caption.monospaced())
                                            .foregroundStyle(RelayPalette.inkSecondary)
                                            .textSelection(.enabled)
                                    }
                                }

                                Spacer()

                                if let version = store.status?.version {
                                    RelayPill(text: "v\(version)", monospaced: true)
                                }
                            }

                            HStack(spacing: 8) {
                                Button(store.status?.phase == .paused ? "恢复同步" : "暂停同步") {
                                    Task { await store.togglePause() }
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())
                                .disabled(store.status == nil)

                                if store.roomInfo?.isSelfAdmin == true {
                                    Button("邀请设备") {
                                        store.selectedTab = .room
                                        Task {
                                            await store.refreshRoomInfo()
                                            if store.roomInfo?.isSelfAdmin == true {
                                                await store.generateInvite()
                                            }
                                        }
                                    }
                                    .buttonStyle(RelaySecondaryButtonStyle())
                                }

                                Button("房间与设备") { store.selectedTab = .room }
                                    .buttonStyle(RelaySecondaryButtonStyle())

                                Spacer()

                                Button("重启服务") {
                                    Task { await store.restartKernel() }
                                }
                                .buttonStyle(.plain)
                                .font(.callout.weight(.medium))
                                .foregroundStyle(RelayPalette.inkSecondary)
                            }

                            if let banner = store.busyBanner {
                                HStack(spacing: 6) {
                                    ProgressView().controlSize(.small)
                                    Text(banner).font(.caption).foregroundStyle(RelayPalette.inkSecondary)
                                }
                            }
                            if let note = store.actionMessage {
                                Text(note).font(.caption).foregroundStyle(RelayPalette.inkSecondary)
                            }
                        }
                    }

                    RelayCard(padding: 16) {
                        VStack(alignment: .leading, spacing: 12) {
                            HStack(spacing: 10) {
                                Text("最近同步记录")
                                    .font(.headline)
                                    .foregroundStyle(RelayPalette.ink)

                                Spacer()

                                HStack(spacing: 6) {
                                    Image(systemName: "magnifyingglass")
                                        .font(.caption)
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                    TextField("搜索文本或设备…", text: $historyQuery)
                                        .textFieldStyle(.plain)
                                        .font(.caption)
                                        .frame(width: 140)
                                }
                                .padding(.horizontal, 9)
                                .padding(.vertical, 5)
                                .background(RelayPalette.surfaceMuted, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        .stroke(RelayPalette.border, lineWidth: 1)
                                )

                                HStack(spacing: 4) {
                                    ForEach(HistoryFilter.allCases, id: \.self) { chip in
                                        RelayFilterChip(title: chip.rawValue, selected: historyFilter == chip) {
                                            historyFilter = chip
                                        }
                                    }
                                }
                            }

                            if !store.historyAvailable {
                                Text("连接后，这里会显示最近同步的文字和图片。")
                                    .font(.callout)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                                    .padding(.vertical, 12)
                            } else if filteredHistory.isEmpty {
                                Text(store.history.isEmpty
                                     ? "暂无同步记录。在手机或电脑复制文字/图片后会自动显示在这里。"
                                     : "没有匹配的记录。")
                                    .font(.callout)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                                    .padding(.vertical, 12)
                            } else {
                                VStack(spacing: 0) {
                                    ForEach(Array(filteredHistory.prefix(20).enumerated()), id: \.offset) { idx, event in
                                        if idx > 0 {
                                            Divider().overlay(RelayPalette.border)
                                        }
                                        HistoryRow(event: event, isCopied: copiedIndex == idx) {
                                            guard event.kind == "text", !event.preview.isEmpty else { return }
                                            store.copyToPasteboard(event.preview)
                                            copiedIndex = idx
                                            Task {
                                                try? await Task.sleep(nanoseconds: 1_200_000_000)
                                                if copiedIndex == idx { copiedIndex = nil }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .padding(24)
        }
        .task {
            while !Task.isCancelled {
                if store.transfersEnabled && store.roomInfo != nil && NSApp.isActive {
                    if case .success(let data) = await store.makeCLI().run(["room", "transfer", "pending"]) {
                        pendingFiles = (try? JSONDecoder().decode([String].self, from: data))?.count ?? 0
                    } else { pendingFiles = 0 }
                }
                try? await Task.sleep(nanoseconds: 15_000_000_000)
            }
        }
        .task(id: store.status?.server) {
            if store.status != nil && !store.roomLoading { await store.refreshRoomInfo() }
        }
        .onAppear {
            if store.status != nil { hasSeenAgentStatus = true }
        }
        .onChange(of: store.status != nil) { available in
            if available { hasSeenAgentStatus = true }
        }
    }

    private var statusLabel: String {
        switch store.status?.phase {
        case .connected: return "已连接"
        case .reconnecting: return "重连中"
        case .paused: return "已暂停"
        case .stopped, .unknown, .none: return "未运行"
        }
    }
}

private struct UpdateBanner: View {
    let report: UpdateCheckReport
    @ObservedObject var store: AppStore

    var body: some View {
        let latest = report.hubUpdate?.version ?? report.githubUpdate?.version ?? "新版本"
        RelayCard(padding: 11, background: RelayPalette.tealSoft, border: RelayPalette.teal.opacity(0.28)) {
            HStack(spacing: 10) {
                Label("更新公告 · \(latest)", systemImage: "sparkles")
                    .font(.callout.weight(.semibold))
                    .foregroundStyle(RelayPalette.teal)
                Spacer()
                if let hub = report.hubUpdate {
                    Button("下载站下载 \(hub.version)") {
                        store.openExternalURL(hub.url)
                    }
                    .buttonStyle(RelayPrimaryButtonStyle())
                }
                if let github = report.githubUpdate {
                    Button("GitHub 下载") {
                        store.openExternalURL(github.url)
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                }
                Button("稍后再说") { store.dismissUpdateAnnouncement() }
                    .buttonStyle(.plain)
                    .font(.caption)
                    .foregroundStyle(RelayPalette.inkSecondary)
                Button("忽略此版本") { store.ignoreCurrentUpdate() }
                    .buttonStyle(.plain)
                    .font(.caption)
                    .foregroundStyle(RelayPalette.inkSecondary)
            }
        }
    }
}

private struct HistoryRow: View {
    let event: SyncEvent
    let isCopied: Bool
    let onCopy: () -> Void

    var body: some View {
        let clock = HistoryFormatter.clockString(event.ts, timeZone: .current)
        let isSent = event.dir == "out"
        let isImage = event.kind == "image"
        let previewText: String = {
            if let error = event.error, !error.isEmpty { return "同步失败" }
            if isImage { return "图片 · " + HistoryFormatter.bytesLabel(event.bytes) }
            let trimmed = event.preview.replacingOccurrences(of: "\n", with: " ")
            return trimmed.isEmpty ? "(空)" : trimmed
        }()

        HStack(spacing: 10) {
            Text(clock)
                .font(.caption.monospacedDigit())
                .foregroundStyle(RelayPalette.inkSecondary)
                .frame(width: 38, alignment: .leading)
            Image(systemName: isSent ? "arrow.up.right" : "arrow.down.left")
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(isSent ? RelayPalette.inkSecondary : RelayPalette.teal)
                .frame(width: 14)
            Text(isImage ? "图片" : "文本")
                .font(.caption)
                .foregroundStyle(RelayPalette.inkSecondary)
                .frame(width: 28, alignment: .leading)
            Text(previewText)
                .font(.callout)
                .foregroundStyle(RelayPalette.ink)
                .lineLimit(1)
            Spacer(minLength: 8)
            if let device = event.device, !device.isEmpty {
                Text(device)
                    .font(.caption.monospaced())
                    .foregroundStyle(RelayPalette.inkSecondary)
            }
            if !isImage && !event.preview.isEmpty {
                Button(action: onCopy) {
                    Image(systemName: isCopied ? "checkmark" : "doc.on.doc")
                        .font(.system(size: 12))
                        .foregroundStyle(isCopied ? RelayPalette.green : RelayPalette.inkSecondary)
                        .frame(width: 22, height: 22)
                }
                .buttonStyle(.plain)
                .help("复制")
            }
        }
        .padding(.vertical, 8)
    }
}

// MARK: - 房间与设备

private struct RoomTab: View {
    @ObservedObject var store: AppStore

    @State private var serverInput = ""
    @State private var roomNameInput = "我的设备"
    @State private var inviteInput = ""
    @State private var showJoinSection = false
    @State private var pendingKick: RoomMember?
    @State private var confirmLeave = false
    @State private var pendingDissolution: RoomInfo?
    @State private var copiedNotice = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RelayPageHeader("房间与设备") {
                    if store.roomLoading || store.inviteLoading {
                        ProgressView().controlSize(.small)
                    }
                    Button {
                        Task { await store.refreshRoomInfo() }
                    } label: {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                    .disabled(store.roomLoading)
                }

                if let msg = store.roomMessage {
                    RelayCard(padding: 11, background: RelayPalette.surfaceMuted) {
                        Text(msg)
                            .font(.callout)
                            .foregroundStyle(RelayPalette.inkSecondary)
                    }
                }

                if let info = store.roomInfo {
                    if let qr = store.inviteQRImage, let uri = store.inviteURI {
                        RelayCard(padding: 16) {
                            HStack(alignment: .center, spacing: 18) {
                                Image(nsImage: qr)
                                    .interpolation(.none)
                                    .resizable()
                                    .frame(width: 148, height: 148)
                                    .padding(6)
                                    .background(Color.white, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                                            .stroke(RelayPalette.border, lineWidth: 1)
                                    )

                                VStack(alignment: .leading, spacing: 8) {
                                    Text("手机扫码加入房间")
                                        .font(.headline)
                                        .foregroundStyle(RelayPalette.ink)
                                    Text("手机首页点「扫码加入房间」，扫描左侧二维码并确认加入。")
                                        .font(.callout)
                                        .foregroundStyle(RelayPalette.ink)
                                    Text("仅限一次，10 分钟内有效。请勿公开分享。")
                                        .font(.caption)
                                        .foregroundStyle(RelayPalette.inkSecondary)

                                    HStack(spacing: 8) {
                                        Button("复制邀请链接") {
                                            store.copyToPasteboard(uri)
                                            copiedNotice = true
                                        }
                                        .buttonStyle(RelaySecondaryButtonStyle())
                                        Button("重新生成") {
                                            copiedNotice = false
                                            Task { await store.generateInvite() }
                                        }
                                        .buttonStyle(RelaySecondaryButtonStyle())
                                        Spacer()
                                        Button("收起") {
                                            store.inviteQRImage = nil
                                            store.inviteURI = nil
                                        }
                                        .buttonStyle(.plain)
                                        .font(.callout)
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                    }
                                    .padding(.top, 2)

                                    if copiedNotice {
                                        Text("已复制邀请链接（可发送给第二台电脑加入）。")
                                            .font(.caption)
                                            .foregroundStyle(RelayPalette.green)
                                    }
                                }
                            }
                        }
                    }

                    RelayCard(padding: 16) {
                        VStack(alignment: .leading, spacing: 12) {
                            HStack(spacing: 10) {
                                Text("\(info.name) · 共 \(info.members.count) 台设备")
                                    .font(.headline)
                                    .foregroundStyle(RelayPalette.ink)
                                Spacer()
                                if info.isSelfAdmin {
                                    Button {
                                        Task { await store.generateInvite() }
                                    } label: {
                                        Label("生成邀请二维码", systemImage: "qrcode")
                                    }
                                    .buttonStyle(RelayPrimaryButtonStyle())
                                    .disabled(store.inviteLoading)
                                }
                                Button("退出房间") {
                                    confirmLeave = true
                                }
                                .buttonStyle(RelayDestructiveButtonStyle())
                            }

                            Divider().overlay(RelayPalette.border)

                            VStack(spacing: 0) {
                                ForEach(Array(info.members.enumerated()), id: \.element.id) { idx, member in
                                    if idx > 0 { Divider().overlay(RelayPalette.border) }
                                    HStack(spacing: 10) {
                                        Circle()
                                            .fill(member.online ? RelayPalette.green : RelayPalette.offline)
                                            .frame(width: 8, height: 8)
                                        Image(systemName: member.device.lowercased().contains("mac") || member.device.lowercased().contains("studio") ? "laptopcomputer" : "iphone")
                                            .font(.system(size: 14))
                                            .foregroundStyle(RelayPalette.inkSecondary)
                                            .frame(width: 20)
                                        Text(member.device)
                                            .font(.body.weight(.medium))
                                            .foregroundStyle(RelayPalette.ink)
                                        if member.id == info.selfId {
                                            RelayPill(
                                                text: member.admin ? "本机 · 管理员" : "本机",
                                                foreground: RelayPalette.teal,
                                                background: RelayPalette.tealSoft
                                            )
                                        } else {
                                            RelayPill(text: member.admin ? "管理员" : "成员")
                                        }
                                        Spacer()
                                        Text(member.online ? "在线" : "离线")
                                            .font(.caption.weight(.medium))
                                            .foregroundStyle(member.online ? RelayPalette.green : RelayPalette.inkSecondary)
                                        if info.isSelfAdmin && member.id != info.selfId {
                                            Button("移除") {
                                                pendingKick = member
                                            }
                                            .buttonStyle(.plain)
                                            .font(.callout.weight(.medium))
                                            .foregroundStyle(RelayPalette.red)
                                            .padding(.leading, 8)
                                        }
                                    }
                                    .padding(.vertical, 9)
                                }
                            }

                            if info.isSelfAdmin {
                                Divider().overlay(RelayPalette.border)
                                HStack {
                                    Text(info.members.count == 1
                                         ? "目前只有本机。连续离线 30 天后房间会自动清理。"
                                         : "退出后，最早加入的其他设备将接任管理员。")
                                        .font(.caption)
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                    Spacer()
                                    Button("解散房间") { pendingDissolution = info }
                                        .buttonStyle(.plain)
                                        .font(.caption.weight(.semibold))
                                        .foregroundStyle(RelayPalette.red)
                                        .disabled(store.roomLoading)
                                }
                            }
                        }
                    }
                } else {
                    RelayCard(padding: 18) {
                        VStack(alignment: .leading, spacing: 12) {
                            Text("为自己的设备创建房间")
                                .font(.headline)
                                .foregroundStyle(RelayPalette.ink)
                            Text("中转服务器负责转发加密内容。请向提供服务的人索取 HTTPS 地址，或自行部署。已有邀请链接可在下方直接加入。")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                            Link("查看中转服务器部署说明", destination: URL(string: "https://github.com/lioez/cliprelay/blob/main/docs/deploy.md")!)
                                .font(.callout)

                            VStack(alignment: .leading, spacing: 6) {
                                Text("中转服务器地址").font(.caption.weight(.semibold)).foregroundStyle(RelayPalette.inkSecondary)
                                TextField("https://你的服务器域名", text: $serverInput)
                                    .textFieldStyle(.roundedBorder)
                            }
                            VStack(alignment: .leading, spacing: 6) {
                                Text("房间名称").font(.caption.weight(.semibold)).foregroundStyle(RelayPalette.inkSecondary)
                                TextField("房间名称（例如：我的设备）", text: $roomNameInput)
                                    .textFieldStyle(.roundedBorder)
                            }

                            HStack(spacing: 10) {
                                Button("创建并显示二维码") {
                                    Task {
                                        await store.createRoom(server: serverInput, name: roomNameInput, generateInviteAfter: true)
                                    }
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())
                                .disabled(store.roomLoading || roomNameInput.trimmingCharacters(in: .whitespaces).isEmpty)

                                Button("仅创建") {
                                    Task {
                                        await store.createRoom(server: serverInput, name: roomNameInput, generateInviteAfter: false)
                                    }
                                }
                                .buttonStyle(RelaySecondaryButtonStyle())
                                .disabled(store.roomLoading || roomNameInput.trimmingCharacters(in: .whitespaces).isEmpty)
                            }
                        }
                    }

                    RelayCard(padding: 14, background: RelayPalette.surfaceMuted) {
                        DisclosureGroup("通过邀请链接加入已有房间（适用于第二台电脑）", isExpanded: $showJoinSection) {
                            VStack(alignment: .leading, spacing: 10) {
                                SecureField("粘贴 cliprelay://join#...", text: $inviteInput)
                                    .textFieldStyle(.roundedBorder)
                                Button("加入房间") {
                                    let text = inviteInput
                                    inviteInput = ""
                                    Task { await store.joinRoom(inviteText: text) }
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())
                                .disabled(store.roomLoading || inviteInput.trimmingCharacters(in: .whitespaces).isEmpty)
                            }
                            .padding(.top, 10)
                        }
                    }
                }
            }
            .padding(24)
        }
        .onAppear {
            if serverInput.isEmpty {
                serverInput = RoomServerFormatter.defaultOrigin(from: store.status?.server)
            }
        }
        .alert("移除成员？", isPresented: Binding(
            get: { pendingKick != nil },
            set: { if !$0 { pendingKick = nil } }
        )) {
            Button("取消", role: .cancel) { pendingKick = nil }
            Button("移除", role: .destructive) {
                if let target = pendingKick {
                    pendingKick = nil
                    Task { await store.kickMember(target) }
                }
            }
        } message: {
            Text("「\(pendingKick?.device ?? "")」将立即断开，重新加入需要你发出新邀请。")
        }
        .alert("退出房间？", isPresented: $confirmLeave) {
            Button("取消", role: .cancel) {}
            Button("退出房间", role: .destructive) {
                Task { await store.leaveRoom() }
            }
        } message: {
            Text(store.roomInfo?.members.count == 1 ? "本机是最后一台设备，退出会删除房间。" : "仅本机退出。管理员退出后由最早加入的其他设备接任。重新加入需要新邀请。")
        }
        .alert("解散房间？", isPresented: Binding(
            get: { pendingDissolution != nil },
            set: { if !$0 { pendingDissolution = nil } }
        ), presenting: pendingDissolution) { room in
            Button("取消", role: .cancel) {}
            Button("确认解散", role: .destructive) {
                Task { await store.leaveRoom(dissolving: room.room) }
            }
        } message: { room in
            Text("「\(room.name)」的全部 \(room.members.count) 台设备将断开，邀请和房间缓存失效。此操作无法撤销。")
        }
    }
}

// MARK: - 设置

private struct SettingsTab: View {
    @State private var usbBusy = false
    @State private var usbMessage = ""
    @ObservedObject var store: AppStore
    @State private var deviceName = ""

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RelayPageHeader("设置")

                RelayCard {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("同步配置")
                            .font(.headline)
                            .foregroundStyle(RelayPalette.ink)

                        HStack {
                            Text("本机设备名")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            TextField("macbook-air", text: $deviceName)
                                .textFieldStyle(.roundedBorder)
                                .frame(width: 210)
                            Button("保存") {
                                let trimmed = deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
                                guard !trimmed.isEmpty else { return }
                                Task { await store.saveConfig(device: trimmed) }
                            }
                            .buttonStyle(RelaySecondaryButtonStyle())
                            .disabled(deviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        }

                        Divider().overlay(RelayPalette.border)

                        HStack {
                            Text("同步图片")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            Toggle("", isOn: Binding(
                                get: { store.config.images ?? true },
                                set: { value in Task { await store.saveConfig(images: value) } }
                            ))
                            .toggleStyle(.switch)
                            .labelsHidden()
                        }

                        Divider().overlay(RelayPalette.border)

                        HStack {
                            Text("单条大小上限")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            RelaySegmentedControl(
                                options: SizeLimits.allMiB.map { (value: $0, label: "\($0) MiB") },
                                selection: Binding(
                                    get: { max(1, (store.config.maxBytes ?? (2 * 1024 * 1024)) / (1024 * 1024)) },
                                    set: { mib in Task { await store.saveConfig(maxBytes: mib * 1024 * 1024) } }
                                ),
                                monospaced: true
                            )
                        }
                    }
                }

                RelayCard {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("高级功能")
                            .font(.headline)
                            .foregroundStyle(RelayPalette.ink)

                        HStack(alignment: .center, spacing: 12) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("手机 USB 文字增强")
                                    .font(.callout.weight(.medium))
                                    .foregroundStyle(RelayPalette.ink)
                                Text("先在 Android 剪贴桥的设置中打开「USB 文字增强」，再用数据线连接已允许 USB 调试的手机。同签更新会自动重连。")
                                    .font(.caption)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                            }
                            Spacer()
                            Button(usbBusy ? "正在激活…" : "激活手机增强") {
                                usbBusy = true
                                usbMessage = ""
                                Task {
                                    usbMessage = await USBActivation.activate()
                                    usbBusy = false
                                }
                            }
                            .buttonStyle(RelaySecondaryButtonStyle())
                            .disabled(usbBusy)
                        }
                        if !usbMessage.isEmpty {
                            Text(usbMessage)
                                .font(.callout)
                                .foregroundStyle(RelayPalette.teal)
                        }

                        Divider().overlay(RelayPalette.border)

                        HStack(alignment: .center, spacing: 12) {
                            VStack(alignment: .leading, spacing: 3) {
                                Text("文件传输与报告共享")
                                    .font(.callout.weight(.medium))
                                    .foregroundStyle(RelayPalette.ink)
                                Text("按需发送原图、视频和文件。双方都需开启，接收前确认。")
                                    .font(.caption)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                            }
                            Spacer()
                            Toggle("", isOn: $store.transfersEnabled)
                                .toggleStyle(.switch)
                                .labelsHidden()
                        }
                    }
                }

                RelayCard {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("运行与轻量模式")
                            .font(.headline)
                            .foregroundStyle(RelayPalette.ink)

                        HStack {
                            Text("登录时自动启动")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            Toggle("", isOn: Binding(
                                get: { store.launchAtLogin },
                                set: { store.setLaunchAtLogin($0) }
                            ))
                            .toggleStyle(.switch)
                            .labelsHidden()
                        }

                        Divider().overlay(RelayPalette.border)

                        HStack {
                            Text("关闭主窗口后自动进入轻量模式")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            Picker("", selection: $store.autoLightweightMinutes) {
                                Text("关闭（保持在菜单栏）").tag(0)
                                Text("5 分钟后").tag(5)
                                Text("15 分钟后").tag(15)
                                Text("30 分钟后").tag(30)
                            }
                            .labelsHidden()
                            .frame(width: 190)
                        }

                        HStack {
                            Button("立即进入轻量模式") {
                                Task { await store.enterLightweightMode() }
                            }
                            .buttonStyle(RelaySecondaryButtonStyle())
                            Spacer()
                            Button("停止后台并完全退出") {
                                Task { await store.stopKernelAndQuit() }
                            }
                            .buttonStyle(RelayDestructiveButtonStyle())
                        }
                        .padding(.top, 2)
                    }
                }

                HStack(alignment: .top, spacing: 14) {
                    RelayCard {
                        VStack(alignment: .leading, spacing: 12) {
                            Text("日志与排查")
                                .font(.headline)
                                .foregroundStyle(RelayPalette.ink)
                            HStack(spacing: 8) {
                                Button("打开运行日志") { store.openRuntimeLog() }
                                    .buttonStyle(RelaySecondaryButtonStyle())
                                Button("打开故障日志目录") { store.openFaultDirectory() }
                                    .buttonStyle(RelaySecondaryButtonStyle())
                            }
                        }
                    }
                    .frame(maxWidth: 320)

                    RelayCard {
                        VStack(alignment: .leading, spacing: 12) {
                            HStack {
                                Text("关于与更新")
                                    .font(.headline)
                                    .foregroundStyle(RelayPalette.ink)
                                Spacer()
                                Text(store.appBuildNumber > 0 ? "当前版本 v\(store.appVersion) (\(store.appBuildNumber))" : "当前版本 v\(store.appVersion)")
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(RelayPalette.inkSecondary)
                            }
                            HStack(spacing: 8) {
                                Button {
                                    Task { await store.checkForUpdates() }
                                } label: {
                                    HStack(spacing: 6) {
                                        if store.updateChecking { ProgressView().controlSize(.small) }
                                        Text(store.updateChecking ? "正在检查…" : "检查更新")
                                    }
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())
                                .disabled(store.updateChecking)

                                Button("从下载站下载") {
                                    store.openExternalURL(UpdateChecker.hubPageURL)
                                }
                                .buttonStyle(RelaySecondaryButtonStyle())

                                Button("在 GitHub 查看") {
                                    store.openExternalURL(UpdateChecker.githubReleasesURL)
                                }
                                .buttonStyle(RelaySecondaryButtonStyle())
                            }
                            if let msg = store.updateMessage {
                                Text(msg)
                                    .font(.caption)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                            }
                        }
                    }
                }
            }
            .padding(24)
        }
        .onAppear {
            deviceName = store.status?.device ?? store.config.device ?? ""
        }
        .onChange(of: store.config.device) { next in
            if deviceName.isEmpty, let next {
                deviceName = next
            }
        }
    }
}

// MARK: - 故障日志

private struct FaultsTab: View {
    @ObservedObject var store: AppStore

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RelayPageHeader("故障日志") {
                    RelaySegmentedControl(
                        options: [(value: false, label: "本机"), (value: true, label: "当前房间")],
                        selection: Binding(
                            get: { store.faultsRemote },
                            set: { remote in Task { await store.refreshFaults(remote: remote) } }
                        )
                    )
                    if store.faultsLoading {
                        ProgressView().controlSize(.small)
                    }
                    Button {
                        Task { await store.refreshFaults() }
                    } label: {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                    .disabled(store.faultsLoading)

                    Button {
                        store.openFaultDirectory()
                    } label: {
                        Label("打开目录", systemImage: "folder")
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                }

                RelayCard(padding: 11, background: RelayPalette.surfaceMuted) {
                    Label("联网后自动上报故障码和版本。房间成员可查看设备名和故障记录。", systemImage: "info.circle")
                        .font(.caption)
                        .foregroundStyle(RelayPalette.inkSecondary)
                }

                if let msg = store.faultsMessage {
                    RelayCard(padding: 12, background: RelayPalette.amberSoft) {
                        Text(msg)
                            .font(.callout)
                            .foregroundStyle(RelayPalette.amber)
                    }
                }

                if store.faults.isEmpty && !store.faultsLoading && store.faultsMessage == nil {
                    RelayCard(padding: 36) {
                        VStack(spacing: 6) {
                            Image(systemName: "checkmark.seal")
                                .font(.system(size: 24))
                                .foregroundStyle(RelayPalette.green)
                            Text("暂无故障记录")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        .frame(maxWidth: .infinity)
                    }
                } else {
                    VStack(spacing: 10) {
                        ForEach(store.faults) { record in
                            RelayCard(padding: 15) {
                                VStack(alignment: .leading, spacing: 6) {
                                    HStack(spacing: 8) {
                                        Text(record.summary)
                                            .font(.body.weight(.semibold))
                                            .foregroundStyle(RelayPalette.ink)
                                            .layoutPriority(1)
                                        Spacer()
                                        Text(record.source)
                                            .font(.caption.monospaced())
                                            .foregroundStyle(RelayPalette.inkSecondary)
                                        if let code = record.httpStatus {
                                            RelayPill(
                                                text: "HTTP \(code)",
                                                foreground: RelayPalette.amber,
                                                background: RelayPalette.amberSoft,
                                                monospaced: true
                                            )
                                        }
                                    }
                                    Text(record.advice)
                                        .font(.callout)
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                        .fixedSize(horizontal: false, vertical: true)
                                    Text("\(record.timeText) · \(record.fault) · v\(record.version)")
                                        .font(.caption.monospaced())
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                }
                            }
                        }
                    }
                }
            }
            .padding(24)
        }
    }
}
