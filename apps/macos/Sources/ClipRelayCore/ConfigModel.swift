import Foundation

/// 大小上限三档（MiB）。
public enum SizeLimits {
    public static let allMiB = [1, 2]
}

/// cliprelay config 的可见字段，全部可空（解析不出来就是未知）。
public struct AgentConfig: Equatable, Sendable {
    public var device: String?
    public var images: Bool?
    public var maxBytes: Int?
    public var intervalMs: Int?
    public var server: String?

    public init(
        device: String? = nil,
        images: Bool? = nil,
        maxBytes: Int? = nil,
        intervalMs: Int? = nil,
        server: String? = nil
    ) {
        self.device = device
        self.images = images
        self.maxBytes = maxBytes
        self.intervalMs = intervalMs
        self.server = server
    }
}

/// cliprelay config show 的输出解析：先试 JSON，再退回 KEY: VALUE / KEY=VALUE 逐行解析。
public enum ConfigOutputParser {
    public static func parse(_ text: String) -> AgentConfig {
        if let data = text.data(using: .utf8),
           let object = try? JSONSerialization.jsonObject(with: data),
           let dictionary = object as? [String: Any] {
            return parseJSON(dictionary)
        }
        return parseLines(text)
    }

    static func parseJSON(_ dictionary: [String: Any]) -> AgentConfig {
        var config = AgentConfig()
        config.device = stringValue(dictionary, ["device"])
        config.images = boolValue(dictionary, ["images"])
        config.maxBytes = intValue(dictionary, ["max_bytes", "maxBytes", "max-bytes"])
        config.intervalMs = intValue(dictionary, ["interval_ms", "intervalMs"])
        config.server = stringValue(dictionary, ["server"])
        return config
    }

    static func parseLines(_ text: String) -> AgentConfig {
        var config = AgentConfig()
        for rawLine in text.split(whereSeparator: { $0 == "\n" || $0 == "\r" }) {
            var line = String(rawLine).trimmingCharacters(in: .whitespaces)
            guard !line.isEmpty, !line.hasPrefix("#") else { continue }
            if line.hasPrefix("export ") {
                line = String(line.dropFirst("export ".count)).trimmingCharacters(in: .whitespaces)
            }
            guard let separator = line.firstIndex(where: { $0 == ":" || $0 == "=" }) else { continue }
            let key = normalize(String(line[line.startIndex..<separator]))
            let value = unquote(String(line[line.index(after: separator)...]).trimmingCharacters(in: .whitespaces))
            switch key {
            case "device":
                config.device = value.isEmpty ? nil : value
            case "images":
                config.images = parseBool(value)
            case "max_bytes":
                config.maxBytes = Int(value)
            case "interval_ms":
                config.intervalMs = Int(value)
            case "server":
                config.server = value.isEmpty ? nil : value
            default:
                continue
            }
        }
        return config
    }

    static func normalize(_ key: String) -> String {
        key
            .trimmingCharacters(in: .whitespaces)
            .lowercased()
            .replacingOccurrences(of: "-", with: "_")
            .replacingOccurrences(of: " ", with: "_")
    }

    static func unquote(_ value: String) -> String {
        guard value.count >= 2, let first = value.first, let last = value.last else { return value }
        if (first == "\"" && last == "\"") || (first == "'" && last == "'") {
            return String(value.dropFirst().dropLast())
        }
        return value
    }

    static func parseBool(_ value: String) -> Bool? {
        switch value.lowercased() {
        case "true", "on", "1", "yes": return true
        case "false", "off", "0", "no": return false
        default: return nil
        }
    }

    static func stringValue(_ dictionary: [String: Any], _ keys: [String]) -> String? {
        for key in keys {
            if let value = dictionary[key] as? String {
                return value.isEmpty ? nil : value
            }
            if let value = dictionary[key] as? NSNumber {
                return value.stringValue
            }
        }
        return nil
    }

    static func intValue(_ dictionary: [String: Any], _ keys: [String]) -> Int? {
        for key in keys {
            if let value = dictionary[key] as? Int { return value }
            if let value = dictionary[key] as? Double { return Int(value) }
            if let value = dictionary[key] as? String { return Int(value) }
        }
        return nil
    }

    static func boolValue(_ dictionary: [String: Any], _ keys: [String]) -> Bool? {
        for key in keys {
            if let value = dictionary[key] as? Bool { return value }
            if let value = dictionary[key] as? NSNumber { return value.boolValue }
            if let value = dictionary[key] as? String { return parseBool(value) }
        }
        return nil
    }
}

/// 构造 cliprelay config set 的参数；用户没改的字段用当前已知值补齐。
public enum ConfigSetArgs {
    public static func build(
        device: String? = nil,
        images: Bool? = nil,
        maxBytes: Int? = nil,
        merge current: AgentConfig = AgentConfig()
    ) -> [String] {
        var args = ["config", "set"]
        if let device = device ?? current.device, !device.isEmpty {
            args.append(contentsOf: ["--device", device])
        }
        if let images = images ?? current.images {
            args.append(contentsOf: ["--images", images ? "on" : "off"])
        }
        if let maxBytes = maxBytes ?? current.maxBytes, maxBytes > 0 {
            args.append(contentsOf: ["--max-bytes", String(maxBytes)])
        }
        return args
    }
}
