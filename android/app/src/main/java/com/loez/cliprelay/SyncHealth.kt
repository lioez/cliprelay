package com.loez.cliprelay

enum class HealthLevel(val priority: Int) {
    MISSING(0),
    OPTIONAL(1),
    OK(2)
}

enum class HealthAction {
    NONE,
    OPEN_ROOM,
    START_SERVICE,
    OPEN_ACCESSIBILITY,
    OPEN_GUARD,
    REQUEST_BATTERY,
    OPEN_NOTIFICATIONS,
    ENABLE_BOOT,
    OPEN_OVERLAY,
    OPEN_ADVANCED
}

data class HealthCheckItem(
    val id: String,
    val title: String,
    val detail: String,
    val level: HealthLevel,
    val actionLabel: String = "",
    val action: HealthAction = HealthAction.NONE
)

data class SyncHealthInput(
    val configured: Boolean,
    val serviceRunning: Boolean,
    val connStatus: ConnStatus,
    val accessibilityBound: Boolean,
    val accessibilityEnabled: Boolean,
    val guardPermissionGranted: Boolean,
    val guardEnabled: Boolean,
    val batteryIgnored: Boolean,
    val bootEnabled: Boolean,
    val notificationsGranted: Boolean,
    val overlayGranted: Boolean,
    val usbEnhancedActive: Boolean,
    val shizukuEnhancedActive: Boolean = false
)

data class SyncHealthReport(
    val estimatedRate: Int,
    val summary: String,
    val items: List<HealthCheckItem>
) {
    val missingCount: Int get() = items.count { it.level == HealthLevel.MISSING }
    val optionalCount: Int get() = items.count { it.level == HealthLevel.OPTIONAL }
}

/**
 * Pure evaluator for the one-tap Settings health check and estimated sync rate.
 * Even when every permission and enhancement is enabled, the rate is hard-capped at 99%.
 */
object SyncHealthEvaluator {
    const val MAX_ESTIMATED_RATE = 99

    fun evaluate(input: SyncHealthInput): SyncHealthReport {
        var score = 0
        val items = mutableListOf<HealthCheckItem>()

        // 1. Service & relay connection (25%)
        when {
            !input.configured -> {
                items += HealthCheckItem(
                    id = "service",
                    title = "房间与连接",
                    detail = "尚未加入房间或配置不完整",
                    level = HealthLevel.MISSING,
                    actionLabel = "去配置",
                    action = HealthAction.OPEN_ROOM
                )
            }
            !input.serviceRunning -> {
                items += HealthCheckItem(
                    id = "service",
                    title = "同步服务",
                    detail = "服务未启动，当前不会同步",
                    level = HealthLevel.MISSING,
                    actionLabel = "启动服务",
                    action = HealthAction.START_SERVICE
                )
            }
            input.connStatus == ConnStatus.CONNECTED -> {
                score += 25
                items += HealthCheckItem(
                    id = "service",
                    title = "同步服务",
                    detail = "已连接中转服务器",
                    level = HealthLevel.OK
                )
            }
            else -> {
                score += 12
                items += HealthCheckItem(
                    id = "service",
                    title = "同步服务",
                    detail = "服务运行中，正在连接或重连中转",
                    level = HealthLevel.OPTIONAL
                )
            }
        }

        // 2. Accessibility service (35%)
        when {
            input.accessibilityBound -> {
                score += 35
                items += HealthCheckItem(
                    id = "accessibility",
                    title = "无障碍服务",
                    detail = "已绑定运行，可自动识别复制并保活",
                    level = HealthLevel.OK
                )
            }
            input.accessibilityEnabled -> {
                score += 12
                items += HealthCheckItem(
                    id = "accessibility",
                    title = "无障碍服务",
                    detail = "系统开关已开但服务未绑定，请重新开关或修复",
                    level = HealthLevel.MISSING,
                    actionLabel = "去检查",
                    action = HealthAction.OPEN_ACCESSIBILITY
                )
            }
            else -> {
                items += HealthCheckItem(
                    id = "accessibility",
                    title = "无障碍服务",
                    detail = "未开启，后台复制无法自动触发同步",
                    level = HealthLevel.MISSING,
                    actionLabel = "去开启",
                    action = HealthAction.OPEN_ACCESSIBILITY
                )
            }
        }

        // 3. Accessibility guard (15%)
        when {
            input.guardPermissionGranted && input.guardEnabled -> {
                score += 15
                items += HealthCheckItem(
                    id = "guard",
                    title = "无障碍守护",
                    detail = "已授权且已开启，重启或系统收回时自动恢复",
                    level = HealthLevel.OK
                )
            }
            input.guardPermissionGranted -> {
                score += 8
                items += HealthCheckItem(
                    id = "guard",
                    title = "无障碍守护",
                    detail = "已授权但未开启自动守护开关",
                    level = HealthLevel.OPTIONAL,
                    actionLabel = "去开启",
                    action = HealthAction.OPEN_GUARD
                )
            }
            else -> {
                items += HealthCheckItem(
                    id = "guard",
                    title = "无障碍守护",
                    detail = "未授权，系统回收或重启后可能丢失无障碍",
                    level = HealthLevel.OPTIONAL,
                    actionLabel = "去授权",
                    action = HealthAction.OPEN_GUARD
                )
            }
        }

        // 4. Ignore battery optimization (10%)
        if (input.batteryIgnored) {
            score += 10
            items += HealthCheckItem(
                id = "battery",
                title = "忽略电池优化",
                detail = "已放行后台运行",
                level = HealthLevel.OK
            )
        } else {
            items += HealthCheckItem(
                id = "battery",
                title = "忽略电池优化",
                detail = "未忽略，锁屏后可能被系统冻结",
                level = HealthLevel.MISSING,
                actionLabel = "去放行",
                action = HealthAction.REQUEST_BATTERY
            )
        }

        // 5. Boot auto-start (4%)
        if (input.bootEnabled) {
            score += 4
            items += HealthCheckItem(
                id = "boot",
                title = "开机自启",
                detail = "重启手机后自动恢复同步",
                level = HealthLevel.OK
            )
        } else {
            items += HealthCheckItem(
                id = "boot",
                title = "开机自启",
                detail = "已关闭，重启手机后需手动打开",
                level = HealthLevel.OPTIONAL,
                actionLabel = "开启",
                action = HealthAction.ENABLE_BOOT
            )
        }

        // 6. Notification permission (4%)
        if (input.notificationsGranted) {
            score += 4
            items += HealthCheckItem(
                id = "notifications",
                title = "通知权限",
                detail = "已允许（无障碍连上后自动隐藏常驻通知）",
                level = HealthLevel.OK
            )
        } else {
            items += HealthCheckItem(
                id = "notifications",
                title = "通知权限",
                detail = "未授予，无法显示断开提醒或备用前台通知",
                level = HealthLevel.OPTIONAL,
                actionLabel = "去允许",
                action = HealthAction.OPEN_NOTIFICATIONS
            )
        }

        // 7. Overlay fallback (2%)
        if (input.overlayGranted) {
            score += 2
            items += HealthCheckItem(
                id = "overlay",
                title = "悬浮窗兜底",
                detail = "已授予，无障碍异常时可兜底读取",
                level = HealthLevel.OK
            )
        } else {
            items += HealthCheckItem(
                id = "overlay",
                title = "悬浮窗兜底",
                detail = "未开启（可选，无障碍正常时非必需）",
                level = HealthLevel.OPTIONAL,
                actionLabel = "去开启",
                action = HealthAction.OPEN_OVERLAY
            )
        }

        // 8. Shizuku / USB text enhancement (+4%, caps total at 99%)
        if (input.shizukuEnhancedActive || input.usbEnhancedActive) {
            score += 4
            val label = if (input.shizukuEnhancedActive) "Shizuku 文字增强" else "USB 文字增强"
            val detail = if (input.shizukuEnhancedActive) {
                "已激活，可捕获静默复制，应用更新后自动恢复"
            } else {
                "已激活，可捕获静默复制，应用更新后自动重连"
            }
            items += HealthCheckItem(
                id = "usb",
                title = label,
                detail = detail,
                level = HealthLevel.OK
            )
        } else {
            items += HealthCheckItem(
                id = "usb",
                title = "文字增强（可选）",
                detail = "未激活（Shizuku 或 USB 增强可捕获静默复制）",
                level = HealthLevel.OPTIONAL,
                actionLabel = "去查看",
                action = HealthAction.OPEN_ADVANCED
            )
        }

        val cappedRate = score.coerceIn(0, MAX_ESTIMATED_RATE)
        val sortedItems = items.sortedBy { it.level.priority }
        val summary = when {
            !input.configured -> "尚未完成房间配置"
            !input.serviceRunning -> "服务未启动 · 建议先启动同步"
            cappedRate >= 95 -> "状态极佳 · 日常同步非常稳定"
            cappedRate >= 85 -> "核心权限已齐 · 可按需补齐可选项"
            cappedRate >= 60 -> "基本可用 · 建议补齐缺失权限"
            else -> "缺少关键权限 · 后台同步容易漏发"
        }

        return SyncHealthReport(
            estimatedRate = cappedRate,
            summary = summary,
            items = sortedItems
        )
    }
}
