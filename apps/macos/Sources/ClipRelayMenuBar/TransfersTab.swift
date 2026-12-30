import AppKit
import ClipRelayCore
import SwiftUI

private struct Delivery: Decodable, Identifiable {
    let id, name, device, to: String
    let size: Int64
    let host: String?
    let mine: Bool
    var report: Bool { to.isEmpty }
}

struct TransfersTab: View {
    @ObservedObject var store: AppStore
    @State private var items = [Delivery]()
    @State private var selectedMemberId = ""
    @State private var busy = false
    @State private var note = ""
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

    private func perform(_ args: [String], _ progress: String, destination: URL? = nil) {
        received = nil
        busy = true
        note = progress
        Task {
            let result = await store.makeCLI(timeout: 7200).run(["room", "transfer"] + args)
            busy = false
            switch result {
            case .success:
                note = "已完成"
                if let destination {
                    received = destination
                    NSWorkspace.shared.activateFileViewerSelecting([destination])
                    note = "已保存到 " + destination.lastPathComponent
                }
            case .failure:
                note = "操作未完成。请检查中转版本、设备连接、保存位置或请求是否过期。直连失败可手动选择中转。"
            }
            await refresh()
        }
    }

    private func receive(_ item: Delivery, _ route: String) {
        let dialog = NSSavePanel()
        dialog.nameFieldStringValue = (item.name as NSString).lastPathComponent
        dialog.message = "请选择新的文件名，已有文件不会被覆盖。"
        guard dialog.runModal() == .OK, let url = dialog.url else { return }
        perform(["receive", item.id, route, url.path], "正在接收并校验文件…", destination: url)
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
                }

                RelayCard {
                    VStack(alignment: .leading, spacing: 12) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("发送原文件")
                                .font(.headline)
                                .foregroundStyle(RelayPalette.ink)
                            Text("选择设备和文件。对方确认后开始传输，请保持此页面打开。")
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
                                    perform(["send", targetId, url.path], "正在校验文件、等待接收或传输…")
                                } label: {
                                    Label("选择文件…", systemImage: "plus.circle")
                                }
                                .buttonStyle(RelayPrimaryButtonStyle())

                                Spacer()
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
                                            Text(ByteCountFormatter.string(fromByteCount: item.size, countStyle: .file))
                                                .font(.caption.monospacedDigit())
                                            Text("·")
                                            Text(item.report ? "共享诊断报告 · 来自 \(item.device)" : "来自 \(item.device)")
                                                .font(.caption)
                                            if !item.report {
                                                RelayPill(
                                                    text: "待接收",
                                                    foreground: RelayPalette.amber,
                                                    background: RelayPalette.amberSoft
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
                                }
                            }
                        }
                    }
                }

                if busy || !note.isEmpty || received != nil {
                    HStack(spacing: 10) {
                        if busy { ProgressView().controlSize(.small) }
                        if !note.isEmpty {
                            Text(note)
                                .font(.callout)
                                .foregroundStyle(RelayPalette.inkSecondary)
                        }
                        Spacer()
                        if let received {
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
                    .padding(.top, 4)
                }
            }
            .padding(24)
            .disabled(busy)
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
                await refresh()
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }
}
