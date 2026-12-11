import Foundation

/// ~/.config/cliprelay/env 的解析（KEY=VALUE，支持 # 注释 / export / 引号）。
public enum EnvFile {
    public static let relativePath = ".config/cliprelay/env"

    public static func parse(_ content: String) -> [String: String] {
        var values: [String: String] = [:]
        for rawLine in content.split(whereSeparator: { $0 == "\n" || $0 == "\r" }) {
            var line = String(rawLine).trimmingCharacters(in: .whitespaces)
            guard !line.isEmpty, !line.hasPrefix("#") else { continue }
            if line.hasPrefix("export ") {
                line = String(line.dropFirst("export ".count)).trimmingCharacters(in: .whitespaces)
            }
            guard let separator = line.firstIndex(of: "=") else { continue }
            let key = String(line[line.startIndex..<separator]).trimmingCharacters(in: .whitespaces)
            guard !key.isEmpty else { continue }
            let value = String(line[line.index(after: separator)...]).trimmingCharacters(in: .whitespaces)
            values[key] = unquote(value)
        }
        return values
    }

    public static func path(home: String) -> String {
        (home as NSString).appendingPathComponent(relativePath)
    }

    public static func defaultPath() -> String {
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return path(home: home)
    }

    /// 读不到文件就返回空字典，不抛错。
    public static func load(path: String? = nil) -> [String: String] {
        let target = path ?? defaultPath()
        guard let content = try? String(contentsOfFile: target, encoding: .utf8) else { return [:] }
        return parse(content)
    }

    static func unquote(_ value: String) -> String {
        guard value.count >= 2, let first = value.first, let last = value.last else { return value }
        if (first == "\"" && last == "\"") || (first == "'" && last == "'") {
            return String(value.dropFirst().dropLast())
        }
        return value
    }
}

/// 「复制连接信息」子菜单的数据源。
public struct ConnectionInfo: Equatable, Sendable {
    public var address: String?
    public var token: String?
    public var passphrase: String?
    public var device: String?

    public init(address: String? = nil, token: String? = nil, passphrase: String? = nil, device: String? = nil) {
        self.address = address
        self.token = token
        self.passphrase = passphrase
        self.device = device
    }

    public static func make(env: [String: String], status: AgentStatus?) -> ConnectionInfo {
        ConnectionInfo(
            address: nonEmpty(status?.server) ?? nonEmpty(env["CLIPRELAY_SERVER"]),
            token: nonEmpty(env["CLIPRELAY_TOKEN"]),
            passphrase: nonEmpty(env["CLIPRELAY_PASSPHRASE"]),
            device: nonEmpty(status?.device) ?? nonEmpty(env["CLIPRELAY_DEVICE"])
        )
    }

    /// 新设备配置片段：多行 KEY=VALUE，只输出拿得到的键。
    public var snippet: String {
        var lines: [String] = []
        if let address { lines.append("CLIPRELAY_SERVER=\(address)") }
        if let device { lines.append("CLIPRELAY_DEVICE=\(device)") }
        if let token { lines.append("CLIPRELAY_TOKEN=\(token)") }
        if let passphrase { lines.append("CLIPRELAY_PASSPHRASE=\(passphrase)") }
        return lines.joined(separator: "\n")
    }

    static func nonEmpty(_ value: String?) -> String? {
        guard let value, !value.isEmpty else { return nil }
        return value
    }
}
