import Foundation

/// Discovery metadata written by the background Rust agent to ~/.local/state/cliprelay/agent.json.
/// Contains only the local 127.0.0.1 IPC port and session bearer token (never room secrets).
public struct AgentDiscovery: Equatable, Sendable, Decodable {
    public let pid: Int32
    public let port: UInt16
    public let token: String
    public let version: String?
    public let server: String?
    public let device: String?

    public init(
        pid: Int32,
        port: UInt16,
        token: String,
        version: String? = nil,
        server: String? = nil,
        device: String? = nil
    ) {
        self.pid = pid
        self.port = port
        self.token = token
        self.version = version
        self.server = server
        self.device = device
    }

    public func endpointURL(path: String) -> URL? {
        URL(string: "http://127.0.0.1:\(port)\(path)")
    }
}

public enum AgentControlError: Error, Equatable, Sendable {
    case notRunning
    case httpError(Int)
    case invalidResponse
    case transport(String)
}

public struct TransferEventItem: Equatable, Sendable, Decodable {
    public let seq: UInt64
    public let id: String
    public let event: String
    public let ts: Int64
}

public struct TransferEventFeed: Equatable, Sendable, Decodable {
    public let seq: UInt64
    public let events: [TransferEventItem]
}

/// Fast loopback HTTP client talking directly to the running agent's 127.0.0.1 control plane.
/// Avoids spawning CLI subprocesses on every menu open or UI poll.
public final class AgentControlClient: @unchecked Sendable {
    private let discoveryURL: URL
    private let session: URLSession
    private let longPollSession: URLSession

    public init(discoveryURL: URL? = nil, timeout: TimeInterval = 1.5) {
        if let discoveryURL {
            self.discoveryURL = discoveryURL
        } else {
            self.discoveryURL = Self.defaultDiscoveryURL()
        }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = timeout
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.connectionProxyDictionary = [:]
        self.session = URLSession(configuration: config)

        let lpConfig = URLSessionConfiguration.ephemeral
        lpConfig.timeoutIntervalForRequest = 30.0
        lpConfig.timeoutIntervalForResource = 30.0
        lpConfig.requestCachePolicy = .reloadIgnoringLocalCacheData
        lpConfig.connectionProxyDictionary = [:]
        self.longPollSession = URLSession(configuration: lpConfig)
    }

    public static func defaultDiscoveryURL(environment: [String: String] = ProcessInfo.processInfo.environment) -> URL {
        if let stateHome = environment["XDG_STATE_HOME"], !stateHome.isEmpty {
            return URL(fileURLWithPath: stateHome, isDirectory: true)
                .appendingPathComponent("cliprelay/agent.json")
        }
        let home = environment["HOME"].flatMap { $0.isEmpty ? nil : $0 } ?? NSHomeDirectory()
        return URL(fileURLWithPath: home, isDirectory: true)
            .appendingPathComponent(".local/state/cliprelay/agent.json")
    }

    public func loadDiscovery() -> AgentDiscovery? {
        guard let data = try? Data(contentsOf: discoveryURL) else { return nil }
        return try? JSONDecoder().decode(AgentDiscovery.self, from: data)
    }

    public func fetchState() async -> Result<AgentStatus, AgentControlError> {
        let result = await request(method: "GET", path: "/state")
        switch result {
        case .success(let data):
            guard let status = try? StatusDecoder.decode(data) else {
                return .failure(.invalidResponse)
            }
            return .success(status)
        case .failure(let error):
            return .failure(error)
        }
    }

    public func fetchConfig() async -> Result<AgentConfig, AgentControlError> {
        let result = await request(method: "GET", path: "/config")
        switch result {
        case .success(let data):
            let parsed = ConfigOutputParser.parse(String(decoding: data, as: UTF8.self))
            return .success(parsed)
        case .failure(let error):
            return .failure(error)
        }
    }

    public func fetchHistory(limit: Int = 20) async -> Result<[SyncEvent], AgentControlError> {
        let clamped = max(1, min(limit, 50))
        let result = await request(method: "GET", path: "/history?limit=\(clamped)")
        switch result {
        case .success(let data):
            guard let events = try? HistoryDecoder.decode(data) else {
                return .failure(.invalidResponse)
            }
            return .success(events)
        case .failure(let error):
            return .failure(error)
        }
    }

    public func setPaused(_ paused: Bool) async -> Result<Void, AgentControlError> {
        let result = await request(method: "POST", path: paused ? "/pause" : "/resume")
        switch result {
        case .success:
            return .success(())
        case .failure(let error):
            return .failure(error)
        }
    }

    public func waitForTransferEvents(after: UInt64? = nil, timeoutMs: Int = 20_000) async -> Result<TransferEventFeed, AgentControlError> {
        var path = "/transfers/events?timeout_ms=\(max(0, min(timeoutMs, 25_000)))"
        if let after {
            path += "&after=\(after)"
        }
        guard let discovery = loadDiscovery(),
              let url = discovery.endpointURL(path: path) else {
            return .failure(.notRunning)
        }
        var req = URLRequest(url: url)
        req.httpMethod = "GET"
        req.setValue("Bearer \(discovery.token)", forHTTPHeaderField: "Authorization")
        do {
            let (data, response) = try await longPollSession.data(for: req)
            guard let http = response as? HTTPURLResponse else {
                return .failure(.invalidResponse)
            }
            guard (200..<300).contains(http.statusCode) else {
                return .failure(.httpError(http.statusCode))
            }
            guard let feed = try? JSONDecoder().decode(TransferEventFeed.self, from: data) else {
                return .failure(.invalidResponse)
            }
            return .success(feed)
        } catch {
            return .failure(.notRunning)
        }
    }

    private func request(method: String, path: String) async -> Result<Data, AgentControlError> {
        guard let discovery = loadDiscovery(),
              let url = discovery.endpointURL(path: path) else {
            return .failure(.notRunning)
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.setValue("Bearer \(discovery.token)", forHTTPHeaderField: "Authorization")
        do {
            let (data, response) = try await session.data(for: req)
            guard let http = response as? HTTPURLResponse else {
                return .failure(.invalidResponse)
            }
            guard (200..<300).contains(http.statusCode) else {
                return .failure(.httpError(http.statusCode))
            }
            return .success(data)
        } catch {
            return .failure(.notRunning)
        }
    }
}
