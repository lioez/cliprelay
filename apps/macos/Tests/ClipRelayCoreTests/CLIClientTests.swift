import Testing
import Foundation
@testable import ClipRelayCore

@Suite("CLI 调用（假 cliprelay 脚本）")
struct CLIClientTests {
    static func makeFakeCLI(_ script: String) throws -> String {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("cliprelay-fake-" + UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appendingPathComponent("cliprelay")
        try script.write(to: url, atomically: true, encoding: .utf8)
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: url.path)
        return url.path
    }

    @Test("假 CLI 冒充 status --json，解析出状态行与配色")
    func fakeStatus() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        if [ "$1" = "status" ]; then
          echo '{"state":"connected","paused":false,"device":"desktop","server":"wss://clip.example.com/ws","connected_since":1789000000000,"last_sync_ms":1789000001234,"pending":0,"version":"0.1.0"}'
          exit 0
        fi
        echo "unexpected args: $*" >&2
        exit 3
        """)
        let client = CLIClient(executablePath: path, timeout: 3.0)
        let outcome = await client.run(["status", "--json"])
        guard let data = outcome.data else {
            Issue.record("expected success, got \(String(describing: outcome.error))")
            return
        }
        let status = try StatusDecoder.decode(data)
        #expect(status.statusLine == "已连接 · desktop")
        #expect(status.tint == .green)
    }

    @Test("假 CLI 返回 paused 状态")
    func fakePaused() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        echo '{"state":"paused","paused":true,"device":"desktop"}'
        exit 0
        """)
        let client = CLIClient(executablePath: path, timeout: 3.0)
        let outcome = await client.run(["status", "--json"])
        let status = try StatusDecoder.decode(outcome.data ?? Data())
        #expect(status.statusLine == "已暂停")
        #expect(status.tint == .orange)
    }

    @Test("假 CLI 冒充 history --json --limit 3")
    func fakeHistory() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        echo '{"events":[{"ts":1789000000000,"dir":"in","kind":"text","bytes":5,"preview":"hello","device":"pixel","error":null},{"ts":1789000001000,"dir":"out","kind":"image","bytes":2048,"preview":"2560x1440","device":null,"error":null}]}'
        exit 0
        """)
        let client = CLIClient(executablePath: path, timeout: 3.0)
        let outcome = await client.run(["history", "--json", "--limit", "3"])
        let events = try HistoryDecoder.decode(outcome.data ?? Data())
        #expect(events.count == 2)
        #expect(events[1].kind == "image")
    }

    @Test("非零退出码 -> nonZero")
    func nonZeroExit() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        echo "agent not running" >&2
        exit 7
        """)
        let client = CLIClient(executablePath: path, timeout: 3.0)
        let outcome = await client.run(["status", "--json"])
        guard case .failure(.nonZero(let code, let stderr)) = outcome else {
            Issue.record("expected nonZero, got \(String(describing: outcome.error))")
            return
        }
        #expect(code == 7)
        #expect(stderr.contains("agent not running"))
    }

    @Test("卡住的 CLI 3s 内被超时打断")
    func timeoutIsEnforced() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        sleep 10
        """)
        let client = CLIClient(executablePath: path, timeout: 0.4)
        let started = Date()
        let outcome = await client.run(["status", "--json"])
        let elapsed = Date().timeIntervalSince(started)
        guard case .failure(.timeout) = outcome else {
            Issue.record("expected timeout, got \(String(describing: outcome.error))")
            return
        }
        #expect(elapsed < 5.0)
    }

    @Test("通过 stdin 传递数据给 CLI（不进 argv）")
    func stdinIsDelivered() async throws {
        let path = try Self.makeFakeCLI("""
        #!/bin/sh
        cat
        """)
        let client = CLIClient(executablePath: path, timeout: 3.0)
        let payload = Data("cliprelay://join#sample\n".utf8)
        let outcome = await client.run(["room", "join"], stdin: payload)
        guard let data = outcome.data else {
            Issue.record("expected success, got \(String(describing: outcome.error))")
            return
        }
        #expect(String(decoding: data, as: UTF8.self) == "cliprelay://join#sample\n")
    }

    @Test("CLI 缺失 -> notInstalled，不崩")
    func missingCLI() async {
        let client = CLIClient(executablePath: nil, timeout: 1.0)
        let outcome = await client.run(["status", "--json"])
        guard case .failure(.notInstalled) = outcome else {
            Issue.record("expected notInstalled")
            return
        }
    }
}
