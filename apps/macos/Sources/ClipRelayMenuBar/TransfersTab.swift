import AppKit
import ClipRelayCore
import SwiftUI
import UniformTypeIdentifiers

private func fileSymbol(for name: String) -> String {
    let ext = (name as NSString).pathExtension.lowercased()
    switch ext {
    case "mp4", "mov", "mkv", "avi", "webm", "m4v": return "film"
    case "jpg", "jpeg", "png", "webp", "heic", "gif": return "photo"
    case "zip", "rar", "7z", "tar", "gz": return "archivebox"
    case "pdf", "doc", "docx", "txt", "md", "json": return "doc.text"
    default: return "doc"
    }
}

struct TransfersTab: View {
    @ObservedObject var store: AppStore
    @State private var selectedMemberId = ""
    @State private var shareReport = false
    @State private var dropTargeted = false
    @State private var pendingOpenExecutable: (url: URL, appURL: URL?, chooseOther: Bool)?

    private func receive(_ item: Delivery, _ route: String) {
        guard let url = store.resolveReceiveDestination(for: item) else { return }
        store.startReceive(item, route: route, destination: url)
    }

    private func queuedFileSize(_ url: URL) -> String {
        let values = try? url.resourceValues(forKeys: [.fileSizeKey])
        guard let bytes = values?.fileSize else { return "" }
        return ByteCountFormatter.string(fromByteCount: Int64(bytes), countStyle: .binary)
    }

    private var otherMembers: [RoomMember] {
        store.roomInfo?.otherMembers ?? []
    }

    private var effectiveMemberId: String {
        if otherMembers.contains(where: { $0.id == selectedMemberId }) {
            return selectedMemberId
        }
        return otherMembers.first?.id ?? ""
    }

    private var incomingFiles: [Delivery] {
        store.transferItems.filter { !$0.report && !$0.mine }
    }

    private var reportItems: [Delivery] {
        store.transferItems.filter { $0.report }
    }

    private var ownPendingOffers: [Delivery] {
        store.transferItems.filter { !$0.report && $0.mine }
    }

    private var activeRouteCode: String {
        let r = store.transferProgress?.route ?? ""
        return r.isEmpty ? store.transferActiveRouteHint : r
    }

    private var activeRouteLabel: String {
        switch activeRouteCode {
        case "lan2": return "局域网加密直连"
        case "lan": return "局域网兼容模式"
        case "relay": return "公网中转"
        default: return "等待协商"
        }
    }

    private var activeIsLan: Bool {
        activeRouteCode.hasPrefix("lan")
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                RelayPageHeader("文件传输") {
                    HStack(spacing: 8) {
                        Button {
                            Task { await store.refreshTransfers() }
                        } label: {
                            Label("刷新", systemImage: "arrow.clockwise")
                        }
                        .buttonStyle(RelaySecondaryButtonStyle())
                        .disabled(store.transferBusy)

                        Button {
                            shareReport = true
                        } label: {
                            Label("共享诊断报告", systemImage: "doc.text")
                        }
                        .buttonStyle(RelaySecondaryButtonStyle())
                        .disabled(store.transferBusy)
                    }
                }

                // Finder 快捷待发横幅
                if let queued = store.queuedSendURL {
                    RelayCard(padding: 12, background: RelayPalette.tealSoft, border: RelayPalette.teal.opacity(0.32)) {
                        HStack(spacing: 10) {
                            Image(systemName: fileSymbol(for: queued.lastPathComponent))
                                .font(.system(size: 16, weight: .semibold))
                                .foregroundStyle(RelayPalette.teal)
                            VStack(alignment: .leading, spacing: 1) {
                                HStack(spacing: 6) {
                                    Text("准备发送：")
                                        .font(.callout.weight(.semibold))
                                        .foregroundStyle(RelayPalette.teal)
                                    Text(queued.lastPathComponent)
                                        .font(.callout.weight(.semibold))
                                        .foregroundStyle(RelayPalette.ink)
                                        .lineLimit(1)
                                    let sizeText = queuedFileSize(queued)
                                    if !sizeText.isEmpty {
                                        Text("(\(sizeText))")
                                            .font(.caption.monospacedDigit())
                                            .foregroundStyle(RelayPalette.inkSecondary)
                                    }
                                }
                            }
                            Spacer(minLength: 8)
                            if otherMembers.isEmpty {
                                Text("暂无可发送设备")
                                    .font(.caption)
                                    .foregroundStyle(RelayPalette.amber)
                            } else {
                                ForEach(otherMembers.prefix(3), id: \.id) { member in
                                    Button("发送到 \(member.device)") {
                                        store.startSend(to: member.id, fileURL: queued)
                                    }
                                    .buttonStyle(RelayPrimaryButtonStyle())
                                    .disabled(store.transferBusy)
                                }
                            }
                            Button("取消选择") { store.queuedSendURL = nil }
                                .buttonStyle(.plain)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                    }
                }

                // 正在发送/接收：实时大数字主卡
                if store.transferBusy {
                    activeTransferCard
                } else if !store.transferNote.isEmpty || store.transferReceived != nil {
                    statusBannerCard
                }

                // 发送原文件：左拖放选文件区 + 右在线设备卡
                RelayCard(padding: 16) {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack(alignment: .firstTextBaseline) {
                            Text("发送原文件")
                                .font(.headline)
                                .foregroundStyle(RelayPalette.ink)
                            Spacer()
                            Text("支持拖入文件，或在访达右键选择「用剪贴桥发送」")
                                .font(.caption)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }

                        HStack(alignment: .top, spacing: 14) {
                            // 左侧：拖放 / 选择文件区
                            VStack(spacing: 10) {
                                ZStack {
                                    RoundedRectangle(cornerRadius: 11, style: .continuous)
                                        .fill(dropTargeted ? RelayPalette.teal.opacity(0.18) : RelayPalette.tealSoft)
                                        .frame(width: 40, height: 40)
                                    Image(systemName: "arrow.up.doc")
                                        .font(.system(size: 17, weight: .semibold))
                                        .foregroundStyle(RelayPalette.teal)
                                }
                                Text(dropTargeted ? "松开即可准备发送" : "拖放原图、视频或文档到此处")
                                    .font(.callout)
                                    .foregroundStyle(dropTargeted ? RelayPalette.teal : RelayPalette.inkSecondary)
                                Button("选择文件…") {
                                    guard !effectiveMemberId.isEmpty else { return }
                                    let dialog = NSOpenPanel()
                                    guard dialog.runModal() == .OK, let url = dialog.url else { return }
                                    store.startSend(to: effectiveMemberId, fileURL: url)
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())
                                .disabled(otherMembers.isEmpty || store.transferBusy)
                            }
                            .frame(maxWidth: .infinity, minHeight: 132)
                            .padding(.vertical, 10)
                            .background(
                                (dropTargeted ? RelayPalette.tealSoft.opacity(0.7) : RelayPalette.surfaceMuted.opacity(0.45)),
                                in: RoundedRectangle(cornerRadius: 12, style: .continuous)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 12, style: .continuous)
                                    .strokeBorder(
                                        dropTargeted ? RelayPalette.teal : RelayPalette.border,
                                        style: StrokeStyle(lineWidth: dropTargeted ? 1.5 : 1, dash: [6, 5])
                                    )
                            )
                            .onDrop(of: [UTType.fileURL], isTargeted: $dropTargeted) { providers in
                                guard let first = providers.first else { return false }
                                _ = first.loadObject(ofClass: URL.self) { url, _ in
                                    guard let url else { return }
                                    Task { @MainActor in
                                        store.queueFileForSend(url)
                                    }
                                }
                                return true
                            }

                            // 右侧：目标设备卡片组
                            VStack(alignment: .leading, spacing: 8) {
                                Text("选择在线接收设备")
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(RelayPalette.inkSecondary)

                                if otherMembers.isEmpty {
                                    Text("当前房间暂无其他可发送设备。")
                                        .font(.callout)
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                        .padding(.top, 12)
                                } else {
                                    ForEach(otherMembers, id: \.id) { member in
                                        let selected = (member.id == effectiveMemberId)
                                        Button {
                                            selectedMemberId = member.id
                                        } label: {
                                            HStack(spacing: 10) {
                                                Image(systemName: member.device.lowercased().contains("mac") ? "laptopcomputer" : "iphone")
                                                    .font(.system(size: 16, weight: .medium))
                                                    .foregroundStyle(selected ? RelayPalette.teal : RelayPalette.inkSecondary)
                                                    .frame(width: 22)
                                                VStack(alignment: .leading, spacing: 2) {
                                                    HStack(spacing: 5) {
                                                        Text(member.device)
                                                            .font(.callout.weight(.semibold))
                                                            .foregroundStyle(RelayPalette.ink)
                                                        Circle()
                                                            .fill(member.online ? RelayPalette.green : RelayPalette.offline)
                                                            .frame(width: 6, height: 6)
                                                        Text(member.online ? "在线" : "离线")
                                                            .font(.caption)
                                                            .foregroundStyle(member.online ? RelayPalette.green : RelayPalette.inkSecondary)
                                                    }
                                                    Text(member.online ? "局域网可用 · 加密直连" : "上线后可接收")
                                                        .font(.caption)
                                                        .foregroundStyle(RelayPalette.inkSecondary)
                                                }
                                                Spacer()
                                                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                                                    .font(.system(size: 16))
                                                    .foregroundStyle(selected ? RelayPalette.teal : RelayPalette.border)
                                            }
                                            .padding(.horizontal, 12)
                                            .padding(.vertical, 10)
                                            .background(
                                                selected ? RelayPalette.tealSoft.opacity(0.6) : RelayPalette.surface,
                                                in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                                            )
                                            .overlay(
                                                RoundedRectangle(cornerRadius: 11, style: .continuous)
                                                    .stroke(selected ? RelayPalette.teal : RelayPalette.border, lineWidth: selected ? 1.5 : 1)
                                            )
                                        }
                                        .buttonStyle(.plain)
                                    }
                                }
                            }
                            .frame(width: 268, alignment: .leading)
                        }
                    }
                    .disabled(store.transferBusy)
                }

                // 保存位置设置条
                RelayCard(padding: 12) {
                    HStack(spacing: 10) {
                        Image(systemName: !store.defaultSaveFolder.isEmpty && !store.isSaveFolderValid ? "exclamationmark.triangle.fill" : "folder")
                            .font(.system(size: 14, weight: .medium))
                            .foregroundStyle(!store.defaultSaveFolder.isEmpty && !store.isSaveFolderValid ? RelayPalette.amber : RelayPalette.teal)
                        Text("保存位置")
                            .font(.callout.weight(.semibold))
                            .foregroundStyle(RelayPalette.ink)
                        VStack(alignment: .leading, spacing: 1) {
                            Text(store.saveFolderDisplayName)
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                                .lineLimit(1)
                                .truncationMode(.middle)
                            if !store.defaultSaveFolder.isEmpty && !store.isSaveFolderValid {
                                Text("目录已失效或无写入权限，接收时将自动改为询问保存位置")
                                    .font(.caption2)
                                    .foregroundStyle(RelayPalette.amber)
                            }
                        }
                        Spacer(minLength: 8)
                        if store.isSaveFolderValid {
                            Button("打开") { store.openDefaultSaveFolder() }
                                .buttonStyle(RelaySecondaryButtonStyle())
                        }
                        if store.isCustomSaveFolder {
                            Button("恢复默认") { store.resetDefaultSaveFolder() }
                                .buttonStyle(.plain)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        if !store.defaultSaveFolder.isEmpty {
                            Button("每次询问") { store.defaultSaveFolder = "" }
                                .buttonStyle(.plain)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        Button("更改") { store.chooseDefaultSaveFolder() }
                            .buttonStyle(RelaySecondaryButtonStyle())
                    }
                }

                // 待接收文件列表
                HStack(alignment: .firstTextBaseline) {
                    HStack(spacing: 7) {
                        Text("待接收文件")
                            .font(.headline)
                            .foregroundStyle(RelayPalette.ink)
                        if !incomingFiles.isEmpty {
                            Text("\(incomingFiles.count)")
                                .font(.caption2.monospacedDigit().weight(.bold))
                                .foregroundStyle(RelayPalette.teal)
                                .padding(.horizontal, 7)
                                .padding(.vertical, 2)
                                .background(RelayPalette.tealSoft, in: Capsule())
                        }
                    }
                    Spacer()
                    Text(store.defaultSaveFolder.isEmpty ? "选择接收方式后将提示保存位置" : "接收后自动存入默认文件夹（不覆盖同名文件）")
                        .font(.caption)
                        .foregroundStyle(RelayPalette.inkSecondary)
                }
                .padding(.top, 2)

                if store.transferOffline {
                    RelayCard {
                        Text("无法获取列表，请确认已加入房间并升级中转服务。")
                            .font(.callout)
                            .foregroundStyle(RelayPalette.amber)
                    }
                } else if incomingFiles.isEmpty && ownPendingOffers.isEmpty && reportItems.isEmpty {
                    RelayCard(padding: 20) {
                        HStack(spacing: 10) {
                            Image(systemName: "tray")
                                .font(.system(size: 18))
                                .foregroundStyle(RelayPalette.inkSecondary)
                            Text("暂无待接收文件或报告")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        .frame(maxWidth: .infinity)
                    }
                } else {
                    VStack(spacing: 10) {
                        ForEach(incomingFiles + ownPendingOffers) { item in
                            incomingRowCard(item)
                        }
                        ForEach(reportItems) { item in
                            reportRowCard(item)
                        }
                    }
                }

                // 本机最近传输记录（仅存本机，默认保留 20 条 / 30 天）
                HStack(alignment: .firstTextBaseline, spacing: 8) {
                    Text("最近传输（仅本机）")
                        .font(.headline)
                        .foregroundStyle(RelayPalette.ink)
                    if store.transferHistoryEnabled {
                        let retentionLabel = TransferHistoryRetention(rawValue: store.transferHistoryRetentionDays)?.label ?? "\(store.transferHistoryRetentionDays) 天"
                        Text("最多 20 条 · \(retentionLabel) · 仍受条数上限 · 不上传")
                            .font(.caption)
                            .foregroundStyle(RelayPalette.inkSecondary)
                    } else {
                        Text("已关闭保存记录")
                            .font(.caption)
                            .foregroundStyle(RelayPalette.inkSecondary)
                    }
                    Spacer()
                    Menu {
                        Toggle("保存本机传输记录", isOn: $store.transferHistoryEnabled)
                        Divider()
                        Picker("自动清理周期", selection: $store.transferHistoryRetentionDays) {
                            ForEach(TransferHistoryRetention.allCases) { opt in
                                Text(opt.label).tag(opt.rawValue)
                            }
                        }
                        if !store.transferHistory.isEmpty {
                            Divider()
                            Button("清空记录（不删除原文件）", role: .destructive) {
                                store.clearTransferHistory()
                                store.transferReceived = nil
                            }
                        }
                    } label: {
                        Label("记录设置", systemImage: "ellipsis.circle")
                            .font(.caption.weight(.medium))
                    }
                    .menuStyle(.borderlessButton)
                    .fixedSize()
                }
                .padding(.top, 4)

                if store.transferHistory.isEmpty {
                    if store.transferHistoryEnabled {
                        RelayCard(padding: 14) {
                            Text("暂无本机传输记录")
                                .font(.caption)
                                .foregroundStyle(RelayPalette.inkSecondary)
                                .frame(maxWidth: .infinity, alignment: .leading)
                        }
                    }
                } else {
                    VStack(spacing: 8) {
                        ForEach(store.transferHistory) { entry in
                            historyRowCard(entry)
                        }
                    }
                }
            }
            .padding(24)
        }
        .alert("确认打开可执行或安装文件？", isPresented: Binding(
            get: { pendingOpenExecutable != nil },
            set: { if !$0 { pendingOpenExecutable = nil } }
        )) {
            Button("取消", role: .cancel) { pendingOpenExecutable = nil }
            Button("仍然打开") {
                if let pending = pendingOpenExecutable {
                    pendingOpenExecutable = nil
                    if pending.chooseOther {
                        store.openWithChooser(for: pending.url)
                    } else {
                        store.openFile(pending.url, withApplicationAt: pending.appURL)
                    }
                }
            }
        } message: {
            Text("「\(pendingOpenExecutable?.url.lastPathComponent ?? "")」可能是脚本、程序或安装包。仅在你确认来源可信时继续打开。")
        }
        .alert("向房间成员共享诊断报告？", isPresented: $shareReport) {
            Button("取消", role: .cancel) {}
            Button("共享") {
                store.performTransfer(
                    ["report"], "正在加密上传…",
                    activeName: "diagnostics.json",
                    activeDirection: "send",
                    routeHint: "relay",
                    isReport: true
                )
            }
        } message: {
            Text("包含近期故障类型、版本和时间，不包含剪贴板内容。中转最多保留七天。")
        }
        .onChange(of: otherMembers.map(\.id)) { ids in
            if !ids.contains(selectedMemberId) {
                selectedMemberId = ids.first ?? ""
            }
        }
        .task {
            await store.refreshRoomInfo()
            selectedMemberId = otherMembers.first?.id ?? ""
            while !Task.isCancelled {
                if !store.transferBusy {
                    await store.refreshTransfers()
                }
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }

    private var activeTransferCard: some View {
        let progress = store.transferProgress
        let hasBytes = (progress != nil && (progress?.total ?? 0) > 0 && progress?.phase == "transfer")
        let pct = hasBytes ? Int(((progress?.fraction ?? 0) * 100).rounded()) : 0
        let dirLabel = store.transferActiveDirection == "receive" ? "正在接收" : (store.transferActiveDirection == "send" ? "正在发送" : "正在处理")

        return RelayCard(padding: 16) {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 12) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 11, style: .continuous)
                            .fill(activeIsLan ? RelayPalette.tealSoft : RelayPalette.amberSoft)
                            .frame(width: 42, height: 42)
                        Image(systemName: fileSymbol(for: store.transferActiveName))
                            .font(.system(size: 18, weight: .semibold))
                            .foregroundStyle(activeIsLan ? RelayPalette.teal : RelayPalette.amber)
                    }
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 7) {
                            Text(dirLabel)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(RelayPalette.inkSecondary)
                            RelayPill(
                                text: activeRouteLabel,
                                systemImage: activeIsLan ? "lock.fill" : "exclamationmark.triangle.fill",
                                foreground: activeIsLan ? RelayPalette.green : RelayPalette.amber,
                                background: activeIsLan ? RelayPalette.greenSoft : RelayPalette.amberSoft
                            )
                        }
                        HStack(spacing: 6) {
                            Text(store.transferActiveName.isEmpty ? store.transferNote : store.transferActiveName)
                                .font(.body.weight(.semibold))
                                .foregroundStyle(RelayPalette.ink)
                                .lineLimit(1)
                            if !store.transferActivePeer.isEmpty {
                                Text(store.transferActiveDirection == "receive" ? "来自 \(store.transferActivePeer)" : "发往 \(store.transferActivePeer)")
                                    .font(.caption)
                                    .foregroundStyle(RelayPalette.inkSecondary)
                            }
                        }
                    }
                    Spacer()
                    Button("取消") { store.cancelActiveTransfer() }
                        .buttonStyle(RelayDestructiveButtonStyle())
                }

                if let progress, hasBytes {
                    HStack(alignment: .firstTextBaseline) {
                        Text(progress.speedLabel)
                            .font(.system(size: 26, weight: .bold, design: .monospaced))
                            .foregroundStyle(activeIsLan ? RelayPalette.teal : RelayPalette.amber)
                        Text("实时速率")
                            .font(.caption)
                            .foregroundStyle(RelayPalette.inkSecondary)
                        Spacer()
                        Text("\(pct)%")
                            .font(.system(size: 18, weight: .bold, design: .monospaced))
                            .foregroundStyle(RelayPalette.ink)
                    }

                    ProgressView(value: progress.fraction)
                        .progressViewStyle(.linear)
                        .tint(activeIsLan ? RelayPalette.teal : RelayPalette.amber)
                        .scaleEffect(x: 1, y: 1.6, anchor: .center)

                    HStack {
                        Text(
                            "\(ByteCountFormatter.string(fromByteCount: progress.bytes, countStyle: .binary)) / " +
                            "\(ByteCountFormatter.string(fromByteCount: progress.total, countStyle: .binary)) · " +
                            "剩余 \(progress.etaLabel)"
                        )
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(RelayPalette.inkSecondary)
                        Spacer()
                        HStack(spacing: 4) {
                            Image(systemName: "checkmark.shield")
                                .font(.system(size: 11, weight: .semibold))
                            Text("实时 SHA-256 校验")
                                .font(.caption.weight(.medium))
                        }
                        .foregroundStyle(RelayPalette.green)
                    }
                } else {
                    HStack(spacing: 8) {
                        ProgressView().controlSize(.small)
                        Text(store.transferNote)
                            .font(.callout)
                            .foregroundStyle(RelayPalette.inkSecondary)
                    }
                }
            }
        }
    }

    private var statusBannerCard: some View {
        let isErr = store.transferIsError
        return RelayCard(
            padding: 13,
            background: isErr ? RelayPalette.amberSoft : RelayPalette.surface,
            border: isErr ? RelayPalette.amber.opacity(0.38) : RelayPalette.border
        ) {
            HStack(spacing: 12) {
                Image(systemName: isErr ? "wifi.exclamationmark" : "checkmark.circle.fill")
                    .font(.system(size: 17, weight: .semibold))
                    .foregroundStyle(isErr ? RelayPalette.amber : RelayPalette.green)
                VStack(alignment: .leading, spacing: 2) {
                    Text(isErr ? "传输未完成" : "传输已完成")
                        .font(.callout.weight(.semibold))
                        .foregroundStyle(RelayPalette.ink)
                    Text(store.transferNote)
                        .font(.caption)
                        .foregroundStyle(RelayPalette.inkSecondary)
                        .textSelection(.enabled)
                }
                Spacer()
                if isErr, let retryAction = store.transferRetryAction {
                    Button("重试") { retryAction() }
                        .buttonStyle(RelaySecondaryButtonStyle())
                } else if let received = store.transferReceived {
                    let isExec = TransferHistoryEntry.isPotentiallyExecutable(url: received)
                    HStack(spacing: 6) {
                        Button {
                            if isExec {
                                pendingOpenExecutable = (received, nil, false)
                            } else {
                                store.openFile(received)
                            }
                        } label: {
                            Label("打开", systemImage: "arrow.up.forward.app")
                        }
                        .buttonStyle(RelayPrimaryButtonStyle())

                        Menu("打开方式") {
                            let apps = store.recommendedApps(for: received)
                            if !apps.isEmpty {
                                ForEach(apps, id: \.path) { appURL in
                                    Button(appURL.deletingPathExtension().lastPathComponent) {
                                        if isExec {
                                            pendingOpenExecutable = (received, appURL, false)
                                        } else {
                                            store.openFile(received, withApplicationAt: appURL)
                                        }
                                    }
                                }
                                Divider()
                            }
                            Button("选择其他应用…") {
                                if isExec {
                                    pendingOpenExecutable = (received, nil, true)
                                } else {
                                    store.openWithChooser(for: received)
                                }
                            }
                        }
                        .buttonStyle(RelaySecondaryButtonStyle())

                        Button("在访达中显示") {
                            NSWorkspace.shared.activateFileViewerSelecting([received])
                        }
                        .buttonStyle(RelaySecondaryButtonStyle())

                        Button {
                            store.copyFileReference(received)
                        } label: {
                            Label("复制", systemImage: "doc.on.doc")
                        }
                        .buttonStyle(RelaySecondaryButtonStyle())
                    }
                }
            }
        }
    }

    private func incomingRowCard(_ item: Delivery) -> some View {
        RelayCard(padding: 13) {
            HStack(spacing: 12) {
                ZStack {
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .fill(RelayPalette.tealSoft)
                        .frame(width: 40, height: 40)
                    Image(systemName: fileSymbol(for: item.safeFileName))
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(RelayPalette.teal)
                }

                VStack(alignment: .leading, spacing: 3) {
                    HStack(spacing: 7) {
                        Text(item.safeFileName)
                            .font(.body.weight(.semibold))
                            .foregroundStyle(RelayPalette.ink)
                            .lineLimit(1)
                        if item.host != nil {
                            RelayPill(
                                text: item.supportsLan2 ? "局域网加密直连" : "兼容直连",
                                systemImage: "lock.fill",
                                foreground: RelayPalette.green,
                                background: RelayPalette.greenSoft
                            )
                        } else {
                            RelayPill(
                                text: "公网中转",
                                foreground: RelayPalette.amber,
                                background: RelayPalette.amberSoft
                            )
                        }
                    }
                    HStack(spacing: 6) {
                        Text(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .binary))
                            .font(.caption.monospacedDigit())
                        Text("·")
                        Text(item.mine ? "已发出，等待对方确认" : "来自 \(item.device)")
                            .font(.caption)
                    }
                    .foregroundStyle(RelayPalette.inkSecondary)
                }

                Spacer(minLength: 8)

                HStack(spacing: 8) {
                    if !item.mine {
                        if item.host != nil {
                            Button("局域网接收") { receive(item, "lan") }
                                .buttonStyle(RelayPrimaryButtonStyle())
                        }
                        Button("中转接收") { receive(item, "relay") }
                            .buttonStyle(RelaySecondaryButtonStyle())
                    }
                    Button(item.mine ? "撤回" : "拒绝") {
                        store.cancelOffer(item.id)
                    }
                    .buttonStyle(RelayDestructiveButtonStyle())
                }
                .disabled(store.transferBusy)
            }
        }
    }

    private func reportRowCard(_ item: Delivery) -> some View {
        RelayCard(padding: 12) {
            HStack(spacing: 10) {
                Image(systemName: "doc.text")
                    .font(.system(size: 14, weight: .medium))
                    .foregroundStyle(RelayPalette.inkSecondary)
                    .frame(width: 24)
                Text("共享诊断报告")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(RelayPalette.ink)
                Text("·")
                    .foregroundStyle(RelayPalette.inkSecondary)
                Text(item.safeFileName)
                    .font(.caption.monospaced())
                    .foregroundStyle(RelayPalette.inkSecondary)
                    .lineLimit(1)
                Text(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .binary))
                    .font(.caption.monospacedDigit())
                    .foregroundStyle(RelayPalette.inkSecondary)
                Text("· 来自 \(item.device)")
                    .font(.caption)
                    .foregroundStyle(RelayPalette.inkSecondary)
                Spacer()
                Button {
                    receive(item, "relay")
                } label: {
                    Label("下载报告", systemImage: "arrow.down.to.line")
                }
                .buttonStyle(RelaySecondaryButtonStyle())
                .disabled(store.transferBusy)
                if item.mine {
                    Button("删除") { store.cancelOffer(item.id) }
                        .buttonStyle(RelayDestructiveButtonStyle())
                        .disabled(store.transferBusy)
                }
            }
        }
    }

    private func historyRowCard(_ entry: TransferHistoryEntry) -> some View {
        let isReceive = entry.direction == "receive"
        let clock = HistoryFormatter.clockString(Double(entry.timeMs) / 1000, timeZone: .current)
        let exists = entry.fileExists
        let isExec = entry.isPotentiallyExecutable
        return RelayCard(padding: 11) {
            HStack(spacing: 10) {
                Image(systemName: isReceive ? "arrow.down.circle" : "arrow.up.circle")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(isReceive ? RelayPalette.teal : RelayPalette.inkSecondary)
                    .frame(width: 22)
                VStack(alignment: .leading, spacing: 2) {
                    Text(entry.name)
                        .font(.callout.weight(.medium))
                        .foregroundStyle(RelayPalette.ink)
                        .lineLimit(1)
                    HStack(spacing: 5) {
                        Text(isReceive ? "接收" : "发送")
                        Text("·")
                        Text(ByteCountFormatter.string(fromByteCount: entry.size, countStyle: .binary))
                            .monospacedDigit()
                        if !entry.peer.isEmpty {
                            Text("·")
                            Text(isReceive ? "来自 \(entry.peer)" : "发往 \(entry.peer)")
                        }
                        Text("·")
                        Text(entry.routeBadge)
                        Text("·")
                        Text(clock).monospacedDigit()
                        if isReceive && !exists {
                            Text("· 文件已移动或删除")
                                .foregroundStyle(RelayPalette.amber)
                        } else if isReceive && isExec {
                            Text("· 可执行/安装包")
                                .foregroundStyle(RelayPalette.amber)
                        }
                    }
                    .font(.caption)
                    .foregroundStyle(RelayPalette.inkSecondary)
                }
                Spacer(minLength: 8)
                if isReceive, exists, let url = entry.fileURL {
                    Button("打开") {
                        if isExec {
                            pendingOpenExecutable = (url, nil, false)
                        } else {
                            store.openFile(url)
                        }
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())

                    Menu {
                        let apps = store.recommendedApps(for: url)
                        if !apps.isEmpty {
                            Menu("打开方式") {
                                ForEach(apps, id: \.path) { appURL in
                                    Button(appURL.deletingPathExtension().lastPathComponent) {
                                        if isExec {
                                            pendingOpenExecutable = (url, appURL, false)
                                        } else {
                                            store.openFile(url, withApplicationAt: appURL)
                                        }
                                    }
                                }
                                Divider()
                                Button("选择其他应用…") {
                                    if isExec {
                                        pendingOpenExecutable = (url, nil, true)
                                    } else {
                                        store.openWithChooser(for: url)
                                    }
                                }
                            }
                        } else {
                            Button("打开方式…") {
                                if isExec {
                                    pendingOpenExecutable = (url, nil, true)
                                } else {
                                    store.openWithChooser(for: url)
                                }
                            }
                        }
                        Button("在访达中显示") { NSWorkspace.shared.activateFileViewerSelecting([url]) }
                        Button("复制文件引用") { store.copyFileReference(url) }
                        Divider()
                        Button("移除记录", role: .destructive) { store.removeTransferHistoryEntry(id: entry.id) }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                            .font(.system(size: 15))
                            .foregroundStyle(RelayPalette.inkSecondary)
                    }
                    .menuStyle(.borderlessButton)
                    .fixedSize()
                } else {
                    Button("移除") { store.removeTransferHistoryEntry(id: entry.id) }
                        .buttonStyle(.plain)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(RelayPalette.inkSecondary)
                }
            }
        }
        .contentShape(Rectangle())
        .onTapGesture {
            if isReceive, exists, !isExec, let url = entry.fileURL {
                store.openFile(url)
            }
        }
        .contextMenu {
            if isReceive, exists, let url = entry.fileURL {
                Button("打开") {
                    if isExec { pendingOpenExecutable = (url, nil, false) } else { store.openFile(url) }
                }
                Menu("打开方式") {
                    ForEach(store.recommendedApps(for: url), id: \.path) { appURL in
                        Button(appURL.deletingPathExtension().lastPathComponent) {
                            if isExec {
                                pendingOpenExecutable = (url, appURL, false)
                            } else {
                                store.openFile(url, withApplicationAt: appURL)
                            }
                        }
                    }
                    Button("选择其他应用…") {
                        if isExec {
                            pendingOpenExecutable = (url, nil, true)
                        } else {
                            store.openWithChooser(for: url)
                        }
                    }
                }
                Button("在访达中显示") { NSWorkspace.shared.activateFileViewerSelecting([url]) }
                Button("复制文件引用") { store.copyFileReference(url) }
                Divider()
            }
            Button("移除记录", role: .destructive) { store.removeTransferHistoryEntry(id: entry.id) }
        }
    }
}
