import Foundation
import os

enum AppLog {
    static let app = Logger(subsystem: "com.loez.cliprelay.menubar", category: "app")
    static let cli = Logger(subsystem: "com.loez.cliprelay.menubar", category: "cli")
    static let ui = Logger(subsystem: "com.loez.cliprelay.menubar", category: "ui")
}

extension AppLog {
    static let journalQueue = DispatchQueue(label: "com.loez.cliprelay.fault-journal")

    static var journalDirectory: URL {
        let environment = ProcessInfo.processInfo.environment
        if let path = environment["CLIPRELAY_DIAGNOSTICS_DIR"], !path.isEmpty {
            return URL(fileURLWithPath: path, isDirectory: true)
        }
        let base: URL
        if let state = environment["XDG_STATE_HOME"], !state.isEmpty {
            base = URL(fileURLWithPath: state, isDirectory: true)
        } else {
            base = URL(fileURLWithPath: environment["HOME"] ?? NSHomeDirectory(), isDirectory: true)
                .appendingPathComponent(".local/state", isDirectory: true)
        }
        return base.appendingPathComponent("cliprelay/diagnostics", isDirectory: true)
    }

    static func makeJournalDirectory() throws {
        try FileManager.default.createDirectory(at: journalDirectory, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
    }

    static func fault(_ code: String) {
        let tag = try? String(contentsOf: journalDirectory.appendingPathComponent("menu-route"), encoding: .utf8)
        journalQueue.async {
            do {
                try makeJournalDirectory()
                let files = FileManager.default
                let current = journalDirectory.appendingPathComponent("menubar.jsonl")
                let previous = journalDirectory.appendingPathComponent("menubar.previous.jsonl")
                var row: [String: Any] = [
                    "time_ms": Int64(Date().timeIntervalSince1970 * 1000),
                    "component": "macos_menubar",
                    "version": Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "0.0.0",
                    "level": "WARN",
                    "fault": code
                ]
                if let tag, tag.count == 24, tag.allSatisfy({ $0.isHexDigit }) {
                    row["_route"] = tag
                }
                var line = try JSONSerialization.data(withJSONObject: row)
                line.append(10)
                let size = (try? files.attributesOfItem(atPath: current.path)[.size] as? Int) ?? 0
                if size + line.count > 256 * 1024 {
                    if files.fileExists(atPath: previous.path) { try files.removeItem(at: previous) }
                    try files.moveItem(at: current, to: previous)
                }
                if !files.fileExists(atPath: current.path) {
                    guard files.createFile(atPath: current.path, contents: nil,
                                           attributes: [.posixPermissions: 0o600]) else { return }
                }
                let handle = try FileHandle(forWritingTo: current)
                defer { try? handle.close() }
                try handle.seekToEnd()
                try handle.write(contentsOf: line)
            } catch {
                app.error("cannot save local fault journal")
            }
        }
    }
}
