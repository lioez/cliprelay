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
        } else {
            let hosting = NSHostingController(rootView: DashboardView(store: store))
            let win = NSWindow(contentViewController: hosting)
            win.title = "剪贴桥"
            win.styleMask = [.titled, .closable, .miniaturizable, .resizable, .fullSizeContentView]
            win.titlebarAppearsTransparent = false
            win.setContentSize(NSSize(width: 760, height: 520))
            win.minSize = NSSize(width: 660, height: 440)
            win.isReleasedWhenClosed = false
            win.delegate = self
            win.center()
            win.makeKeyAndOrderFront(nil)
            NSApp.activate(ignoringOtherApps: true)
            self.window = win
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

    func windowShouldClose(_ sender: NSWindow) -> Bool {
        sender.orderOut(nil)
        NSApp.setActivationPolicy(.accessory)
        store.scheduleAutoLightweightIfNeeded()
        return false
    }
}

private struct DashboardView: View {
    @ObservedObject var store: AppStore

    var body: some View {
        NavigationSplitView {
            List(DashboardTab.allCases, selection: $store.selectedTab) { tab in
                Label(tab.rawValue, systemImage: tab.systemImage)
                    .tag(tab)
            }
            .listStyle(.sidebar)
            .navigationSplitViewColumnWidth(min: 150, ideal: 170, max: 210)
            .safeAreaInset(edge: .bottom) {
                VStack(alignment: .leading, spacing: 8) {
                    Divider()
                    HStack(spacing: 6) {
                        Circle()
                            .fill(tintColor(store.statusTint))
                            .frame(width: 8, height: 8)
                        Text(store.statusLine)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Button {
                        Task { await store.enterLightweightMode() }
                    } label: {
                        Label("进入轻量模式", systemImage: "leaf")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.small)
                    .help("关闭界面释放内存，后台 Rust 内核继续静默同步剪贴板")
                }
                .padding(12)
            }
        } detail: {
            Group {
                switch store.selectedTab {
                case .overview:
                    OverviewTab(store: store)
                case .room:
                    RoomTab(store: store)
                case .settings:
                    SettingsTab(store: store)
                case .faults:
                    FaultsTab(store: store)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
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

    private func tintColor(_ tint: StatusTint) -> Color {
        switch tint {
        case .green: return .green
        case .yellow: return .yellow
        case .orange: return .orange
        case .gray: return .secondary
        }
    }
}

// MARK: - 概览

private struct OverviewTab: View {
    @ObservedObject var store: AppStore

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                GroupBox {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(store.statusLine)
                                    .font(.title2.weight(.semibold))
                                if let server = store.status?.server {
                                    Text(server)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                        .textSelection(.enabled)
                                }
                            }
                            Spacer()
                            if let version = store.status?.version {
                                Text("v\(version)")
                                    .font(.caption.monospaced())
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3)
                                    .background(.quaternary, in: Capsule())
                            }
                        }

                        HStack(spacing: 10) {
                            Button(store.status?.phase == .paused ? "恢复同步" : "暂停同步") {
                                Task { await store.togglePause() }
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(store.status == nil)

                            Button("生成邀请二维码") {
                                store.selectedTab = .room
                                Task {
                                    await store.refreshRoomInfo()
                                    if store.roomInfo?.isSelfAdmin == true {
                                        await store.generateInvite()
                                    }
                                }
                            }
                            .buttonStyle(.bordered)

                            Button("重启后台内核") {
                                Task { await store.restartKernel() }
                            }
                            .buttonStyle(.bordered)

                            Spacer()

                            Button {
                                Task { await store.enterLightweightMode() }
                            } label: {
                                Label("轻量模式", systemImage: "leaf")
                            }
                            .buttonStyle(.bordered)
                        }

                        if let banner = store.busyBanner {
                            HStack(spacing: 6) {
                                ProgressView().controlSize(.small)
                                Text(banner).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        if let note = store.actionMessage {
                            Text(note).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    .padding(6)
                }

                GroupBox {
                    HStack(spacing: 12) {
                        Image(systemName: "leaf.fill")
                            .font(.title3)
                            .foregroundStyle(.green)
                        VStack(alignment: .leading, spacing: 2) {
                            Text("轻量模式（仅留超轻后台内核）")
                                .font(.headline)
                            Text("关闭界面与菜单栏释放全部 UI 内存，仅保留几 MB 的 Rust 后台进程继续无感同步。需要操作时重新打开「剪贴桥」即可恢复界面。")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                        Spacer()
                        Button("立即进入") {
                            Task { await store.enterLightweightMode() }
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding(4)
                }

                GroupBox("最近同步记录") {
                    if !store.historyAvailable {
                        Text("后台内核未连接，暂无法读取同步记录。")
                            .font(.callout)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(6)
                    } else if store.history.isEmpty {
                        Text("暂无同步记录。在手机或电脑复制文字/图片后会自动显示在这里。")
                            .font(.callout)
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(6)
                    } else {
                        let lines = HistoryFormatter.lines(for: store.history, limit: 20)
                        VStack(alignment: .leading, spacing: 6) {
                            ForEach(Array(lines.enumerated()), id: \.offset) { idx, line in
                                Text(line)
                                    .font(.callout)
                                    .lineLimit(1)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                if idx + 1 < lines.count {
                                    Divider()
                                }
                            }
                        }
                        .padding(6)
                    }
                }
            }
            .padding(20)
        }
    }
}

// MARK: - 房间与设备

private struct RoomTab: View {
    @ObservedObject var store: AppStore

    @State private var serverInput = ""
    @State private var roomNameInput = ""
    @State private var inviteInput = ""
    @State private var showJoinSection = false
    @State private var pendingKick: RoomMember?
    @State private var confirmLeave = false
    @State private var copiedNotice = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("房间与设备")
                        .font(.title2.weight(.semibold))
                    Spacer()
                    if store.roomLoading || store.inviteLoading {
                        ProgressView().controlSize(.small)
                    }
                    Button("刷新") {
                        Task { await store.refreshRoomInfo() }
                    }
                    .disabled(store.roomLoading)
                }

                if let msg = store.roomMessage {
                    Text(msg)
                        .font(.callout)
                        .foregroundStyle(.secondary)
                        .padding(10)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 8))
                }

                if let info = store.roomInfo {
                    GroupBox {
                        VStack(alignment: .leading, spacing: 12) {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(info.name)
                                        .font(.title3.weight(.semibold))
                                    Text("共 \(info.members.count) 台设备")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if info.isSelfAdmin {
                                    Button {
                                        Task { await store.generateInvite() }
                                    } label: {
                                        Label("生成邀请二维码", systemImage: "qrcode")
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .disabled(store.inviteLoading)
                                }
                                Button("退出房间", role: .destructive) {
                                    confirmLeave = true
                                }
                                .buttonStyle(.bordered)
                            }

                            Divider()

                            ForEach(info.members, id: \.id) { member in
                                HStack {
                                    Circle()
                                        .fill(member.online ? Color.green : Color.secondary.opacity(0.4))
                                        .frame(width: 8, height: 8)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(member.device)
                                            .font(.body.weight(.medium))
                                        HStack(spacing: 6) {
                                            if member.id == info.selfId {
                                                Text("本机")
                                            }
                                            Text(member.admin ? "管理员" : "成员")
                                            Text(member.online ? "在线" : "离线")
                                        }
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if info.isSelfAdmin && member.id != info.selfId {
                                        Button("移除", role: .destructive) {
                                            pendingKick = member
                                        }
                                        .buttonStyle(.bordered)
                                        .controlSize(.small)
                                    }
                                }
                                .padding(.vertical, 2)
                            }
                        }
                        .padding(6)
                    }

                    if let qr = store.inviteQRImage, let uri = store.inviteURI {
                        GroupBox("手机扫码加入房间") {
                            HStack(alignment: .top, spacing: 18) {
                                Image(nsImage: qr)
                                    .interpolation(.none)
                                    .resizable()
                                    .frame(width: 220, height: 220)
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                                VStack(alignment: .leading, spacing: 10) {
                                    Text("在手机端打开「剪贴桥 → 设置 → 房间与设备 → 扫码加入」，直接扫描左侧二维码。")
                                        .font(.callout)
                                    Text("单次有效，10 分钟后自动过期。")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    HStack(spacing: 8) {
                                        Button("复制邀请链接") {
                                            store.copyToPasteboard(uri)
                                            copiedNotice = true
                                        }
                                        .buttonStyle(.bordered)
                                        Button("重新生成") {
                                            copiedNotice = false
                                            Task { await store.generateInvite() }
                                        }
                                        .buttonStyle(.bordered)
                                        Button("收起") {
                                            store.inviteQRImage = nil
                                            store.inviteURI = nil
                                        }
                                        .buttonStyle(.plain)
                                    }
                                    if copiedNotice {
                                        Text("已复制邀请链接（可发送给第二台电脑加入）。")
                                            .font(.caption)
                                            .foregroundStyle(.green)
                                    }
                                }
                            }
                            .padding(8)
                        }
                    }
                } else {
                    GroupBox("创建新版房间（推荐在电脑创建，手机直接扫码加入）") {
                        VStack(alignment: .leading, spacing: 10) {
                            TextField("中转服务器地址（如 https://clip.example.com）", text: $serverInput)
                                .textFieldStyle(.roundedBorder)
                            TextField("房间名称（例如：我的设备）", text: $roomNameInput)
                                .textFieldStyle(.roundedBorder)
                            HStack(spacing: 10) {
                                Button("创建并显示二维码") {
                                    Task {
                                        await store.createRoom(
                                            server: serverInput,
                                            name: roomNameInput,
                                            generateInviteAfter: true
                                        )
                                    }
                                }
                                .buttonStyle(.borderedProminent)
                                .disabled(store.roomLoading || roomNameInput.trimmingCharacters(in: .whitespaces).isEmpty)

                                Button("仅创建") {
                                    Task {
                                        await store.createRoom(
                                            server: serverInput,
                                            name: roomNameInput,
                                            generateInviteAfter: false
                                        )
                                    }
                                }
                                .buttonStyle(.bordered)
                                .disabled(store.roomLoading || roomNameInput.trimmingCharacters(in: .whitespaces).isEmpty)
                            }
                        }
                        .padding(6)
                    }

                    DisclosureGroup("通过邀请链接加入已有房间（适用于第二台电脑）", isExpanded: $showJoinSection) {
                        VStack(alignment: .leading, spacing: 10) {
                            SecureField("粘贴 cliprelay://join#...", text: $inviteInput)
                                .textFieldStyle(.roundedBorder)
                            Button("加入房间") {
                                let text = inviteInput
                                inviteInput = ""
                                Task { await store.joinRoom(inviteText: text) }
                            }
                            .buttonStyle(.bordered)
                            .disabled(store.roomLoading || inviteInput.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                        .padding(.top, 8)
                    }
                    .padding(10)
                    .background(.quaternary.opacity(0.35), in: RoundedRectangle(cornerRadius: 8))
                }
            }
            .padding(20)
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
            Text("退出后会清空本机房间凭据，重新加入需要管理员发出新邀请。")
        }
    }
}

// MARK: - 设置

private struct SettingsTab: View {
    @ObservedObject var store: AppStore
    @State private var deviceName = ""

    var body: some View {
        Form {
            Section("同步配置") {
                HStack {
                    TextField("本机设备名", text: $deviceName)
                    Button("保存") {
                        let trimmed = deviceName.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmed.isEmpty else { return }
                        Task { await store.saveConfig(device: trimmed) }
                    }
                    .disabled(deviceName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }

                Toggle("同步图片", isOn: Binding(
                    get: { store.config.images ?? true },
                    set: { value in Task { await store.saveConfig(images: value) } }
                ))

                Picker("单条大小上限", selection: Binding(
                    get: { max(1, (store.config.maxBytes ?? (2 * 1024 * 1024)) / (1024 * 1024)) },
                    set: { mib in Task { await store.saveConfig(maxBytes: mib * 1024 * 1024) } }
                )) {
                    ForEach(SizeLimits.allMiB, id: \.self) { mib in
                        Text("\(mib) MiB").tag(mib)
                    }
                }
            }

            Section("运行与轻量模式") {
                Toggle("登录时自动启动", isOn: Binding(
                    get: { store.launchAtLogin },
                    set: { store.setLaunchAtLogin($0) }
                ))

                Picker("关闭主窗口后自动进入轻量模式", selection: $store.autoLightweightMinutes) {
                    Text("关闭（保持在菜单栏）").tag(0)
                    Text("5 分钟后").tag(5)
                    Text("15 分钟后").tag(15)
                    Text("30 分钟后").tag(30)
                }

                HStack {
                    Button("立即进入轻量模式") {
                        Task { await store.enterLightweightMode() }
                    }
                    Spacer()
                    Button("停止后台并完全退出", role: .destructive) {
                        Task { await store.stopKernelAndQuit() }
                    }
                }
            }

            Section("日志与排查") {
                HStack(spacing: 12) {
                    Button("打开运行日志") { store.openRuntimeLog() }
                    Button("打开故障日志目录") { store.openFaultDirectory() }
                }
            }

            Section("关于与更新") {
                LabeledContent("当前版本") {
                    Text(store.appBuildNumber > 0 ? "v\(store.appVersion) (\(store.appBuildNumber))" : "v\(store.appVersion)")
                        .monospacedDigit()
                        .foregroundStyle(.secondary)
                }

                HStack(spacing: 10) {
                    Button {
                        Task { await store.checkForUpdates() }
                    } label: {
                        HStack(spacing: 6) {
                            if store.updateChecking {
                                ProgressView().controlSize(.small)
                            }
                            Text(store.updateChecking ? "正在检查…" : "检查更新")
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(store.updateChecking)

                    Button("从下载站下载") {
                        store.openExternalURL(UpdateChecker.hubPageURL)
                    }
                    .buttonStyle(.bordered)

                    Button("在 GitHub 查看") {
                        store.openExternalURL(UpdateChecker.githubReleasesURL)
                    }
                    .buttonStyle(.bordered)
                }

                if let msg = store.updateMessage {
                    Text(msg)
                        .font(.callout)
                        .foregroundStyle(.secondary)
                }

                if let report = store.updateReport, report.hasUpdate {
                    VStack(alignment: .leading, spacing: 8) {
                        if let notes = report.hubUpdate?.notes, !notes.isEmpty {
                            ForEach(notes, id: \.self) { note in
                                Text("• \(note)")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                        HStack(spacing: 10) {
                            if let hub = report.hubUpdate {
                                Button("从下载站下载 \(hub.version)") {
                                    store.openExternalURL(hub.url)
                                }
                                .buttonStyle(.borderedProminent)
                            }
                            if let gh = report.githubUpdate {
                                Button("在 GitHub 查看 \(gh.version)") {
                                    store.openExternalURL(gh.url)
                                }
                                .buttonStyle(.bordered)
                            }
                        }
                    }
                    .padding(.top, 4)
                }
            }
        }
        .formStyle(.grouped)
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
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Picker("", selection: Binding(
                    get: { store.faultsRemote },
                    set: { remote in Task { await store.refreshFaults(remote: remote) } }
                )) {
                    Text("本机").tag(false)
                    Text("当前房间").tag(true)
                }
                .pickerStyle(.segmented)
                .frame(width: 200)

                Spacer()
                if store.faultsLoading {
                    ProgressView().controlSize(.small)
                }
                Button("刷新") {
                    Task { await store.refreshFaults() }
                }
                .disabled(store.faultsLoading)
                Button("打开目录") {
                    store.openFaultDirectory()
                }
            }

            Text("已联网时会自动上报脱敏故障码与版本，同房间所有设备均可查看排查。")
                .font(.caption)
                .foregroundStyle(.secondary)

            if let msg = store.faultsMessage {
                Text(msg)
                    .font(.callout)
                    .foregroundStyle(.secondary)
            }

            if store.faults.isEmpty && !store.faultsLoading && store.faultsMessage == nil {
                Text("暂无故障记录。")
                    .font(.callout)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .center)
            } else {
                List(store.faults) { record in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(record.fault)
                                .font(.body.monospaced().weight(.medium))
                            if let code = record.httpStatus {
                                Text("HTTP \(code)")
                                    .font(.caption.monospaced())
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 1)
                                    .background(.orange.opacity(0.2), in: Capsule())
                            }
                            Spacer()
                            Text(record.source)
                                .font(.caption)
                                .padding(.horizontal, 6)
                                .padding(.vertical, 2)
                                .background(.quaternary, in: Capsule())
                        }
                        Text("\(record.timeText) · v\(record.version)")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 2)
                }
                .listStyle(.inset)
            }
        }
        .padding(20)
    }
}
