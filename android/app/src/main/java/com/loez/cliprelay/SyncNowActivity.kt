package com.loez.cliprelay

import android.app.Activity
import android.content.ClipboardManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Lightweight visible bottom card for the Quick Settings tile.
 * Automatically tries a focused clipboard read once the shade releases focus;
 * handles paused / initializing / sensitive-skipped states accurately and keeps a
 * clear 1-tap "粘贴并发送" button whenever manual confirmation is needed.
 */
class SyncNowActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var titleView: TextView
    private lateinit var messageView: TextView
    private lateinit var pasteButton: Button
    private lateinit var cancelButton: Button

    private var reading = false
    private var focused = false
    private var finishedSent = false
    private val started = SystemClock.elapsedRealtime()
    private fun elapsed() = SystemClock.elapsedRealtime() - started

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContext.install(this)
        window.setGravity(Gravity.BOTTOM)
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.attributes = window.attributes.apply { dimAmount = 0.28f }
        setFinishOnTouchOutside(true)

        buildCardUi()
        RelayService.ensureRunning(this)
        Trace.record("tile_wait")

        handler.postDelayed({
            if (!focused && !finishedSent && !isFinishing) {
                Trace.record("tile_focus_timeout", elapsed())
                keepAliveLog("[磁贴] 控制中心未及时释放焦点，保留可见卡片等待点击发送")
                showManualPrompt("轻点下方按钮发送当前剪贴板内容。")
            }
        }, 1200)
    }

    private fun resolveDark(): Boolean {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return when (ConfigStore(this).themeMode) {
            ThemeMode.DARK -> true
            ThemeMode.LIGHT -> false
            ThemeMode.SYSTEM -> systemDark
        }
    }

    private fun buildCardUi() {
        val isDark = resolveDark()
        val cardBg = if (isDark) Color.parseColor("#1E2025") else Color.parseColor("#FFFFFF")
        val titleColor = if (isDark) Color.parseColor("#F1F3F6") else Color.parseColor("#181A1F")
        val subColor = if (isDark) Color.parseColor("#A7B0BE") else Color.parseColor("#5C6470")
        val primaryColor = Color.parseColor("#2563EB")
        val secondaryBg = if (isDark) Color.parseColor("#2C313A") else Color.parseColor("#EEF1F6")
        val secondaryText = if (isDark) Color.parseColor("#E3E7EE") else Color.parseColor("#242933")

        val baseBottom = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), baseBottom)
            setOnApplyWindowInsetsListener { view, insets ->
                val bottomInset = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetBottom
                }
                view.setPadding(dp(16), dp(12), dp(16), baseBottom + bottomInset)
                insets
            }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadius = dp(20).toFloat()
            }
            elevation = dp(6).toFloat()
        }

        titleView = TextView(this).apply {
            text = "剪贴桥 · 发送剪贴板"
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        messageView = TextView(this).apply {
            text = "正在读取当前剪贴板…"
            setTextColor(subColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(6), 0, dp(14))
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        cancelButton = Button(this).apply {
            text = "取消"
            isAllCaps = false
            setTextColor(secondaryText)
            backgroundTintList = ColorStateList.valueOf(secondaryBg)
            visibility = View.GONE
            setOnClickListener { closeWindow() }
        }
        pasteButton = Button(this).apply {
            text = "粘贴并发送"
            isAllCaps = false
            setTextColor(Color.WHITE)
            backgroundTintList = ColorStateList.valueOf(primaryColor)
            visibility = View.GONE
            setOnClickListener { readClipboard(manual = true) }
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), 1)
        }
        actions.addView(cancelButton)
        actions.addView(spacer)
        actions.addView(pasteButton)

        card.addView(titleView)
        card.addView(messageView)
        card.addView(actions)
        root.addView(card)
        setContentView(root)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !focused && !isFinishing) {
            focused = true
            Trace.record("tile_focus", elapsed())
            readClipboard(manual = false)
        }
    }

    private fun readClipboard(manual: Boolean) {
        if (reading || finishedSent || isFinishing || isDestroyed) return
        if (!hasWindowFocus() && !manual) return
        reading = true
        val store = ConfigStore(this)
        if (store.skipSensitiveEnabled() && isPrimarySensitive()) {
            reading = false
            keepAliveLog("[磁贴] 检测到系统敏感内容标记，已跳过发送")
            showManualPrompt("检测到密码或验证码等敏感内容，已按设置跳过。可在「常用设置」中调整。", showPaste = false)
            return
        }
        ClipboardWatcher.tryFocusedTileSync { result ->
            reading = false
            if (isFinishing || isDestroyed) return@tryFocusedTileSync
            when (result) {
                TileSyncResult.Sent -> {
                    finishedSent = true
                    Trace.record("tile_read", elapsed())
                    titleView.text = "已发送到剪贴桥"
                    messageView.text = "其他在线设备将很快收到。"
                    pasteButton.visibility = View.GONE
                    cancelButton.visibility = View.GONE
                    handler.postDelayed({ closeWindow() }, 450)
                }
                TileSyncResult.Paused -> {
                    showManualPrompt("同步已暂停，请先在剪贴桥中恢复同步。", showPaste = false)
                }
                TileSyncResult.SensitiveSkipped -> {
                    showManualPrompt("检测到密码或验证码等敏感内容，已按设置跳过。可在「常用设置」中调整。", showPaste = false)
                }
                TileSyncResult.AlreadySynced -> {
                    showManualPrompt("当前剪贴板已是本机刚接收的图片，无需重复发送。", showPaste = false)
                }
                TileSyncResult.Initializing -> {
                    if (!manual && elapsed() < 3500) {
                        messageView.text = "正在启动同步服务…"
                        handler.postDelayed({ readClipboard(manual = false) }, 150)
                    } else {
                        showManualPrompt("同步服务仍在初始化，稍后轻点「粘贴并发送」。")
                    }
                }
                TileSyncResult.Unavailable -> {
                    if (!manual && elapsed() < 600) {
                        handler.postDelayed({ readClipboard(manual = false) }, 80)
                    } else {
                        Trace.record("tile_read_timeout", elapsed())
                        showManualPrompt("当前未能自动读取剪贴板，请轻点「粘贴并发送」重试。")
                    }
                }
            }
        }
    }

    private fun isPrimarySensitive(): Boolean {
        return try {
            val cm = getSystemService(ClipboardManager::class.java)
            ClipboardIO.isSensitiveDescription(cm?.primaryClipDescription)
        } catch (_: Throwable) {
            false
        }
    }

    private fun showManualPrompt(text: String, showPaste: Boolean = true) {
        if (isFinishing || isDestroyed || finishedSent) return
        messageView.text = text
        pasteButton.visibility = if (showPaste) View.VISIBLE else View.GONE
        cancelButton.text = if (showPaste) "取消" else "知道了"
        cancelButton.visibility = View.VISIBLE
    }

    private fun closeWindow() {
        if (!isFinishing && !isDestroyed) finishAndRemoveTask()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
