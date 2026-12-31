package com.loez.cliprelay

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Minimal accessibility service whose only job is to be bound by system_server.
 * The binding keeps the process at PROC_STATE_PERSISTENT, which is why GKD
 * survives a recents swipe; it does not read screen content.
 */
class RelayA11yService : AccessibilityService() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppContext.install(this)
        ConfigStore(this).wasBound = true
        Trace.record("a11y_bound")
        connected = true
        NotificationHelper.clearGuardHint(this)
        instance = this
        AccessibilityHealer.onServiceConnected()
        keepAliveLog("[保活] 无障碍服务已连接（系统已绑定）")
        if (RelayService.running.value) {
            KeepAlive.ensureOverlay(this)
            RelayService.applyNotificationMode(this)
        }
        val started = RelayService.restoreIfEnabled(this)
        keepAliveLog("[保活] a11y restoreIfEnabled -> " + started)
        sendStateBroadcast()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val type = event?.eventType ?: return
        when (type) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> PollingGate.postpone(3000)
        }
        // Only a real click can mean the user pressed Copy/Cut. Reacting to
        // TYPE_WINDOW_CONTENT_CHANGED text would fire when the toolbar merely
        // appears, which would steal focus and close it.
        when (type) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> detectCopyAction(event)
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> detectCopyToast(event)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> detectCopyWindow(event)
        }
    }

    private fun detectCopyToast(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        // Status-bar notifications carry a Notification parcelable; ignore them so
        // chat messages containing "已复制" do not false-trigger.
        if (event.parcelableData is Notification) return
        val text = extractEventText(event)
        if (CopySignalMatcher.isCopyToast(text)) {
            keepAliveLog("[触发] 检测到复制 Toast（pkg=" + pkg.take(32) + "）")
            triggerCopy("toast:" + text.take(24))
        }
    }

    private fun detectCopyWindow(event: AccessibilityEvent) {
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        val className = event.className?.toString().orEmpty()
        val text = extractEventText(event)
        if (CopySignalMatcher.isCopyWindow(pkg, className, text)) {
            keepAliveLog("[触发] 检测到复制提示窗（pkg=" + pkg.take(32) + "）")
            triggerCopy("window:" + (text.ifBlank { className }).take(24))
        }
    }

    private fun extractEventText(event: AccessibilityEvent): String {
        val parts = ArrayList<String>(2)
        try {
            val joined = event.text?.joinToString(" ").orEmpty().trim()
            if (joined.isNotEmpty()) parts.add(joined)
        } catch (_: Throwable) {
        }
        val desc = event.contentDescription?.toString().orEmpty().trim()
        if (desc.isNotEmpty()) parts.add(desc)
        return parts.joinToString(" ")
    }

    private fun detectCopyAction(event: AccessibilityEvent) {
        try {
            val node = event.source
            val text = node?.text?.toString().orEmpty()
            val description = node?.contentDescription?.toString().orEmpty()
            val viewId = node?.viewIdResourceName.orEmpty()
            val eventText = try {
                event.text?.joinToString(" ").orEmpty()
            } catch (t: Throwable) {
                ""
            }
            val eventDescription = event.contentDescription?.toString().orEmpty()

            if (node != null) {
                val ownOrEvent = CopySignalMatcher.matchClickedAction(
                    nodeText = text,
                    nodeDescription = description,
                    nodeViewId = viewId,
                    nodeEnabled = node.isEnabled,
                    eventText = eventText,
                    eventDescription = eventDescription
                )
                if (ownOrEvent != null) {
                    triggerCopy(ownOrEvent)
                    return
                }
                if (node.isEnabled && text.isBlank() && description.isBlank() && node.childCount > 0) {
                    val counter = intArrayOf(0)
                    val childMatched = findCopyNode(
                        node,
                        0,
                        counter,
                        maxDepth = 4,
                        maxNodes = 24,
                        skipClickableChildren = true
                    )
                    if (childMatched != null) {
                        triggerCopy(childMatched)
                    }
                }
                return
            }

            if (eventText.isNotBlank() || eventDescription.isNotBlank()) {
                CopySignalMatcher.copyLabel(eventText, eventDescription, "")?.let(::triggerCopy)
                return
            }

            // Fallback: walk only the window that produced this click. Tapping
            // "更多" belongs to the photo window (no copy entry); the actual
            // "复制图片" click belongs to the popup window, so this avoids
            // pre-triggering while the menu is still opening.
            val eventWindowRoot = try {
                windows?.firstOrNull { it.id == event.windowId }?.root
            } catch (t: Throwable) {
                null
            }
            val root = eventWindowRoot ?: rootInActiveWindow
            if (root == null) {
                keepAliveLog("[触发] 点击 source 为空，窗口 root 也为空")
                return
            }
            val counter = intArrayOf(0)
            val matched = findCopyNode(root, 0, counter)
            if (matched != null) {
                keepAliveLog("[触发] 窗口遍历命中：" + matched.take(40))
                triggerCopy(matched)
            } else {
                keepAliveLog("[触发] 点击 source 为空，窗口遍历未找到复制节点")
            }
        } catch (t: Throwable) {
            keepAliveLog("[触发] 读取点击节点失败：" + t.javaClass.simpleName)
        }
    }

    private fun findCopyNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        counter: IntArray,
        maxDepth: Int = 15,
        maxNodes: Int = 300,
        skipClickableChildren: Boolean = false
    ): String? {
        if (depth > maxDepth || counter[0] > maxNodes) return null
        counter[0]++
        val text = node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
        val viewId = node.viewIdResourceName.orEmpty()
        if (node.isEnabled) {
            CopySignalMatcher.copyLabel(text, description, viewId)?.let { return it }
        }
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (t: Throwable) {
                null
            } ?: continue
            if (skipClickableChildren && child.isClickable) continue
            val matched = findCopyNode(child, depth + 1, counter, maxDepth, maxNodes, skipClickableChildren)
            if (matched != null) return matched
        }
        return null
    }

    private fun triggerCopy(label: String) {
        ClipboardWatcher.triggerCopyAction(label)
    }

    /** Used by ClipboardWatcher to avoid stealing focus while the user is editing/typing. */
    fun computeEditingActive(): Boolean {
        return try {
            val root = rootInActiveWindow
            val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused?.isEditable == true) return true
            val ws = windows ?: return false
            for (window in ws) {
                if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return true
                val pkg = try {
                    window.root?.packageName?.toString()?.lowercase()
                } catch (t: Throwable) {
                    null
                }
                if (pkg != null &&
                    (pkg.contains("inputmethod") || pkg.contains(".ime") || pkg.contains("keyboard"))
                ) {
                    return true
                }
            }
            false
        } catch (t: Throwable) {
            false
        }
    }

    override fun onInterrupt() {
        keepAliveLog("[保活] 无障碍服务 onInterrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Trace.record("a11y_unbound")
        connected = false
        instance = null
        keepAliveLog("[保活] 无障碍服务 onUnbind")
        AccessibilityHealer.onServiceUnbound(this, "a11y_onunbind")
        // Do not swap overlay types immediately; only fall back if the system
        // really did not rebind within 3s, otherwise the window flickers.
        handler.postDelayed({
            if (!connected && RelayService.running.value) {
                try {
                    keepAliveLog("[保活] 3s 未重绑，切换回应用悬浮窗")
                    KeepAlive.ensureOverlay(AppContext.get())
                } catch (t: Throwable) {
                    keepAliveLog("[保活] 切换回应用悬浮窗失败：" + t.javaClass.simpleName)
                }
            }
        }, 3000)
        sendStateBroadcast()
        // Deliver onRebind if the system binds again to this service instance.
        return true
    }

    override fun onDestroy() {
        connected = false
        instance = null
        keepAliveLog("[保活] 无障碍服务 onDestroy")
        AccessibilityHealer.onServiceUnbound(this, "a11y_ondestroy")
        sendStateBroadcast()
        super.onDestroy()
    }

    private fun sendStateBroadcast() {
        try {
            sendBroadcast(Intent(ACTION_STATE_CHANGED).setPackage(packageName))
        } catch (t: Throwable) {
            keepAliveLog("[保活] 发送无障碍状态广播失败：" + t.javaClass.simpleName)
        }
    }

    companion object {
        const val ACTION_STATE_CHANGED = "com.loez.cliprelay.action.A11Y_STATE"

        @Volatile
        var connected = false

        @Volatile
        internal var instance: RelayA11yService? = null
            private set

        val ticks = MutableStateFlow(0L)

        fun isEditingActive(): Boolean = instance?.computeEditingActive() ?: false
    }
}

internal object CopySignalMatcher {
    private val negativeHints = listOf("失败", "无法", "未复制", "权限", "failed", "error", "cannot", "denied")
    private val positiveToastHints = listOf(
        "已复制",
        "复制成功",
        "已拷贝",
        "拷贝成功",
        "已剪切",
        "剪切成功",
        "复制到剪贴板",
        "存入剪贴板",
        "写入剪贴板",
        "加入剪贴板",
        "剪贴板已更新",
        "copy success",
        "copy succeeded",
        "cut to clipboard"
    )
    private val copiedWord = Regex("\\bcopied\\b")

    private val copyAction = Regex("""复制|剪切|拷贝|\b(copy|cut)\b""", RegexOption.IGNORE_CASE)

    // Return only the matching label so a button's description or ID never logs a long note.
    fun copyLabel(text: String, description: String, viewId: String): String? {
        for (label in listOf(text, description)) {
            val trimmed = label.trim()
            if (trimmed.length <= 24 && copyAction.containsMatchIn(trimmed)) return trimmed
        }
        val resource = viewId.substringAfterLast('/')
        return resource.takeIf { copyAction.containsMatchIn(it.replace('_', ' ')) }
    }

    /**
     * Evaluates a clicked node and its accessibility event text. Menu containers often carry
     * a generic viewId (e.g. menu_item) while their label ("复制图片") lives in event.text or
     * a child TextView, so a non-blank viewId must not short-circuit event.text inspection.
     */
    fun matchClickedAction(
        nodeText: String,
        nodeDescription: String,
        nodeViewId: String,
        nodeEnabled: Boolean,
        eventText: String,
        eventDescription: String
    ): String? {
        if (!nodeEnabled) return null
        return copyLabel(nodeText, nodeDescription, nodeViewId)
            ?: copyLabel(eventText, eventDescription, "")
    }

    fun isCopyToast(text: String): Boolean {
        val normalized = text.trim().lowercase()
        if (normalized.isEmpty()) return false
        if (negativeHints.any { normalized.contains(it) }) return false
        return positiveToastHints.any { normalized.contains(it) } || copiedWord.containsMatchIn(normalized)
    }

    fun isCopyWindow(packageName: String, className: String, text: String): Boolean {
        if (isCopyToast(text)) return true
        val pkg = packageName.lowercase()
        val cls = className.lowercase()
        return (pkg == "com.android.systemui" || pkg.contains("clipboard")) && cls.contains("clipboard")
    }
}
