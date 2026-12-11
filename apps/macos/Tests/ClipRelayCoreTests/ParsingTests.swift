import Testing
import Foundation
@testable import ClipRelayCore

@Suite("状态解析")
struct StatusParsingTests {
    @Test("完整 /state JSON 解析")
    func decodeFullStatus() throws {
        let json = """
        {"state":"connected","paused":false,"device":"desktop","server":"wss://clip.example.com/ws","connected_since":1789000000000,"last_sync_ms":1789000001234,"pending":0,"version":"0.1.0"}
        """
        let status = try StatusDecoder.decode(Data(json.utf8))
        #expect(status.state == "connected")
        #expect(status.paused == false)
        #expect(status.device == "desktop")
        #expect(status.server == "wss://clip.example.com/ws")
        #expect(status.connectedSince == 1789000000000)
        #expect(status.lastSync == 1789000001234)
        #expect(status.pending == 0)
        #expect(status.version == "0.1.0")
        #expect(status.phase == .connected)
        #expect(status.statusLine == "已连接 · desktop")
        #expect(status.tint == .green)
    }

    @Test("重连中")
    func reconnecting() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"reconnecting","paused":false,"device":"desktop"}"#.utf8))
        #expect(status.phase == .reconnecting)
        #expect(status.statusLine == "重连中")
        #expect(status.tint == .yellow)
    }

    @Test("已暂停（paused 标志优先）")
    func pausedFlagWins() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"connected","paused":true,"device":"desktop"}"#.utf8))
        #expect(status.phase == .paused)
        #expect(status.statusLine == "已暂停")
        #expect(status.tint == .orange)
    }

    @Test("已暂停（state=paused）")
    func pausedState() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"paused","paused":false,"device":"desktop"}"#.utf8))
        #expect(status.phase == .paused)
        #expect(status.statusLine == "已暂停")
    }

    @Test("未运行")
    func stopped() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"stopped","paused":false,"device":"desktop"}"#.utf8))
        #expect(status.phase == .stopped)
        #expect(status.statusLine == "未运行")
        #expect(status.tint == .gray)
    }

    @Test("未知状态退化为未运行")
    func unknownState() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"banana","paused":false,"device":"x"}"#.utf8))
        #expect(status.phase == .unknown)
        #expect(status.statusLine == "未运行")
    }

    @Test("缺字段也能解析")
    func missingFields() throws {
        let status = try StatusDecoder.decode(Data(#"{"state":"connected"}"#.utf8))
        #expect(status.device == "")
        #expect(status.paused == false)
        #expect(status.statusLine == "已连接")
    }

    @Test("空输出与非法 JSON 抛错")
    func invalidInput() {
        #expect(throws: (any Error).self) { try StatusDecoder.decode(Data("   \n".utf8)) }
        #expect(throws: (any Error).self) { try StatusDecoder.decode(Data("not json".utf8)) }
    }
}

@Suite("CLI 路径解析")
struct CLILocatorTests {
    @Test("候选顺序：$HOME/.local/bin → /usr/local/bin → /opt/homebrew/bin")
    func candidateOrder() {
        let paths = CLILocator.candidates(home: "/Users/example")
        #expect(paths == [
            "/Users/example/.local/bin/cliprelay",
            "/usr/local/bin/cliprelay",
            "/opt/homebrew/bin/cliprelay",
        ])
    }

    @Test("第一个可执行的候选胜出")
    func firstExecutableWins() {
        let found = CLILocator.resolve(home: "/Users/example") { $0.hasPrefix("/opt/homebrew") }
        #expect(found == "/opt/homebrew/bin/cliprelay")
    }

    @Test("全都不可执行时返回 nil")
    func nothingFound() {
        let found = CLILocator.resolve(home: "/Users/example") { _ in false }
        #expect(found == nil)
    }
}

@Suite("env 与连接信息")
struct EnvTests {
    @Test("解析 KEY=VALUE / 注释 / export / 引号")
    func parseEnv() {
        let content = """
        # cliprelay env
        CLIPRELAY_SERVER=wss://clip.example.com/ws
        export CLIPRELAY_DEVICE="desktop"
        CLIPRELAY_TOKEN='deadbeef'
        CLIPRELAY_PASSPHRASE=a b c

        """
        let env = EnvFile.parse(content)
        #expect(env["CLIPRELAY_SERVER"] == "wss://clip.example.com/ws")
        #expect(env["CLIPRELAY_DEVICE"] == "desktop")
        #expect(env["CLIPRELAY_TOKEN"] == "deadbeef")
        #expect(env["CLIPRELAY_PASSPHRASE"] == "a b c")
    }

    @Test("连接信息拼接 + 片段")
    func connectionInfo() {
        let env = [
            "CLIPRELAY_SERVER": "wss://clip.example.com/ws",
            "CLIPRELAY_TOKEN": "tok",
            "CLIPRELAY_PASSPHRASE": "pass",
        ]
        let info = ConnectionInfo.make(env: env, status: nil)
        #expect(info.address == "wss://clip.example.com/ws")
        #expect(info.token == "tok")
        #expect(info.passphrase == "pass")
        #expect(info.snippet == """
        CLIPRELAY_SERVER=wss://clip.example.com/ws
        CLIPRELAY_TOKEN=tok
        CLIPRELAY_PASSPHRASE=pass
        """)
    }

    @Test("status 优先于 env 的 server/device")
    func statusWins() {
        let status = AgentStatus(state: "connected", device: "desktop", server: "wss://live/ws")
        let info = ConnectionInfo.make(env: ["CLIPRELAY_SERVER": "wss://env/ws", "CLIPRELAY_DEVICE": "old"], status: status)
        #expect(info.address == "wss://live/ws")
        #expect(info.device == "desktop")
        #expect(info.token == nil)
        #expect(info.snippet == "CLIPRELAY_SERVER=wss://live/ws\nCLIPRELAY_DEVICE=desktop")
    }
}

@Suite("配置解析")
struct ConfigTests {
    @Test("JSON 形式")
    func parseJSONConfig() {
        let config = ConfigOutputParser.parse(#"{"device":"desktop","images":true,"max_bytes":8388608,"interval_ms":800,"server":"wss://clip.example.com/ws"}"#)
        #expect(config.device == "desktop")
        #expect(config.images == true)
        #expect(config.maxBytes == 8_388_608)
        #expect(config.intervalMs == 800)
        #expect(config.server == "wss://clip.example.com/ws")
    }

    @Test("KEY: VALUE 文本形式")
    func parseTextConfig() {
        let text = """
        device: desktop
        images: off
        max-bytes = 8388608
        interval_ms: 1200
        server: wss://clip.example.com/ws
        """
        let config = ConfigOutputParser.parse(text)
        #expect(config.device == "desktop")
        #expect(config.images == false)
        #expect(config.maxBytes == 8_388_608)
        #expect(config.intervalMs == 1200)
        #expect(config.server == "wss://clip.example.com/ws")
    }

    @Test("杂乱输出不崩，未知字段变 nil")
    func parseGarbage() {
        let config = ConfigOutputParser.parse("hello world\nno separator here\n")
        #expect(config.device == nil)
        #expect(config.images == nil)
        #expect(config.maxBytes == nil)
    }

    @Test("config set 参数按契约拼装")
    func configSetArgs() {
        let current = AgentConfig(device: "desktop", images: true, maxBytes: 8_388_608)
        #expect(ConfigSetArgs.build(device: nil, images: false, maxBytes: nil, merge: current) == [
            "config", "set", "--device", "desktop", "--images", "off", "--max-bytes", "8388608",
        ])
        #expect(ConfigSetArgs.build(device: "phone", images: nil, maxBytes: nil, merge: current) == [
            "config", "set", "--device", "phone", "--images", "on", "--max-bytes", "8388608",
        ])
        #expect(ConfigSetArgs.build(device: nil, images: nil, maxBytes: 2 * 1024 * 1024, merge: AgentConfig()) == [
            "config", "set", "--max-bytes", "2097152",
        ])
    }
}

@Suite("历史解析")
struct HistoryParsingTests {
    @Test("events 包装形式")
    func decodeEventsPayload() throws {
        let json = """
        {"events":[{"ts":1789000000000,"dir":"in","kind":"text","bytes":12,"preview":"你好","device":"pixel","error":null}]}
        """
        let events = try HistoryDecoder.decode(Data(json.utf8))
        #expect(events.count == 1)
        #expect(events[0].kind == "text")
        #expect(events[0].preview == "你好")
        #expect(events[0].device == "pixel")
        #expect(events[0].error == nil)
    }

    @Test("裸数组形式")
    func decodeBareArray() throws {
        let json = #"[{"ts":1789000000000,"kind":"image","bytes":2048,"preview":"2560x1440"}]"#
        let events = try HistoryDecoder.decode(Data(json.utf8))
        #expect(events.count == 1)
        #expect(events[0].kind == "image")
    }

    @Test("空输出 = 空列表")
    func emptyOutput() throws {
        let events = try HistoryDecoder.decode(Data("\n".utf8))
        #expect(events.isEmpty)
    }
}
