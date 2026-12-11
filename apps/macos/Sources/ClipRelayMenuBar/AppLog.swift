import Foundation
import os

enum AppLog {
    static let app = Logger(subsystem: "com.loez.cliprelay.menubar", category: "app")
    static let cli = Logger(subsystem: "com.loez.cliprelay.menubar", category: "cli")
    static let ui = Logger(subsystem: "com.loez.cliprelay.menubar", category: "ui")
}
