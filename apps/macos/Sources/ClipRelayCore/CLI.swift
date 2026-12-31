import Foundation

/// CLI 路径解析：App 包内置内核 → $HOME/.local/bin → /usr/local/bin → /opt/homebrew/bin。
public enum CLILocator {
    public static let systemPaths = [
        "/usr/local/bin/cliprelay",
        "/opt/homebrew/bin/cliprelay",
    ]

    public static func candidates(bundleExecutableDir: String? = nil, home: String?) -> [String] {
        var paths: [String] = []
        if let dir = bundleExecutableDir, !dir.isEmpty {
            paths.append((dir as NSString).appendingPathComponent("cliprelay"))
        }
        if let home, !home.isEmpty {
            paths.append(home + "/.local/bin/cliprelay")
        }
        paths.append(contentsOf: systemPaths)
        return paths
    }

    public static func resolve(
        bundleExecutableDir: String? = nil,
        home: String?,
        isExecutable: (String) -> Bool
    ) -> String? {
        candidates(bundleExecutableDir: bundleExecutableDir, home: home).first(where: isExecutable)
    }

    public static func resolveDefault() -> String? {
        let bundleDir = Bundle.main.executableURL?.deletingLastPathComponent().path
        let home = ProcessInfo.processInfo.environment["HOME"] ?? NSHomeDirectory()
        return resolve(bundleExecutableDir: bundleDir, home: home) {
            FileManager.default.isExecutableFile(atPath: $0)
        }
    }
}

public enum CLIError: Error, Equatable, Sendable, CustomStringConvertible {
    case notInstalled
    case launchFailed(String)
    case nonZero(code: Int32, stderr: String)
    case timeout

    public var description: String {
        switch self {
        case .notInstalled: return "CLI 未安装"
        case .launchFailed(let message): return "启动失败: \(message)"
        case .nonZero(let code, let stderr): return "exit \(code): \(stderr)"
        case .timeout: return "调用超时"
        }
    }
}

public enum CLIOutcome: Sendable {
    case success(Data)
    case failure(CLIError)

    public var data: Data? {
        if case .success(let data) = self { return data }
        return nil
    }

    public var error: CLIError? {
        if case .failure(let error) = self { return error }
        return nil
    }
}

public struct CLIProgressHandle: @unchecked Sendable {
    private let cancelAction: () -> Void
    fileprivate init(_ cancelAction: @escaping () -> Void) { self.cancelAction = cancelAction }
    public func cancel() { cancelAction() }
}

/// 只用 Process 调 CLI，不连服务器、不读密钥文件。
public final class CLIClient: @unchecked Sendable {
    public let executablePath: String?
    public let timeout: TimeInterval

    public init(executablePath: String?, timeout: TimeInterval = 3.0) {
        self.executablePath = executablePath
        self.timeout = timeout
    }

    public static func makeDefault(timeout: TimeInterval = 3.0) -> CLIClient {
        CLIClient(executablePath: CLILocator.resolveDefault(), timeout: timeout)
    }

    public func run(_ arguments: [String], stdin: Data? = nil) async -> CLIOutcome {
        guard let path = executablePath else {
            return .failure(.notInstalled)
        }

        return await withCheckedContinuation { (continuation: CheckedContinuation<CLIOutcome, Never>) in
            let process = Process()
            process.executableURL = URL(fileURLWithPath: path)
            process.arguments = arguments
            process.environment = ProcessInfo.processInfo.environment

            let stdoutPipe = Pipe()
            let stderrPipe = Pipe()
            let stdinPipe = stdin.map { _ in Pipe() }
            process.standardOutput = stdoutPipe
            process.standardError = stderrPipe
            process.standardInput = stdinPipe ?? FileHandle.nullDevice

            let gate = CompletionGate()
            let timeout = self.timeout

            let stdout = PipeCapture(stdoutPipe)
            let stderr = PipeCapture(stderrPipe)
            process.terminationHandler = { finished in
                let stdoutData = stdout.result()
                let stderrData = stderr.result()
                guard gate.claim() else { return }
                if finished.terminationStatus == 0 {
                    continuation.resume(returning: .success(stdoutData))
                } else {
                    let message = String(decoding: stderrData, as: UTF8.self)
                    continuation.resume(returning: .failure(.nonZero(code: finished.terminationStatus, stderr: message)))
                }
            }

            do {
                try process.run()
            } catch {
                guard gate.claim() else { return }
                try? stdoutPipe.fileHandleForWriting.close()
                try? stderrPipe.fileHandleForWriting.close()
                try? stdinPipe?.fileHandleForReading.close()
                try? stdinPipe?.fileHandleForWriting.close()
                continuation.resume(returning: .failure(.launchFailed(String(describing: error))))
                return
            }

            try? stdoutPipe.fileHandleForWriting.close()
            try? stderrPipe.fileHandleForWriting.close()
            if let stdinPipe, let stdin {
                try? stdinPipe.fileHandleForReading.close()
                DispatchQueue.global(qos: .userInitiated).async {
                    try? stdinPipe.fileHandleForWriting.write(contentsOf: stdin)
                    try? stdinPipe.fileHandleForWriting.close()
                }
            }

            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + timeout) {
                guard process.isRunning else { return }
                guard gate.claim() else { return }
                process.terminate()
                continuation.resume(returning: .failure(.timeout))
            }
        }
    }

    /// Runs a CLI command while streaming `CLIPRELAY_PROGRESS:` lines from stderr.
    public func runStreaming(
        _ arguments: [String],
        onLine: @escaping @Sendable (String) -> Void,
        onHandle: (@Sendable (CLIProgressHandle) -> Void)? = nil
    ) async -> CLIOutcome {
        guard let path = executablePath else {
            return .failure(.notInstalled)
        }

        return await withCheckedContinuation { (continuation: CheckedContinuation<CLIOutcome, Never>) in
            let process = Process()
            process.executableURL = URL(fileURLWithPath: path)
            process.arguments = arguments
            process.environment = ProcessInfo.processInfo.environment

            let stdoutPipe = Pipe()
            let stderrPipe = Pipe()
            process.standardOutput = stdoutPipe
            process.standardError = stderrPipe
            process.standardInput = FileHandle.nullDevice

            let gate = CompletionGate()
            let timeout = self.timeout
            let stdout = PipeCapture(stdoutPipe)
            let stderr = LineStreamingCapture(stderrPipe, onLine: onLine)

            process.terminationHandler = { finished in
                let stdoutData = stdout.result()
                let stderrData = stderr.result()
                guard gate.claim() else { return }
                if finished.terminationStatus == 0 {
                    continuation.resume(returning: .success(stdoutData))
                } else {
                    let message = String(decoding: stderrData, as: UTF8.self)
                    continuation.resume(returning: .failure(.nonZero(code: finished.terminationStatus, stderr: message)))
                }
            }

            do {
                try process.run()
            } catch {
                guard gate.claim() else { return }
                try? stdoutPipe.fileHandleForWriting.close()
                try? stderrPipe.fileHandleForWriting.close()
                continuation.resume(returning: .failure(.launchFailed(String(describing: error))))
                return
            }

            try? stdoutPipe.fileHandleForWriting.close()
            try? stderrPipe.fileHandleForWriting.close()

            onHandle?(CLIProgressHandle {
                if process.isRunning {
                    process.terminate()
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 2.0) {
                        if process.isRunning {
                            kill(process.processIdentifier, SIGKILL)
                        }
                    }
                }
            })

            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + timeout) {
                guard process.isRunning else { return }
                guard gate.claim() else { return }
                process.terminate()
                continuation.resume(returning: .failure(.timeout))
            }
        }
    }
}

private final class LineStreamingCapture: @unchecked Sendable {
    private let group = DispatchGroup()
    private var tail = Data()

    init(_ pipe: Pipe, onLine: @escaping @Sendable (String) -> Void) {
        group.enter()
        DispatchQueue.global(qos: .utility).async {
            defer { self.group.leave() }
            var pending = Data()
            let maxLineBytes = 65536
            while let chunk = try? pipe.fileHandleForReading.read(upToCount: 4096), !chunk.isEmpty {
                pending.append(chunk)
                while let nl = pending.firstIndex(of: 0x0A) {
                    let lineData = pending.prefix(upTo: nl)
                    pending.removeSubrange(pending.startIndex...nl)
                    let line = String(decoding: lineData, as: UTF8.self)
                    if line.hasPrefix("CLIPRELAY_PROGRESS:") {
                        onLine(String(line.dropFirst("CLIPRELAY_PROGRESS:".count)))
                    } else {
                        self.tail.append(lineData)
                        self.tail.append(0x0A)
                        if self.tail.count > maxLineBytes {
                            self.tail.removeFirst(self.tail.count - maxLineBytes)
                        }
                    }
                }
                if pending.count > maxLineBytes {
                    pending.removeFirst(pending.count - maxLineBytes)
                }
            }
            if !pending.isEmpty {
                let line = String(decoding: pending, as: UTF8.self)
                if line.hasPrefix("CLIPRELAY_PROGRESS:") {
                    onLine(String(line.dropFirst("CLIPRELAY_PROGRESS:".count)))
                } else {
                    self.tail.append(pending)
                }
            }
        }
    }

    func result() -> Data {
        group.wait()
        return tail
    }
}

private final class CompletionGate: @unchecked Sendable {
    private let lock = NSLock()
    private var finished = false

    func claim() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if finished { return false }
        finished = true
        return true
    }
}

private final class PipeCapture: @unchecked Sendable {
    private let group = DispatchGroup()
    private var data = Data()

    init(_ pipe: Pipe) {
        group.enter()
        DispatchQueue.global(qos: .utility).async {
            defer { self.group.leave() }
            while let chunk = try? pipe.fileHandleForReading.read(upToCount: 8192), !chunk.isEmpty {
                self.data.append(chunk.prefix(max(0, 1024 * 1024 - self.data.count)))
            }
        }
    }

    func result() -> Data {
        group.wait()
        return data
    }
}
