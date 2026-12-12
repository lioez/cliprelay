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
    @State private var busy = false
    @State private var note = ""
    @State private var shareReport = false
    @State private var received: URL?
    @State private var offline = false

    private func refresh() async {
        let result = await store.makeCLI().run(["room","transfer","list"])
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
            let result = await store.makeCLI(timeout: 7200).run(["room","transfer"] + args)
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
        perform(["receive",item.id,route,url.path], "正在接收并校验文件…", destination: url)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Text("文件传输").font(.title2.bold())
                    Spacer()
                    Button("刷新") { Task { await refresh() } }
                }
                GroupBox {
                    VStack(alignment: .leading, spacing: 10) {
                        Text("发送原文件").font(.headline)
                        Text("选择设备和文件。对方确认后开始传输，请保持此页面打开。").foregroundStyle(.secondary)
                        ForEach(store.roomInfo?.otherMembers ?? [], id: \.id) { member in
                            HStack {
                                Text(member.device)
                                Text(member.online ? "在线" : "离线").foregroundStyle(.secondary)
                                Spacer()
                                Button("选择文件…") {
                                    let dialog = NSOpenPanel()
                                    guard dialog.runModal() == .OK, let url = dialog.url else { return }
                                    perform(["send",member.id,url.path], "正在校验文件、等待接收或传输…")
                                }
                            }
                        }
                    }.frame(maxWidth: .infinity,alignment: .leading)
                }
                HStack {
                    Text("待接收与共享报告").font(.headline)
                    Spacer()
                    Button("共享诊断报告") { shareReport = true }
                }
                if offline { Text("无法获取列表，请确认已加入房间并升级中转服务。") }
                else if items.isEmpty { Text("暂无待接收文件或报告").foregroundStyle(.secondary) }
                ForEach(items) { item in
                    GroupBox {
                        VStack(alignment: .leading,spacing: 8) {
                            Text(item.name).font(.headline).lineLimit(2)
                            Text(item.device + " · " + ByteCountFormatter.string(fromByteCount:item.size,countStyle:.file)).foregroundStyle(.secondary)
                            HStack {
                                if !item.report && item.host != nil {
                                    Button("局域网接收") { receive(item,"lan") }.buttonStyle(.borderedProminent)
                                }
                                Button(item.report ? "下载报告" : "通过中转接收") { receive(item,"relay") }
                                Spacer()
                                if !item.report || item.mine {
                                    Button(item.report ? "删除" : "拒绝", role:.destructive) {
                                        perform(["cancel",item.id], "正在处理…")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            .disabled(busy)
            HStack {
                if busy { ProgressView().controlSize(.small) }
                Text(note)
                Spacer()
                if let received {
                    Button("复制文件") {
                        let board = NSPasteboard.general
                        board.clearContents()
                        note = board.writeObjects([received as NSURL]) ? "可在访达中粘贴文件" : "复制失败"
                    }
                }
            }.padding(.top)
        }.padding(20)
        .alert("向房间成员共享诊断报告？", isPresented: $shareReport) {
            Button("取消",role:.cancel) {}
            Button("共享") { perform(["report"],"正在加密上传…") }
        } message: { Text("包含近期故障类型、版本和时间，不包含剪贴板内容。中转最多保留七天。") }
        .task {
            await store.refreshRoomInfo()
            while !Task.isCancelled {
                await refresh()
                try? await Task.sleep(nanoseconds: 5_000_000_000)
            }
        }
    }
}
