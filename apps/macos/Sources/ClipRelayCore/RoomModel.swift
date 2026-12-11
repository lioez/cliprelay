import Foundation

public struct RoomMember: Equatable, Sendable, Decodable {
    public let id: String
    public let device: String
    public let admin: Bool
    public let online: Bool

    public init(id: String, device: String, admin: Bool, online: Bool) {
        self.id = id
        self.device = device
        self.admin = admin
        self.online = online
    }
}

public struct RoomInfo: Equatable, Sendable, Decodable {
    public let room: String
    public let name: String
    public let selfId: String
    public let members: [RoomMember]

    private enum CodingKeys: String, CodingKey {
        case room
        case name
        case selfId = "self"
        case members
    }

    public var isSelfAdmin: Bool {
        members.first(where: { $0.id == selfId })?.admin == true
    }

    public var otherMembers: [RoomMember] {
        members.filter { $0.id != selfId }
    }

    public func formattedLines() -> String {
        let memberLines = members.map { member in
            let role = member.admin ? "管理员" : "成员"
            let presence = member.online ? "在线" : "离线"
            let isSelf = member.id == selfId
            return [member.device, isSelf ? "本机" : nil, role, presence]
                .compactMap { $0 }
                .joined(separator: " · ")
        }
        return ([name] + memberLines).joined(separator: "\n")
    }
}

public enum RoomDecoder {
    public static func decode(_ data: Data) throws -> RoomInfo {
        try JSONDecoder().decode(RoomInfo.self, from: data)
    }
}

public enum RoomServerFormatter {
    /// Convert a WebSocket relay address (e.g. wss://clip.example.com/ws) into
    /// an HTTPS origin suitable for pre-filling the Create Room dialog.
    public static func defaultOrigin(from server: String?) -> String {
        guard let raw = server?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return ""
        }
        let normalized = raw.hasPrefix("wss://")
            ? "https://" + raw.dropFirst("wss://".count)
            : raw
        guard let components = URLComponents(string: normalized),
              let scheme = components.scheme?.lowercased(),
              scheme == "https",
              let host = components.host, !host.isEmpty else {
            return ""
        }
        if let port = components.port {
            return "https://\(host):\(port)"
        }
        return "https://\(host)"
    }
}

public enum RoomInviteValidator {
    public static let prefix = "cliprelay://join#"

    public static func extractURI(from text: String) -> String? {
        for rawLine in text.components(separatedBy: .newlines) {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix(prefix), trimmed.count > prefix.count {
                return trimmed
            }
        }
        return nil
    }
}
