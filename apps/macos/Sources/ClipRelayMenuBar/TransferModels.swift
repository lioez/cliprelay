import Foundation

struct Delivery: Decodable, Identifiable, Equatable {
    let id, name, device, to: String
    let size: Int64
    let host: String?
    let lan2: Int?
    let mine: Bool
    var report: Bool { to.isEmpty }
    var supportsLan2: Bool { lan2 == 1 }
    var safeFileName: String { (name as NSString).lastPathComponent }
}

enum TransferHistoryRetention: Int, CaseIterable, Identifiable {
    case days7 = 7
    case days30 = 30
    case forever = 0

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .days7: return "7 天"
        case .days30: return "30 天"
        case .forever: return "不按天清理"
        }
    }
}

struct TransferHistoryEntry: Codable, Identifiable, Equatable {
    let id: String
    let name: String
    let size: Int64
    let direction: String // "send" | "receive"
    let route: String // "lan2" | "lan" | "relay" | ""
    let peer: String
    let filePath: String
    let timeMs: Int64

    var routeBadge: String {
        switch route {
        case "lan2": return "局域网加密直连"
        case "lan": return "局域网兼容模式"
        case "relay": return "公网中转"
        default: return "未知路径"
        }
    }

    var fileURL: URL? {
        guard !filePath.isEmpty else { return nil }
        return URL(fileURLWithPath: filePath)
    }

    var fileExists: Bool {
        !filePath.isEmpty && FileManager.default.fileExists(atPath: filePath)
    }

    var isPotentiallyExecutable: Bool {
        guard let url = fileURL else { return false }
        return Self.isPotentiallyExecutable(url: url, fileName: name)
    }

    static let executableExtensions: Set<String> = [
        "app", "dmg", "pkg", "mpkg", "command", "tool",
        "sh", "zsh", "bash", "py", "rb", "pl",
        "scpt", "applescript", "workflow", "action",
        "exe", "msi", "bat", "cmd", "jar", "apk",
    ]

    static func isPotentiallyExecutable(url: URL, fileName: String? = nil) -> Bool {
        let nameToCheck = fileName ?? url.lastPathComponent
        let ext = (nameToCheck as NSString).pathExtension.lowercased()
        if executableExtensions.contains(ext) {
            return true
        }
        guard FileManager.default.fileExists(atPath: url.path) else { return false }
        let values = try? url.resourceValues(forKeys: [.isDirectoryKey, .isExecutableKey])
        if values?.isDirectory == false && values?.isExecutable == true {
            return true
        }
        return false
    }
}

struct TransferProgressEvent: Decodable, Equatable {
    let phase: String
    let route: String
    let bytes: Int64
    let total: Int64
    let bps: Int64
    let eta_s: Int64
    let detail: String

    var routeBadge: String {
        switch route {
        case "lan2": return "局域网加密直连"
        case "lan": return "局域网兼容模式"
        case "relay": return "公网中转"
        default: return ""
        }
    }

    var speedLabel: String {
        if bps <= 0 { return "—" }
        let mib = Double(bps) / (1024.0 * 1024.0)
        if mib >= 1.0 { return String(format: "%.2f MiB/s", mib) }
        return String(format: "%.0f KiB/s", Double(bps) / 1024.0)
    }

    var etaLabel: String {
        if eta_s <= 0 { return "—" }
        if eta_s < 60 { return "\(eta_s)秒" }
        return "\(eta_s / 60)分\(eta_s % 60)秒"
    }

    var fraction: Double {
        guard total > 0 else { return 0 }
        return min(1.0, max(0.0, Double(bytes) / Double(total)))
    }
}
