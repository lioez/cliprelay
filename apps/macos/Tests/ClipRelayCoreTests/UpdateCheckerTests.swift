import ClipRelayCore
import Foundation
import XCTest

final class UpdateCheckerTests: XCTestCase {
    func testVersionComparison() {
        XCTAssertTrue(UpdateChecker.isNewer("v0.2.5", than: "0.2.4"))
        XCTAssertTrue(UpdateChecker.isNewer("0.2.5+13", than: "0.2.4"))
        XCTAssertTrue(UpdateChecker.isNewer("0.2.4+13", than: "0.2.4+12"))
        XCTAssertTrue(UpdateChecker.isNewer("v1.0.0", than: "0.9.9"))
        XCTAssertFalse(UpdateChecker.isNewer("v0.2.4", than: "0.2.4"))
        XCTAssertFalse(UpdateChecker.isNewer("0.2.3", than: "0.2.4"))
        XCTAssertFalse(UpdateChecker.isNewer("0.2.4+12", than: "0.2.4"))
    }

    func testHubUpdateURL() {
        let url = UpdateChecker.hubUpdateURL(arch: "arm64", channel: "stable", build: 12)
        XCTAssertEqual(
            url.absoluteString,
            "https://apps.lioez.top/api/updates?software=cliprelay&platform=macos&arch=arm64&channel=stable&build=12"
        )
    }

    func testParseHubAvailableAndUpToDate() {
        let json = """
        {
          "updateAvailable": true,
          "latest": {
            "version": "0.2.5",
            "buildNumber": 13,
            "channel": "stable",
            "notes": ["双源更新检查"],
            "pageUrl": "https://apps.lioez.top/?app=cliprelay",
            "file": {
              "platform": "macos",
              "arch": "arm64",
              "url": "https://apps.lioez.top/downloads/cliprelay/0.2.5-macos-13/cliprelay-macos-arm64-abc.zip"
            }
          }
        }
        """.data(using: .utf8)!

        let res = UpdateChecker.parseHubResponse(json, currentVersion: "0.2.4", currentBuild: 12)
        guard case .available(let update) = res else {
            return XCTFail("Expected available update, got \(res)")
        }
        XCTAssertEqual(update.source, .hub)
        XCTAssertEqual(update.version, "0.2.5")
        XCTAssertEqual(
            update.url.absoluteString,
            "https://apps.lioez.top/downloads/cliprelay/0.2.5-macos-13/cliprelay-macos-arm64-abc.zip"
        )
        XCTAssertEqual(update.notes, ["双源更新检查"])

        let upToDate = """
        {"updateAvailable":false,"latest":{"version":"0.2.4","buildNumber":12}}
        """.data(using: .utf8)!
        XCTAssertEqual(
            UpdateChecker.parseHubResponse(upToDate, currentVersion: "0.2.4", currentBuild: 12),
            .upToDate(latestVersion: "0.2.4")
        )

        let empty = """
        {"updateAvailable":false,"latest":null}
        """.data(using: .utf8)!
        XCTAssertEqual(
            UpdateChecker.parseHubResponse(empty, currentVersion: "0.2.4", currentBuild: 12),
            .upToDate(latestVersion: nil)
        )
    }

    func testParseGitHubResponse() {
        let newer = """
        {"tag_name":"v0.2.5","html_url":"https://github.com/lioez/cliprelay/releases/tag/v0.2.5"}
        """.data(using: .utf8)!
        guard case .available(let update) = UpdateChecker.parseGitHubResponse(newer, currentVersion: "0.2.4") else {
            return XCTFail("Expected GitHub update")
        }
        XCTAssertEqual(update.source, .github)
        XCTAssertEqual(update.version, "v0.2.5")

        let same = """
        {"tag_name":"v0.2.4"}
        """.data(using: .utf8)!
        XCTAssertEqual(
            UpdateChecker.parseGitHubResponse(same, currentVersion: "0.2.4"),
            .upToDate(latestVersion: "v0.2.4")
        )
    }

    func testReportSummaryCombinations() {
        let hubAvail = SourceCheck.available(
            SourceUpdate(
                source: .hub,
                version: "0.2.5",
                url: URL(string: "https://apps.lioez.top/dl.zip")!,
                pageURL: UpdateChecker.hubPageURL
            )
        )
        let ghAvail = SourceCheck.available(
            SourceUpdate(
                source: .github,
                version: "v0.2.5",
                url: URL(string: "https://github.com/lioez/cliprelay/releases/tag/v0.2.5")!,
                pageURL: UpdateChecker.githubReleasesURL
            )
        )

        let both = UpdateCheckReport(hub: hubAvail, github: ghAvail)
        XCTAssertTrue(both.hasUpdate)
        XCTAssertTrue(both.summaryLine().contains("下载站 0.2.5"))
        XCTAssertTrue(both.summaryLine().contains("GitHub v0.2.5"))

        let partial = UpdateCheckReport(hub: .upToDate(latestVersion: "0.2.4"), github: .failed("timeout"))
        XCTAssertFalse(partial.hasUpdate)
        XCTAssertFalse(partial.allFailed)
        XCTAssertTrue(partial.summaryLine().contains("下载站已确认"))

        let failed = UpdateCheckReport(hub: .failed("err"), github: .failed("err"))
        XCTAssertTrue(failed.allFailed)
    }
}
