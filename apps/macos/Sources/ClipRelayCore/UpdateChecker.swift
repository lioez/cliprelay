import Foundation

public enum UpdateSource: String, Equatable, Sendable {
    case hub
    case github

    public var label: String {
        switch self {
        case .hub: return "下载站"
        case .github: return "GitHub"
        }
    }
}

public struct SourceUpdate: Equatable, Sendable {
    public let source: UpdateSource
    public let version: String
    public let url: URL
    public let pageURL: URL
    public let notes: [String]

    public init(source: UpdateSource, version: String, url: URL, pageURL: URL, notes: [String] = []) {
        self.source = source
        self.version = version
        self.url = url
        self.pageURL = pageURL
        self.notes = notes
    }
}

public enum SourceCheck: Equatable, Sendable {
    case available(SourceUpdate)
    case upToDate(latestVersion: String?)
    case failed(String)
}

public struct UpdateCheckReport: Equatable, Sendable {
    public let hub: SourceCheck
    public let github: SourceCheck

    public init(hub: SourceCheck, github: SourceCheck) {
        self.hub = hub
        self.github = github
    }

    public var hubUpdate: SourceUpdate? {
        if case .available(let update) = hub { return update }
        return nil
    }

    public var githubUpdate: SourceUpdate? {
        if case .available(let update) = github { return update }
        return nil
    }

    public var hasUpdate: Bool {
        hubUpdate != nil || githubUpdate != nil
    }

    public var allFailed: Bool {
        if case .failed = hub, case .failed = github { return true }
        return false
    }

    public func summaryLine() -> String {
        switch (hub, github) {
        case (.available(let h), .available(let g)):
            return "发现新版本（下载站 \(h.version) · GitHub \(g.version)），可任选渠道下载。"
        case (.available(let h), .upToDate(let gVer)):
            return "下载站发现新版本 \(h.version)（GitHub 当前为 \(gVer ?? "最新版本")）。"
        case (.available(let h), .failed):
            return "下载站发现新版本 \(h.version)（GitHub 暂不可达）。"
        case (.upToDate(let hVer), .available(let g)):
            return "GitHub 发现新版本 \(g.version)（下载站当前为 \(hVer ?? "最新版本")）。"
        case (.failed, .available(let g)):
            return "GitHub 发现新版本 \(g.version)（下载站暂不可达）。"
        case (.upToDate, .upToDate):
            return "已是最新版本（下载站与 GitHub 均已确认）。"
        case (.upToDate, .failed):
            return "已是最新版本（下载站已确认；GitHub 暂不可达）。"
        case (.failed, .upToDate):
            return "已是最新版本（GitHub 已确认；下载站暂不可达）。"
        case (.failed, .failed):
            return "暂时无法检查更新（下载站与 GitHub 均连接失败），请检查网络后重试。"
        }
    }
}

public enum UpdateChecker {
    public static let githubReleasesURL = URL(string: "https://github.com/lioez/cliprelay/releases")!
    public static let hubPageURL = URL(string: "https://apps.lioez.top/?app=cliprelay")!
    public static let githubLatestAPIURL = URL(string: "https://api.github.com/repos/lioez/cliprelay/releases/latest")!
    private static let hubUpdatesAPIBase = "https://apps.lioez.top/api/updates"

    public static func currentArch() -> String {
        #if arch(arm64)
        return "arm64"
        #else
        return "x86_64"
        #endif
    }

    public static func hubUpdateURL(arch: String = currentArch(), channel: String = "stable", build: Int) -> URL {
        var components = URLComponents(string: hubUpdatesAPIBase)!
        components.queryItems = [
            URLQueryItem(name: "software", value: "cliprelay"),
            URLQueryItem(name: "platform", value: "macos"),
            URLQueryItem(name: "arch", value: arch),
            URLQueryItem(name: "channel", value: channel),
            URLQueryItem(name: "build", value: String(max(0, build))),
        ]
        return components.url!
    }

    public static func checkAll(
        currentVersion: String,
        currentBuild: Int,
        arch: String = currentArch(),
        channel: String = "stable",
        session: URLSession? = nil
    ) async -> UpdateCheckReport {
        let activeSession = session ?? defaultSession()
        async let hubResult = checkHub(
            currentVersion: currentVersion,
            currentBuild: currentBuild,
            arch: arch,
            channel: channel,
            session: activeSession
        )
        async let githubResult = checkGitHub(
            currentVersion: currentVersion,
            session: activeSession
        )
        return await UpdateCheckReport(hub: hubResult, github: githubResult)
    }

    private static func defaultSession() -> URLSession {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 10
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config)
    }

    private static func checkHub(
        currentVersion: String,
        currentBuild: Int,
        arch: String,
        channel: String,
        session: URLSession
    ) async -> SourceCheck {
        var request = URLRequest(url: hubUpdateURL(arch: arch, channel: channel, build: currentBuild))
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                return .failed("下载站响应异常")
            }
            guard (200..<300).contains(http.statusCode) else {
                return .failed("下载站 HTTP \(http.statusCode)")
            }
            return parseHubResponse(data, currentVersion: currentVersion, currentBuild: currentBuild)
        } catch {
            return .failed(error.localizedDescription)
        }
    }

    private static func checkGitHub(
        currentVersion: String,
        session: URLSession
    ) async -> SourceCheck {
        var request = URLRequest(url: githubLatestAPIURL)
        request.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        do {
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else {
                return .failed("GitHub 响应异常")
            }
            guard (200..<300).contains(http.statusCode) else {
                return .failed("GitHub HTTP \(http.statusCode)")
            }
            return parseGitHubResponse(data, currentVersion: currentVersion)
        } catch {
            return .failed(error.localizedDescription)
        }
    }

    public static func parseHubResponse(_ data: Data, currentVersion: String, currentBuild: Int) -> SourceCheck {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return .failed("下载站数据格式无效")
        }
        guard let latest = root["latest"] as? [String: Any] else {
            return .upToDate(latestVersion: nil)
        }
        let version = (latest["version"] as? String ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let buildNumber = latest["buildNumber"] as? Int ?? 0
        let updateFlag = root["updateAvailable"] as? Bool ?? false
        let hasNewer = updateFlag ||
            (currentBuild > 0 && buildNumber > currentBuild) ||
            (!version.isEmpty && isNewer(version, than: currentVersion))
        if !hasNewer {
            return .upToDate(latestVersion: version.isEmpty ? nil : version)
        }
        let pageURL = (latest["pageUrl"] as? String).flatMap(URL.init(string:)) ?? hubPageURL
        let fileURL = ((latest["file"] as? [String: Any])?["url"] as? String).flatMap(URL.init(string:)) ?? pageURL
        let notes = (latest["notes"] as? [String] ?? [])
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty }
        return .available(
            SourceUpdate(
                source: .hub,
                version: version.isEmpty ? "build \(buildNumber)" : version,
                url: fileURL,
                pageURL: pageURL,
                notes: notes
            )
        )
    }

    public static func parseGitHubResponse(_ data: Data, currentVersion: String) -> SourceCheck {
        guard let root = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let tag = (root["tag_name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !tag.isEmpty else {
            return .failed("GitHub 数据格式无效")
        }
        guard isNewer(tag, than: currentVersion) else {
            return .upToDate(latestVersion: tag)
        }
        let htmlURL = (root["html_url"] as? String).flatMap(URL.init(string:))
            ?? URL(string: "\(githubReleasesURL.absoluteString)/tag/\(tag)")
            ?? githubReleasesURL
        return .available(
            SourceUpdate(
                source: .github,
                version: tag,
                url: htmlURL,
                pageURL: htmlURL
            )
        )
    }

    public static func isNewer(_ candidate: String, than current: String) -> Bool {
        guard let next = parseVersion(candidate), let installed = parseVersion(current) else {
            return false
        }
        for idx in 0..<3 {
            if next.core[idx] != installed.core[idx] {
                return next.core[idx] > installed.core[idx]
            }
        }
        if let nextBuild = next.build, let installedBuild = installed.build {
            return nextBuild > installedBuild
        }
        return false
    }

    private struct ParsedVersion {
        let core: [Int]
        let build: Int?
    }

    private static func parseVersion(_ raw: String) -> ParsedVersion? {
        var text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("v") || text.hasPrefix("V") {
            text.removeFirst()
        }
        let plusParts = text.split(separator: "+", maxSplits: 1, omittingEmptySubsequences: false)
        let coreParts = plusParts[0].split(separator: ".")
        guard coreParts.count == 3 else { return nil }
        var nums: [Int] = []
        for part in coreParts {
            guard let n = Int(part), n >= 0 else { return nil }
            nums.append(n)
        }
        var build: Int?
        if plusParts.count == 2 {
            guard let b = Int(plusParts[1]), b >= 0 else { return nil }
            build = b
        }
        return ParsedVersion(core: nums, build: build)
    }
}
