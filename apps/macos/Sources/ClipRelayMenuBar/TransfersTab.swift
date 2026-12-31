import AppKit
import ClipRelayCore
import SwiftUI

private struct Delivery: Decodable, Identifiable {
    let id, name, device, to: String
    let size: Int64
    let host: String?
    let lan2: Int?
    let mine: Bool
    var report: Bool { to.isEmpty }
    var supportsLan2: Bool { lan2 == 1 }
}

private struct TransferProgressEvent: Decodable {
    let phase: String
    let route: String
    let bytes: Int64
    let total: Int64
    let bps: Int64
    let eta_s: Int64
    let detail: String

    var routeBadge: String {
        switch route {
        case "lan2": return "局域网加密直连"
        case "lan": return "局域网兼容模式"
        case "relay": return "公网中转"
        default: return ""
        }
    }

    var speedLabel: String {
        if bps <= 0 { return "—" }
        let mib = Double(bps) / (1024.0 * 1024.0)
        if mib >= 1.0 { return String(format: "%.2f MiB/s", mib) }
        return String(format: "%.0f KiB/s", Double(bps) / 1024.0)
    }

    var etaLabel: String {
        if eta_s <= 0 { return "—" }
        if eta_s < 60 { return "\(eta_s)秒" }
        return "\(eta_s / 60)分\(eta_s % 60)秒"
    }

    var fraction: Double {
        guard total > 0 else { return 0 }
        return min(1.0, max(0.0, Double(bytes) / Double(total)))
    }
}

struct TransfersTab: View {
    @ObservedObject var store: AppStore
    @State private var items = [Delivery]()
    @State private var selectedMemberId = ""
    @State private var busy = false
    @State private var note = ""
    @State private var isError = false
    @State private var progress: TransferProgressEvent?
    @State private var activeHandle: CLIProgressHandle?
    @State private var activeRunId: UUID?
    @State private var cancelledByUser = false
    @State private var retryAction: (() -> Void)?
    @State private var shareReport = false
    @State private var received: URL?
    @State private var offline = false

    private func refresh() async {
        let result = await store.makeCLI().run(["room", "transfer", "list"])
        if case .success(let data) = result,
           let list = try? JSONDecoder().decode([Delivery].self, from: data) {
            items = list
            offline = false
        } else {
            items = []
            offline = true
        }
    }

    private func perform(
        _ args: [String],
        _ initialNote: String,
        streamProgress: Bool = false,
        destination: URL? = nil,
        allowRetry: Bool = false
    ) {
        received = nil
        let runId = UUID()
        activeRunId = runId
        cancelledByUser = false
        busy = true
        isError = false
        progress = nil
        note = initialNote
        let retryClosure: (() -> Void)? = allowRetry ? {
            perform(args, initialNote, streamProgress: streamProgress, destination: destination, allowRetry: true)
        } : nil
        retryAction = retryClosure

        Task {
            let cli = store.makeCLI(timeout: 7200)
            let result: CLIOutcome
            if streamProgress {
                result = await cli.runStreaming(["room", "transfer"] + args + ["--progress"], onLine: { jsonLine in
                    guard let data = jsonLine.data(using: .utf8),
                          let evt = try? JSONDecoder().decode(TransferProgressEvent.self, from: data) else { return }
                    Task { @MainActor in
                        guard activeRunId == runId, busy else { return }
                        progress = evt
                        if !evt.detail.isEmpty { note = evt.detail }
                    }
                }, onHandle: { handle in
                    Task { @MainActor in
                        guard activeRunId == runId, busy else { return }
                        activeHandle = handle
                    }
                })
            } else {
                result = await cli.run(["room", "transfer"] + args)
            }
            activeRunId = nil
            activeHandle = nil
            busy = false
            switch result {
            case .success:
                retryAction = nil
                isError = false
                let via = progress?.routeBadge ?? ""
                let suffix = via.isEmpty ? "" : "（\(via)）"
                note = "已完成" + suffix
                if let destination {
                    received = destination
                    NSWorkspace.shared.activateFileViewerSelecting([destination])
                    note = "已保存到 \(destination.lastPathComponent)\(suffix)"
                }
            case .failure(let err):
                isError = true
                if cancelledByUser {
                    note = "已取消，可重新发起或重试"
                } else if case .nonZero(_, let stderr) = err {
                    let clean = stderr.trimmingCharacters(in: .whitespacesAndNewlines)
                    let lastLine = clean.split(separator: "\n").last.map(String.init) ?? ""
                    note = lastLine.isEmpty ? "操作未完成。直连失败不会自动切换公网中转。" : lastLine
                } else {
                    note = "操作未完成。请检查设备连接、保存位置或请求是否过期。"
                }
            }
            await refresh()
        }
    }

    private func receive(_ item: Delivery, _ route: String) {
        let dialog = NSSavePanel()
        dialog.nameFieldStringValue = (item.name as NSString).lastPathComponent
        dialog.message = "请选择新的文件名，已有文件不会被覆盖。"
        guard dialog.runModal() == .OK, let url = dialog.url else { return }
        perform(
            ["receive", item.id, route, url.path],
            "正在连接并接收校验…",
            streamProgress: !item.report,
            destination: url,
            allowRetry: !item.report
        )
    }

    private var otherMembers: [RoomMember] {
        store.roomInfo?.otherMembers ?? []
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                RelayPageHeader("文件传输") {
                    Button {
                        Task { await refresh() }
                    } label: {
                        Label("刷新", systemImage: "arrow.clockwise")
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                    .disabled(busy)
                }

                RelayCard {
                    VStack(alignment: .leading, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("发送原文件")
                                .font(.headline)
                                .foregroundStyle(RelayPalette.ink)
                            Text("选择设备和文件。对方确认后开始传输，同网优先加密直连，失败不会自动切换公网中转。")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }

                        if otherMembers.isEmpty {
                            Text("当前房间暂无其他可发送设备。")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        } else {
                            let activeMemberId = Binding<String>(
                                get: {
                                    if otherMembers.contains(where: { $0.id == selectedMemberId }) {
                                        return selectedMemberId
                                    }
                                    return otherMembers.first?.id ?? ""
                                },
                                set: { selectedMemberId = $0 }
                            )
                            HStack(spacing: 12) {
                                Picker("目标设备", selection: activeMemberId) {
                                    ForEach(otherMembers, id: \.id) { member in
                                        Text("\(member.device)（\(member.online ? "在线" : "离线")）")
                                            .tag(member.id)
                                    }
                                }
                                .labelsHidden()
                                .frame(maxWidth: 260)

                                Button {
                                    let targetId = otherMembers.contains(where: { $0.id == selectedMemberId })
                                        ? selectedMemberId
                                        : (otherMembers.first?.id ?? "")
                                    guard !targetId.isEmpty else { return }
                                    let dialog = NSOpenPanel()
                                    guard dialog.runModal() == .OK, let url = dialog.url else { return }
                                    perform(
                                        ["send", targetId, url.path],
                                        "正在校验原文件…",
                                        streamProgress: true,
                                        allowRetry: true
                                    )
                                } label: {
                                    Label("选择文件…", systemImage: "plus.circle")
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())

                                Spacer()
                            }
                        }
                    }
                    .disabled(busy)
                }

                if busy || !note.isEmpty || received != nil {
                    RelayCard(padding: 14) {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 8) {
                                if let badge = progress?.routeBadge, !badge.isEmpty {
                                    let isLan = progress?.route.hasPrefix("lan") == true
                                    RelayPill(
                                        text: badge,
                                        foreground: isLan ? RelayPalette.teal : RelayPalette.amber,
                                        background: isLan ? RelayPalette.tealSoft : RelayPalette.amberSoft
                                    )
                                }
                                if !note.isEmpty {
                                    Text(note)
                                        .font(.callout)
                                        .foregroundStyle(isError ? RelayPalette.amber : RelayPalette.ink)
                                        .textSelection(.enabled)
                                }
                                Spacer()
                                if busy, let activeHandle {
                                    Button("取消") {
                                        cancelledByUser = true
                                        activeHandle.cancel()
                                    }
                                    .buttonStyle(RelayDestructiveButtonStyle())
                                } else if isError, let retryAction {
                                    Button("重试") { retryAction() }
                                        .buttonStyle(RelaySecondaryButtonStyle())
                                } else if let received {
                                    Button {
                                        let board = NSPasteboard.general
                                        board.clearContents()
                                        note = board.writeObjects([received as NSURL]) ? "可在访达中粘贴文件" : "复制失败"
                                    } label: {
                                        Label("复制文件", systemImage: "doc.on.doc")
                                    }
                                    .buttonStyle(RelaySecondaryButtonStyle())
                                }
                            }

                            if busy {
                                if let progress, progress.total > 0 && progress.phase == "transfer" {
                                    ProgressView(value: progress.fraction)
                                    Text(
                                        "\(ByteCountFormatter.string(fromByteCount: progress.bytes, countStyle: .binary)) / " +
                                        "\(ByteCountFormatter.string(fromByteCount: progress.total, countStyle: .binary)) · " +
                                        "\(progress.speedLabel) · 剩余 \(progress.etaLabel)"
                                    )
                                    .font(.caption.monospacedDigit())
                                    .foregroundStyle(RelayPalette.inkSecondary)
                                } else {
                                    ProgressView().controlSize(.small)
                                }
                            }
                        }
                    }
                }

                HStack(alignment: .center) {
                    Text("待接收与共享报告")
                        .font(.headline)
                        .foregroundStyle(RelayPalette.ink)
                    Spacer()
                    Button {
                        shareReport = true
                    } label: {
                        Label("共享诊断报告", systemImage: "doc.text")
                    }
                    .buttonStyle(RelaySecondaryButtonStyle())
                    .disabled(busy)
                }
                .padding(.top, 2)

                if offline {
                    RelayCard {
                        Text("无法获取列表，请确认已加入房间并升级中转服务。")
                            .font(.callout)
                            .foregroundStyle(RelayPalette.amber)
                    }
                } else if items.isEmpty {
                    RelayCard(padding: 28) {
                        VStack(spacing: 6) {
                            Image(systemName: "tray")
                                .font(.system(size: 22))
                                .foregroundStyle(RelayPalette.inkSecondary)
                            Text("暂无待接收文件或报告")
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        .frame(maxWidth: .infinity)
                    }
                } else {
                    VStack(spacing: 10) {
                        ForEach(items) { item in
                            RelayCard(padding: 14) {
                                HStack(spacing: 14) {
                                    ZStack {
                                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                                            .fill(item.report ? RelayPalette.surfaceMuted : RelayPalette.tealSoft)
                                            .frame(width: 40, height: 40)
                                        Image(systemName: item.report ? "doc.text" : "photo.on.rectangle.angled")
                                            .font(.system(size: 16, weight: .medium))
                                            .foregroundStyle(item.report ? RelayPalette.inkSecondary : RelayPalette.teal)
                                    }

                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(item.name)
                                            .font(.body.weight(.semibold))
                                            .foregroundStyle(RelayPalette.ink)
                                            .lineLimit(1)
                                        HStack(spacing: 6) {
                                            Text(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .binary))
                                                .font(.caption.monospacedDigit())
                                            Text("·")
                                            Text(item.report ? "共享诊断报告 · 来自 \(item.device)" : "来自 \(item.device)")
                                                .font(.caption)
                                            if !item.report && item.host != nil {
                                                RelayPill(
                                                    text: item.supportsLan2 ? "加密直连" : "兼容直连",
                                                    foreground: RelayPalette.teal,
                                                    background: RelayPalette.tealSoft
                                                )
                                            }
                                        }
                                        .foregroundStyle(RelayPalette.inkSecondary)
                                    }

                                    Spacer(minLength: 8)

                                    HStack(spacing: 8) {
                                        if !item.report && item.host != nil {
                                            Button("局域网接收") { receive(item, "lan") }
                                                .buttonStyle(RelayPrimaryButtonStyle())
                                        }
                                        Button(item.report ? "下载报告" : "中转接收") { receive(item, "relay") }
                                            .buttonStyle(RelaySecondaryButtonStyle())
                                        if !item.report || item.mine {
                                            Button(item.report ? "删除" : "拒绝") {
                                                perform(["cancel", item.id], "正在处理…")
                                            }
                                            .buttonStyle(RelayDestructiveButtonStyle())
                                        }
                                    }
                                    .disabled(busy)
                                }
                            }
                        }
                    }
                }
            }
            .padding(24)
        }
        .alert("向房间成员共享诊断报告？", isPresented: $shareReport) {
            Button("取消", role: .cancel) {}
            Button("共享") { perform(["report"], "正在加密上传…") }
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
                if !busy {
                    await refresh()
                }
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }
}
