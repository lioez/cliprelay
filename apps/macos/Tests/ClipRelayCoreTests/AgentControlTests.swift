import Testing
import Foundation
@testable import ClipRelayCore

@Suite("本机控制面与内置内核路径")
struct AgentControlTests {
    @Test("内置内核路径优先于 ~/.local/bin 和系统路径")
    func bundledBinaryTakesPrecedence() {
        let list = CLILocator.candidates(
            bundleExecutableDir: "/Applications/剪贴桥.app/Contents/MacOS",
            home: "/Users/demo"
        )
        #expect(list == [
            "/Applications/剪贴桥.app/Contents/MacOS/cliprelay",
            "/Users/demo/.local/bin/cliprelay",
            "/usr/local/bin/cliprelay",
            "/opt/homebrew/bin/cliprelay",
        ])
    }

    @Test("解析 agent.json 发现文件并构造 127.0.0.1 控制面 URL")
    func decodesDiscoveryFile() throws {
        let raw = """
        {"pid":1234,"port":54321,"token":"local-ipc-token","version":"0.2.3","started_at":1700000000000,"server":"wss://clip.example.com/ws","device":"Mac"}
        """
        let discovery = try JSONDecoder().decode(AgentDiscovery.self, from: Data(raw.utf8))
        #expect(discovery.pid == 1234)
        #expect(discovery.port == 54321)
        #expect(discovery.token == "local-ipc-token")
        #expect(discovery.endpointURL(path: "/state")?.absoluteString == "http://127.0.0.1:54321/state")
    }

    @Test("默认发现文件路径遵循 XDG_STATE_HOME 或 ~/.local/state")
    func defaultDiscoveryURL() {
        let xdg = AgentControlClient.defaultDiscoveryURL(environment: ["XDG_STATE_HOME": "/tmp/state"])
        #expect(xdg.path == "/tmp/state/cliprelay/agent.json")

        let home = AgentControlClient.defaultDiscoveryURL(environment: ["HOME": "/Users/demo"])
        #expect(home.path == "/Users/demo/.local/state/cliprelay/agent.json")
    }
}
