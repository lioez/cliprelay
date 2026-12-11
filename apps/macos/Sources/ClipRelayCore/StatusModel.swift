import Foundation

/// 本机 agent 控制面 /state 的状态枚举（契约里只允许这几个值）。
public enum AgentPhase: String, Sendable {
    case connected
    case reconnecting
    case paused
    case stopped
    case unknown
}

/// 图标配色档位（AppKit 层负责映射成 NSColor）。
public enum StatusTint: String, Sendable {
    case green
    case yellow
    case orange
    case gray
}

/// GET /state 的响应体，字段名与契约一一对应（snake_case）。
public struct AgentStatus: Equatable, Sendable {
    public var state: String
    public var paused: Bool
    public var device: String
    public var server: String?
    public var connectedSince: Double?
    public var lastSync: Double?
    public var pending: Int?
    public var version: String?

    public init(
        state: String,
        paused: Bool = false,
        device: String = "",
        server: String? = nil,
        connectedSince: Double? = nil,
        lastSync: Double? = nil,
        pending: Int? = nil,
        version: String? = nil
    ) {
        self.state = state
        self.paused = paused
        self.device = device
        self.server = server
        self.connectedSince = connectedSince
        self.lastSync = lastSync
        self.pending = pending
        self.version = version
    }

    public var phase: AgentPhase {
        if paused { return .paused }
        switch state.lowercased() {
        case "connected": return .connected
        case "reconnecting", "connecting": return .reconnecting
        case "paused": return .paused
        case "stopped", "stopping": return .stopped
        default: return .unknown
        }
    }

    /// 菜单第一行的文案：已连接 · desktop / 重连中 / 已暂停 / 未运行
    public var statusLine: String {
        switch phase {
        case .connected:
            return device.isEmpty ? "已连接" : "已连接 · \(device)"
        case .reconnecting:
            return "重连中"
        case .paused:
            return "已暂停"
        case .stopped, .unknown:
            return "未运行"
        }
    }

    public var tint: StatusTint {
        switch phase {
        case .connected: return .green
        case .reconnecting: return .yellow
        case .paused: return .orange
        case .stopped, .unknown: return .gray
        }
    }
}

extension AgentStatus: Decodable {
    enum CodingKeys: String, CodingKey {
        case state
        case paused
        case device
        case server
        case pending
        case version
        case connectedSince = "connected_since"
        case lastSync = "last_sync_ms"
    }

    /// 宽松解码：字段缺失或类型不对都不抛，退化成默认值，避免一个脏字段把整个菜单打空。
    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        state = (try? container.decode(String.self, forKey: .state)) ?? "unknown"
        paused = (try? container.decode(Bool.self, forKey: .paused)) ?? false
        device = (try? container.decode(String.self, forKey: .device)) ?? ""
        server = try? container.decode(String.self, forKey: .server)
        connectedSince = try? container.decode(Double.self, forKey: .connectedSince)
        lastSync = try? container.decode(Double.self, forKey: .lastSync)
        pending = try? container.decode(Int.self, forKey: .pending)
        version = try? container.decode(String.self, forKey: .version)
    }
}

public enum StatusDecoder {
    /// cliprelay status --json 的 stdout 解析入口。
    public static func decode(_ data: Data) throws -> AgentStatus {
        let trimmed = Data(data.drop(while: { $0 == 0x0A || $0 == 0x0D || $0 == 0x20 || $0 == 0x09 }))
        guard !trimmed.isEmpty else {
            throw DecodingError.dataCorrupted(
                .init(codingPath: [], debugDescription: "status 输出为空")
            )
        }
        return try JSONDecoder().decode(AgentStatus.self, from: trimmed)
    }
}
