import Testing
import Foundation
@testable import ClipRelayCore

@Suite("房间管理解析")
struct RoomModelTests {
    @Test("解析 room info JSON 并区分本机/管理员/其他成员")
    func decodeRoomInfo() throws {
        let json = """
        {
          "room": "0123456789abcdef0123456789abcdef",
          "name": "我的设备",
          "self": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
          "members": [
            {"id": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "device": "Mac", "admin": true, "online": true},
            {"id": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "device": "Phone", "admin": false, "online": false}
          ]
        }
        """
        let info = try RoomDecoder.decode(Data(json.utf8))
        #expect(info.name == "我的设备")
        #expect(info.isSelfAdmin == true)
        #expect(info.otherMembers.count == 1)
        #expect(info.otherMembers[0].device == "Phone")
        let formatted = info.formattedLines()
        #expect(formatted.contains("Mac · 本机 · 管理员 · 在线"))
        #expect(formatted.contains("Phone · 成员 · 离线"))
    }

    @Test("从 wss 地址提取建房默认 HTTPS 地址")
    func defaultOriginFromWebSocket() {
        #expect(RoomServerFormatter.defaultOrigin(from: "wss://clip.example.com/ws") == "https://clip.example.com")
        #expect(RoomServerFormatter.defaultOrigin(from: "wss://clip.example.com:8443/v2/ws") == "https://clip.example.com:8443")
        #expect(RoomServerFormatter.defaultOrigin(from: "https://clip.example.com/") == "https://clip.example.com")
        #expect(RoomServerFormatter.defaultOrigin(from: "http://clip.example.com") == "")
        #expect(RoomServerFormatter.defaultOrigin(from: nil) == "")
    }

    @Test("从文本或 CLI 输出提取邀请链接")
    func extractInviteURI() {
        let valid = "cliprelay://join#eyJ2IjoyfQ"
        #expect(RoomInviteValidator.extractURI(from: "  \(valid)\n") == valid)
        #expect(RoomInviteValidator.extractURI(from: "qr line\n\(valid)\nhint\n") == valid)
        #expect(RoomInviteValidator.extractURI(from: "cliprelay://join#") == nil)
        #expect(RoomInviteValidator.extractURI(from: "https://example.com") == nil)
    }
}
