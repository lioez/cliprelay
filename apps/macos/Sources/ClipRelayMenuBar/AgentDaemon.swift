import AppKit
import ClipRelayCore
import Foundation

/// Manages the background Rust `cliprelay` kernel lifecycle, supporting both
/// standalone bundled daemon mode and existing launchd (`com.cliprelay.agent`) setups.
enum AgentDaemon {
    static let launchAgentLabel = "com.cliprelay.agent"

    static var launchAgentPlistURL: URL {
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return URL(fileURLWithPath: home, isDirectory: true)
            .appendingPathComponent("Library/LaunchAgents/\(launchAgentLabel).plist")
    }

    static var envFileURL: URL {
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return URL(fileURLWithPath: home, isDirectory: true)
            .appendingPathComponent(".config/cliprelay/env")
    }

    static var logsDirectoryURL: URL {
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return URL(fileURLWithPath: home, isDirectory: true)
            .appendingPathComponent("Library/Logs", isDirectory: true)
    }

    static var errorLogURL: URL {
        logsDirectoryURL.appendingPathComponent("cliprelay.err.log")
    }

    static var outputLogURL: URL {
        logsDirectoryURL.appendingPathComponent("cliprelay.out.log")
    }

    static var hasLaunchAgentPlist: Bool {
        FileManager.default.fileExists(atPath: launchAgentPlistURL.path)
    }

    static var hasEnvConfig: Bool {
        FileManager.default.fileExists(atPath: envFileURL.path)
    }

    /// Ensures the background Rust kernel is running. If an existing kernel is already
    /// alive (launchd or detached daemon), attaches without restarting it.
    static func ensureRunning(cliPath: String?, control: AgentControlClient) async -> Bool {
        if case .success = await control.fetchState() {
            return true
        }
        if hasLaunchAgentPlist {
            if await kickstartLaunchAgent() {
                return await waitUntilReachable(control: control)
            }
        }
        guard hasEnvConfig, let path = cliPath ?? CLILocator.resolveDefault() else {
            return false
        }
        guard spawnDetached(binaryPath: path) else { return false }
        return await waitUntilReachable(control: control)
    }

    /// Restarts the background Rust kernel cleanly (works for both launchd and standalone mode).
    static func restart(cliPath: String?, control: AgentControlClient) async -> Bool {
        if hasLaunchAgentPlist {
            if await kickstartLaunchAgent() {
                return await waitUntilReachable(control: control)
            }
        }
        if let discovery = control.loadDiscovery(), discovery.pid > 1 {
            kill(discovery.pid, SIGTERM)
            try? await Task.sleep(nanoseconds: 350_000_000)
        }
        guard let path = cliPath ?? CLILocator.resolveDefault() else { return false }
        guard spawnDetached(binaryPath: path) else { return false }
        return await waitUntilReachable(control: control)
    }

    /// Stops the background Rust kernel explicitly (for "停止后台并退出").
    static func stop(control: AgentControlClient) async {
        if hasLaunchAgentPlist {
            let uid = getuid()
            _ = await runSystem("/bin/launchctl", ["bootout", "gui/\(uid)/\(launchAgentLabel)"])
        }
        if let discovery = control.loadDiscovery(), discovery.pid > 1 {
            kill(discovery.pid, SIGTERM)
        }
    }

    /// Clash-style Lightweight Mode: guarantees the Rust background kernel is running
    /// independently, then terminates the entire GUI app process to free 100% of UI memory.
    @MainActor
    static func enterLightweightMode(cliPath: String?, control: AgentControlClient) async {
        _ = await ensureRunning(cliPath: cliPath, control: control)
        AppLog.app.info("entering lightweight mode (GUI exiting, background kernel stays running)")
        NSApp.terminate(nil)
    }

    private static func kickstartLaunchAgent() async -> Bool {
        let uid = getuid()
        let target = "gui/\(uid)/\(launchAgentLabel)"
        if await runSystem("/bin/launchctl", ["kickstart", "-k", target]) {
            return true
        }
        if await runSystem("/bin/launchctl", ["bootstrap", "gui/\(uid)", launchAgentPlistURL.path]) {
            return true
        }
        return false
    }

    /// Launches `cliprelay` detached from this GUI app's lifetime so it keeps running
    /// after entering Lightweight Mode.
    private static func spawnDetached(binaryPath: String) -> Bool {
        let fm = FileManager.default
        try? fm.createDirectory(at: logsDirectoryURL, withIntermediateDirectories: true)
        if !fm.fileExists(atPath: outputLogURL.path) {
            fm.createFile(atPath: outputLogURL.path, contents: nil)
        }
        if !fm.fileExists(atPath: errorLogURL.path) {
            fm.createFile(atPath: errorLogURL.path, contents: nil)
        }
        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/usr/bin/nohup")
        process.arguments = [binaryPath]
        process.environment = ProcessInfo.processInfo.environment
        process.standardInput = FileHandle.nullDevice
        if let outHandle = try? FileHandle(forWritingTo: outputLogURL) {
            _ = try? outHandle.seekToEnd()
            process.standardOutput = outHandle
        } else {
            process.standardOutput = FileHandle.nullDevice
        }
        if let errHandle = try? FileHandle(forWritingTo: errorLogURL) {
            _ = try? errHandle.seekToEnd()
            process.standardError = errHandle
        } else {
            process.standardError = FileHandle.nullDevice
        }
        do {
            try process.run()
            return true
        } catch {
            AppLog.app.error("failed to spawn detached kernel: \(String(describing: error), privacy: .public)")
            return false
        }
    }

    private static func waitUntilReachable(control: AgentControlClient) async -> Bool {
        for _ in 0..<15 {
            if case .success = await control.fetchState() {
                return true
            }
            try? await Task.sleep(nanoseconds: 200_000_000)
        }
        return false
    }

    private static func runSystem(_ path: String, _ arguments: [String]) async -> Bool {
        await withCheckedContinuation { continuation in
            let process = Process()
            process.executableURL = URL(fileURLWithPath: path)
            process.arguments = arguments
            process.standardInput = FileHandle.nullDevice
            process.standardOutput = FileHandle.nullDevice
            process.standardError = FileHandle.nullDevice
            process.terminationHandler = { finished in
                continuation.resume(returning: finished.terminationStatus == 0)
            }
            do {
                try process.run()
            } catch {
                continuation.resume(returning: false)
            }
        }
    }
}
