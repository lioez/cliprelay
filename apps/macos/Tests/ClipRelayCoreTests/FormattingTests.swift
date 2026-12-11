import Testing
import Foundation
@testable import ClipRelayCore

@Suite("历史条目文案")
struct HistoryFormattingTests {
    static let tz = TimeZone(identifier: "Asia/Shanghai")!

    static func ts(hour: Int, minute: Int) -> Double {
        var components = DateComponents()
        components.year = 2026
        components.month = 12
        components.day = 10
        components.hour = hour
        components.minute = minute
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = tz
        let date = calendar.date(from: components) ?? Date(timeIntervalSince1970: 0)
        return date.timeIntervalSince1970 * 1000
    }

    @Test("文字条目：21:44 文字 · 预览")
    func textLine() {
        let event = SyncEvent(ts: Self.ts(hour: 21, minute: 44), kind: "text", bytes: 8, preview: "你好世界")
        #expect(HistoryFormatter.line(for: event, timeZone: Self.tz) == "21:44 文字 · 你好世界")
    }

    @Test("图片条目：21:44 图片 · 2560x1440")
    func imageLine() {
        let event = SyncEvent(ts: Self.ts(hour: 21, minute: 44), kind: "image", bytes: 4096, preview: "2560x1440")
        #expect(HistoryFormatter.line(for: event, timeZone: Self.tz) == "21:44 图片 · 2560x1440")
    }

    @Test("图片没有分辨率时降级为体积")
    func imageWithoutDimensions() {
        let event = SyncEvent(ts: Self.ts(hour: 9, minute: 5), kind: "image", bytes: 3_145_728, preview: "")
        #expect(HistoryFormatter.line(for: event, timeZone: Self.tz) == "09:05 图片 · 3.0 MB")
    }

    @Test("失败条目标记同步失败")
    func errorLine() {
        let event = SyncEvent(ts: Self.ts(hour: 7, minute: 3), kind: "text", bytes: 0, preview: "", error: "boom")
        #expect(HistoryFormatter.line(for: event, timeZone: Self.tz) == "07:03 文字 · 同步失败")
    }

    @Test("多行预览压成一行 + 截断")
    func multilinePreview() {
        let event = SyncEvent(ts: Self.ts(hour: 12, minute: 0), kind: "text", bytes: 100, preview: "第一行\n第二行")
        #expect(HistoryFormatter.line(for: event, timeZone: Self.tz) == "12:00 文字 · 第一行 第二行")

        let long = String(repeating: "a", count: 60)
        let truncated = HistoryFormatter.line(for: SyncEvent(ts: Self.ts(hour: 12, minute: 0), preview: long), timeZone: Self.tz)
        #expect(truncated.hasSuffix("…"))
        #expect(truncated.count < 60)
    }

    @Test("最多 3 条")
    func limitToThree() {
        let events = (0..<5).map { index in
            SyncEvent(ts: Self.ts(hour: 10, minute: index), kind: "text", bytes: 1, preview: "p\(index)")
        }
        let lines = HistoryFormatter.lines(for: events, limit: 3, timeZone: Self.tz)
        #expect(lines.count == 3)
        #expect(lines[0] == "10:00 文字 · p0")
    }

    @Test("时间戳缺失时用占位符")
    func missingTimestamp() {
        #expect(HistoryFormatter.clockString(0, timeZone: Self.tz) == "--:--")
    }
}
