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
            win.setContentSize(NSSize(width: 840, height: 600))
            win.minSize = NSSize(width: 720, height: 480)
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

private enum RelayPalette {
    static let canvas = adaptive(0xFAF8F5, 0x141817)
    static let surface = adaptive(0xFDFBFA, 0x1E2422)
    static let teal = adaptive(0x036A71, 0x81D8D6)
    static let ink = adaptive(0x27251E, 0xF3F1EA)

    private static func adaptive(_ light: Int, _ dark: Int) -> Color {
        Color(nsColor: NSColor(name: nil) { appearance in
            let rgb = appearance.bestMatch(from: [.darkAqua, .aqua]) == .darkAqua ? dark : light
            return NSColor(srgbRed: CGFloat(rgb >> 16) / 255,
                           green: CGFloat((rgb >> 8) & 255) / 255,
                           blue: CGFloat(rgb & 255) / 255, alpha: 1)
        })
    }
}

private struct RelaySectionStyle: GroupBoxStyle {
    func makeBody(configuration: Configuration) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            configuration.label.font(.headline)
            configuration.content.frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(14)
        .background(RelayPalette.surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(.primary.opacity(0.07)))
    }
}

private struct PairingGuide: View {
    let openRoom: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Image(systemName: "laptopcomputer.and.iphone")
                    .font(.system(size: 32))
                    .foregroundStyle(RelayPalette.teal)
                Text("让手机和电脑共享剪贴板").font(.title2.bold())
            }
            Label("在这台 Mac 上创建房间，生成邀请二维码。", systemImage: "1.circle.fill")
            Label("打开安卓手机上的剪贴桥，点「扫码加入房间」。", systemImage: "2.circle.fill")
            Label("在 Mac 复制一句话，到手机便签中长按粘贴。", systemImage: "3.circle.fill")
            Divider()
            Text("同一房间的设备会收到你复制的内容。只邀请你信任的设备。")
                .font(.callout).foregroundStyle(.secondary)
            Button("打开房间与设备", action: openRoom)
                .buttonStyle(.borderedProminent).controlSize(.large)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(22)
        .foregroundStyle(RelayPalette.ink)
        .background(RelayPalette.surface, in: RoundedRectangle(cornerRadius: 14))
    }
}

private struct DashboardView: View {
    @ObservedObject var store: AppStore

    var body: some View {
        NavigationSplitView {
            List(DashboardTab.allCases.filter { $0 != .transfers || store.transfersEnabled }, selection: $store.selectedTab) { tab in
                Label(tab.rawValue, systemImage: tab.systemImage)
                    .padding(.vertical, 4)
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
        .groupBoxStyle(RelaySectionStyle())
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
    @State private var pendingFiles = 0
    @AppStorage("hasSeenAgentStatus") private var hasSeenAgentStatus = false
    @State private var showGuide = false
    @ObservedObject var store: AppStore

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if store.showUpdateAnnouncement, let report = store.updateReport, report.hasUpdate {
                    GroupBox {
                        VStack(alignment: .leading, spacing: 10) {
                            HStack {
                                Label(
                                    "更新公告 · \(report.hubUpdate?.version ?? report.githubUpdate?.version ?? "新版本")",
                                    systemImage: "sparkles"
                                )
                                .font(.headline)
                                .foregroundStyle(RelayPalette.teal)
                                Spacer()
                                Button("忽略此版本") { store.ignoreCurrentUpdate() }
                                    .buttonStyle(.borderless)
                                    .foregroundStyle(.secondary)
                                    .controlSize(.small)
                                Button("稍后再说") { store.dismissUpdateAnnouncement() }
                                    .buttonStyle(.borderless)
                                    .controlSize(.small)
                            }
                            let notes = report.hubUpdate?.notes ?? []
                            if !notes.isEmpty {
                                VStack(alignment: .leading, spacing: 4) {
                                    ForEach(notes, id: \.self) { note in
                                        Text("• \(note)")
                                            .font(.callout)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            } else {
                                Text(report.summaryLine())
                                    .font(.callout)
                                    .foregroundStyle(.secondary)
                            }
                            HStack(spacing: 8) {
                                if let hub = report.hubUpdate {
                                    Button("下载站下载 \(hub.version)") {
                                        store.openExternalURL(hub.url)
                                    }
                                    .buttonStyle(.borderedProminent)
                                    .controlSize(.small)
                                }
                                if let github = report.githubUpdate {
                                    Button("GitHub 下载 \(github.version)") {
                                        store.openExternalURL(github.url)
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.small)
                                }
                            }
                        }
                    }
                }
                HStack {
                    Text("同步概览").font(.title2.bold())
                    Spacer()
                    if hasSeenAgentStatus || !store.statusFailed {
                        Button(showGuide ? "收起指南" : "配对指南") { showGuide.toggle() }
                            .buttonStyle(.link)
                    }
                }
                if store.transfersEnabled && pendingFiles > 0 {
                    Button("有 \(pendingFiles) 个文件等待接收，选择保存位置…") { store.selectedTab = .transfers }
                        .buttonStyle(.borderedProminent)
                }
                if (!hasSeenAgentStatus && store.statusFailed) || showGuide {
                    PairingGuide { store.selectedTab = .room }
                }
                GroupBox {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Label(store.statusLine, systemImage: "arrow.triangle.2.circlepath")
                                    .font(.title2.weight(.semibold))
                                if let info = store.roomInfo {
                                    Button {
                                        store.selectedTab = .room
                                    } label: {
                                        Text("\(info.name) · \(info.members.count) 台设备 · 本机是\(info.isSelfAdmin ? "管理员" : "成员")")
                                    }
                                    .buttonStyle(.link)
                                }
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
                                .buttonStyle(.bordered)
                            }
                            Button("房间与设备") { store.selectedTab = .room }
                                .buttonStyle(.bordered)
                            Button("重启服务") {
                                Task { await store.restartKernel() }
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

                GroupBox("最近同步记录") {
                    if !store.historyAvailable {
                        Text("连接后，这里会显示最近同步的文字和图片。")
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
                                    .font(.body)
                                    .padding(.vertical, 4)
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
            .padding(24)
        }
        .task {
            while !Task.isCancelled {
                if store.transfersEnabled && store.roomInfo != nil && NSApp.isActive {
                    if case .success(let data) = await store.makeCLI().run(["room","transfer","pending"]) {
                        pendingFiles = (try? JSONDecoder().decode([String].self, from:data))?.count ?? 0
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
                    if let qr = store.inviteQRImage, let uri = store.inviteURI {
                        GroupBox("手机扫码加入房间") {
                            HStack(alignment: .top, spacing: 18) {
                                Image(nsImage: qr)
                                    .interpolation(.none)
                                    .resizable()
                                    .frame(width: 220, height: 220)
                                    .clipShape(RoundedRectangle(cornerRadius: 10))
                                VStack(alignment: .leading, spacing: 10) {
                                    Text("手机首页点「扫码加入房间」，扫描左侧二维码并确认加入。")
                                        .font(.callout)
                                    Text("仅限一次，10 分钟内有效。请勿公开分享。配对后在 Mac 复制文字，到手机便签长按粘贴。")
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                    VStack(alignment: .leading, spacing: 8) {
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

                            if info.isSelfAdmin {
                                HStack {
                                    Text(info.members.count == 1 ? "目前只有本机。连续离线 30 天后房间会自动清理。" : "退出后，最早加入的其他设备将接任管理员。")
                                        .font(.caption).foregroundStyle(.secondary)
                                    Spacer()
                                    Button("解散房间", role: .destructive) { pendingDissolution = info }
                                        .disabled(store.roomLoading)
                                }
                            }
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

                } else {
                    GroupBox("为自己的设备创建房间") {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("中转服务器负责转发加密内容。请向提供服务的人索取 HTTPS 地址，或自行部署。已有邀请链接可在下方直接加入。")
                                .foregroundStyle(.secondary)
                            Link("查看中转服务器部署说明", destination: URL(string: "https://github.com/lioez/cliprelay/blob/main/docs/deploy.md")!)
                            Text("中转服务器地址").font(.headline)
                            TextField("https://你的服务器域名", text: $serverInput)
                                .textFieldStyle(.roundedBorder)
                            Text("房间名称").font(.headline)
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

            Section("高级功能") {
                VStack(alignment: .leading, spacing: 5) {
                    Button(usbBusy ? "正在激活…" : "激活手机增强") {
                        usbBusy = true
                        usbMessage = ""
                        Task {
                            usbMessage = await USBActivation.activate()
                            usbBusy = false
                        }
                    }
                    .disabled(usbBusy)
                    Text("先在 Android 剪贴桥的设置中打开「USB 文字增强」，再用数据线连接已允许 USB 调试的手机。")
                        .font(.caption).foregroundStyle(.secondary)
                    if !usbMessage.isEmpty { Text(usbMessage).font(.callout) }
                }
                Toggle("文件传输与报告共享", isOn: $store.transfersEnabled)
                Text("按需发送原图、视频和文件。双方都需开启，接收前确认。")
                    .font(.caption).foregroundStyle(.secondary)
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
        .scrollContentBackground(.hidden)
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
            Text("故障日志").font(.title2.bold())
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

            Text("联网后自动上报故障码和版本。房间成员可查看设备名和故障记录。")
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
                            Text(record.summary)
                                .font(.headline).layoutPriority(1)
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
                        Text(record.advice)
                            .fixedSize(horizontal: false, vertical: true)
                        Text("\(record.timeText) · \(record.fault) · v\(record.version)")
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
