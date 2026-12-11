import Foundation
import ServiceManagement

enum LaunchAtLogin {
    static var isEnabled: Bool {
        switch SMAppService.mainApp.status {
        case .enabled, .requiresApproval:
            return true
        case .notRegistered, .notFound:
            return false
        @unknown default:
            return false
        }
    }

    static var detail: String {
        switch SMAppService.mainApp.status {
        case .enabled: return "已注册"
        case .requiresApproval: return "等待系统批准"
        case .notRegistered: return "未注册"
        case .notFound: return "系统找不到该 App"
        @unknown default: return "未知"
        }
    }

    static func setEnabled(_ enabled: Bool) {
        let service = SMAppService.mainApp
        do {
            if enabled {
                if service.status != .enabled {
                    try service.register()
                }
            } else if service.status == .enabled || service.status == .requiresApproval {
                try service.unregister()
            }
            AppLog.app.info("launch at login -> \(enabled, privacy: .public), status=\(detail, privacy: .public)")
        } catch {
            // 不弹模态错误：失败只写 os_log，菜单勾选状态保持系统真值。
            AppLog.fault("launch_at_login_failed")
            AppLog.app.error("launch at login \(enabled ? "register" : "unregister") failed: \(String(describing: error), privacy: .public)")
        }
    }
}
