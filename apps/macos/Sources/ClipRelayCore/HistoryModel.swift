import Foundation

/// cliprelay history --json 里的一条事件。
public struct SyncEvent: Equatable, Sendable {
    public var ts: Double
    public var dir: String
    public var kind: String
    public var bytes: Int
    public var preview: String
    public var device: String?
    public var error: String?

    public init(
        ts: Double,
        dir: String = "in",
        kind: String = "text",
        bytes: Int = 0,
        preview: String = "",
        device: String? = nil,
        error: String? = nil
    ) {
        self.ts = ts
        self.dir = dir
        self.kind = kind
        self.bytes = bytes
        self.preview = preview
        self.device = device
        self.error = error
    }
}

extension SyncEvent: Decodable {
    enum CodingKeys: String, CodingKey {
        case ts
        case dir
        case kind
        case bytes
        case preview
        case device
        case error
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        ts = (try? container.decode(Double.self, forKey: .ts)) ?? 0
        dir = (try? container.decode(String.self, forKey: .dir)) ?? "in"
        kind = (try? container.decode(String.self, forKey: .kind)) ?? "text"
        bytes = (try? container.decode(Int.self, forKey: .bytes)) ?? 0
        preview = (try? container.decode(String.self, forKey: .preview)) ?? ""
        device = try? container.decode(String.self, forKey: .device)
        error = try? container.decode(String.self, forKey: .error)
    }
}

public struct HistoryPayload: Decodable, Sendable {
    public var events: [SyncEvent]

    public init(events: [SyncEvent] = []) {
        self.events = events
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        events = (try? container.decode([SyncEvent].self, forKey: .events)) ?? []
    }

    enum CodingKeys: String, CodingKey {
        case events
    }
}

public enum HistoryDecoder {
    /// 同时兼容 {"events":[...]} 和裸数组两种输出。
    public static func decode(_ data: Data) throws -> [SyncEvent] {
        let trimmed = Data(data.drop(while: { $0 == 0x0A || $0 == 0x0D || $0 == 0x20 || $0 == 0x09 }))
        guard !trimmed.isEmpty else { return [] }
        let decoder = JSONDecoder()
        if let payload = try? decoder.decode(HistoryPayload.self, from: trimmed) {
            return payload.events
        }
        if let events = try? decoder.decode([SyncEvent].self, from: trimmed) {
            return events
        }
        throw DecodingError.dataCorrupted(
            .init(codingPath: [], debugDescription: "history 输出无法解析")
        )
    }
}

public enum HistoryFormatter {
    /// "21:44 文字 · 预览" / "21:44 图片 · 2560x1440"
    public static func line(for event: SyncEvent, timeZone: TimeZone = .current, previewLimit: Int = 36) -> String {
        let clock = clockString(event.ts, timeZone: timeZone)
        let kindLabel = label(for: event.kind)
        if let error = event.error, !error.isEmpty {
            return "\(clock) \(kindLabel) · 同步失败"
        }
        switch event.kind {
        case "image":
            return "\(clock) 图片 · \(imageDetail(event, previewLimit: previewLimit))"
        case "text":
            return "\(clock) 文字 · \(textDetail(event.preview, limit: previewLimit))"
        default:
            return "\(clock) \(kindLabel) · \(textDetail(event.preview, limit: previewLimit))"
        }
    }

    public static func lines(for events: [SyncEvent], limit: Int = 3, timeZone: TimeZone = .current) -> [String] {
        events.prefix(max(limit, 0)).map { line(for: $0, timeZone: timeZone) }
    }

    public static func clockString(_ ts: Double, timeZone: TimeZone) -> String {
        guard ts > 0 else { return "--:--" }
        let date = Date(timeIntervalSince1970: ts / 1000.0)
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = timeZone
        formatter.dateFormat = "HH:mm"
        return formatter.string(from: date)
    }

    static func label(for kind: String) -> String {
        switch kind {
        case "text": return "文字"
        case "image": return "图片"
        default: return kind
        }
    }

    static func imageDetail(_ event: SyncEvent, previewLimit: Int) -> String {
        let preview = event.preview.trimmingCharacters(in: .whitespacesAndNewlines)
        if preview.range(of: #"^\d{1,5}x\d{1,5}$"#, options: .regularExpression) != nil {
            return preview
        }
        if !preview.isEmpty {
            return truncate(preview, limit: previewLimit)
        }
        return bytesLabel(event.bytes)
    }

    static func textDetail(_ preview: String, limit: Int) -> String {
        let flat = truncate(preview, limit: limit)
        return flat.isEmpty ? "(空)" : flat
    }

    public static func truncate(_ text: String, limit: Int) -> String {
        let flat = text
            .replacingOccurrences(of: "\n", with: " ")
            .replacingOccurrences(of: "\r", with: " ")
            .trimmingCharacters(in: .whitespaces)
        if flat.count <= limit { return flat }
        return String(flat.prefix(limit)) + "…"
    }

    public static func bytesLabel(_ bytes: Int) -> String {
        if bytes >= 1024 * 1024 {
            return String(format: "%.1f MB", Double(bytes) / 1_048_576.0)
        }
        if bytes >= 1024 {
            return String(format: "%.0f KB", Double(bytes) / 1024.0)
        }
        return "\(bytes) B"
    }
}
