package com.loez.cliprelay

import android.Manifest
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.PermissionChecker
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.clipToBounds
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.draw.clip
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val a11yReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            RelayA11yService.ticks.value = System.currentTimeMillis()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppContext.install(this)
        updateRecents(ConfigStore(this).hideInRecents)
        val light = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) !=
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
        setContent {
            ClipRelayTheme { ClipRelayRoot(intent.getBooleanExtra("open_files", false)) }
        }
    }

    override fun onStart() {
        super.onStart()
        try {
            ContextCompat.registerReceiver(
                this,
                a11yReceiver,
                IntentFilter(RelayA11yService.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (t: Throwable) {
            LogBus.log("注册无障碍状态广播失败：" + t.javaClass.simpleName)
        }
    }

    override fun onStop() {
        try {
            unregisterReceiver(a11yReceiver)
        } catch (t: Throwable) {
            // not registered
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        AppVisibility.foreground = true
        updateRecents(ConfigStore(this).hideInRecents)
        val store = ConfigStore(this)
        if (store.lastEnabled && !RelayService.running.value) {
            RelayService.start(this)
        }
    }

    override fun onPause() {
        AppVisibility.foreground = false
        super.onPause()
    }


}

@Composable
internal fun ClipRelayTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) {
        darkColorScheme(
            primary = Color(0xFF81D8D6), onPrimary = Color(0xFF003638),
            primaryContainer = Color(0xFF164B4C), onPrimaryContainer = Color(0xFFC2F3EE),
            background = Color(0xFF141817), surface = Color(0xFF1E2422),
            surfaceVariant = Color(0xFF29312F), outlineVariant = Color(0xFF394440),
            surfaceContainerHigh = Color(0xFF29312F), onSurfaceVariant = Color(0xFFBDC9C5),
            onBackground = Color(0xFFF3F1EA), onSurface = Color(0xFFF3F1EA),
            surfaceTint = Color(0xFF81D8D6), secondary = Color(0xFF8DDBAE)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF036A71), onPrimary = Color.White,
            primaryContainer = Color(0xFFE3E9E7), onPrimaryContainer = Color(0xFF004F54),
            background = Color(0xFFFAF8F5), surface = Color(0xFFFDFBFA),
            onBackground = Color(0xFF27251E), onSurface = Color(0xFF27251E),
            surfaceTint = Color(0xFF036A71), outline = Color(0xFF807E76),
            surfaceContainer = Color(0xFFF4F2EE),
            surfaceVariant = Color(0xFFF1F0EC), outlineVariant = Color(0xFFE4E3DF),
            surfaceContainerHigh = Color(0xFFFDFAF6), onSurfaceVariant = Color(0xFF65635D),
            secondary = Color(0xFF13743C)
        )
    }
    val shapes = Shapes(
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(28.dp)
    )
    MaterialTheme(colorScheme = colors, shapes = shapes, content = content)
}

@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        content = content
    )
}

@Composable
private fun ClipRelayRoot(openFiles: Boolean) {
    val context = LocalContext.current
    val store = remember { ConfigStore(context) }
    val state by RelayState.state.collectAsStateWithLifecycle()
    val logs by LogBus.flow.collectAsStateWithLifecycle()
    val running by RelayService.running.collectAsStateWithLifecycle()
    val a11yTick by RelayA11yService.ticks.collectAsStateWithLifecycle()

    var files by remember { mutableStateOf(store.transfersEnabled) }
    var page by rememberSaveable { mutableStateOf(if (openFiles && files) "files" else "home") }
    var tab by rememberSaveable { mutableStateOf("控制") }
    var permTick by remember { mutableIntStateOf(0) }
    var permissions by remember { mutableStateOf(quickPermissions(context)) }
    var showNotifyPrompt by remember { mutableStateOf(false) }

    val requestNotifyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permTick++
        if (granted && Permissions.hasNotifications(context)) {
            RelayService.start(context)
        } else {
            showNotifyPrompt = true
        }
    }

    var explainNotifications by rememberSaveable { mutableStateOf(false) }
    if (explainNotifications) AlertDialog(
        onDismissRequest = { explainNotifications = false },
        title = { Text("在通知栏查看同步状态？") },
        text = {
            val logs = context.checkSelfPermission(Permissions.READ_LOGS) == android.content.pm.PackageManager.PERMISSION_GRANTED
            Text("常驻通知有助于保持后台连接，也方便查看同步状态。此权限只用于显示通知，不会读取其他应用的消息。跳过后仍可同步，后台连接可能中断。" +
                if (logs) "\n\n本机此前已授予日志权限。系统可能另行询问是否允许读取设备日志，用于识别复制动作，可单独拒绝。" else "")
        },
        confirmButton = { TextButton(onClick = {
            explainNotifications = false
            requestNotifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }) { Text("继续授权") } },
        dismissButton = { TextButton(onClick = {
            explainNotifications = false
            store.setNotifyEnabled(false)
            RelayService.start(context)
        }) { Text("暂不开启并同步") } }
    )

    fun handleStartService() {
        if (store.notifyEnabled() && !Permissions.hasNotifications(context)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                explainNotifications = true
            } else {
                showNotifyPrompt = true
            }
            return
        }
        if (store.notifyEnabled() && !RelayService.canUseSpecialUse(context)) {
            store.setNotifyEnabled(false)
            Toast.makeText(context, "系统限制前台通知服务，已切换为无通知模式启动", Toast.LENGTH_SHORT).show()
        }
        if (!RelayService.start(context)) {
            showNotifyPrompt = true
        }
    }

    if (showNotifyPrompt) {
        AlertDialog(
            onDismissRequest = { showNotifyPrompt = false },
            title = { Text("选择后台运行方式") },
            text = {
                Text("未开启无障碍服务时，剪贴桥默认使用常驻通知保持后台连接。你可以开启通知权限、前往开启无障碍服务，或先以无通知模式直接启动。")
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = {
                        showNotifyPrompt = false
                        page = "keepalive"
                    }) { Text("去开无障碍") }
                    TextButton(onClick = {
                        showNotifyPrompt = false
                        store.setNotifyEnabled(false)
                        RelayService.start(context)
                    }) { Text("无通知启动") }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showNotifyPrompt = false
                    openNotificationSettings(context)
                }) { Text("开启通知") }
            }
        )
    }

    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permTick++
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var lost by remember { mutableStateOf(false) }
    val bound = remember(a11yTick, permTick) { RelayA11yService.connected }
    val accessibilityEnabled = remember(a11yTick, permTick) {
        AccessibilityHealer.isEnabledInSettings(context)
    }
    val usbStatus by UsbSync.status.collectAsStateWithLifecycle()
    val currentConfig = remember(page, tab, running, permTick) { store.load() }
    val healthReport = remember(
        permissions,
        bound,
        accessibilityEnabled,
        running,
        state.status,
        currentConfig,
        usbStatus,
        permTick
    ) {
        SyncHealthEvaluator.evaluate(
            SyncHealthInput(
                configured = currentConfig.ready(),
                serviceRunning = running,
                connStatus = state.status,
                accessibilityBound = bound,
                accessibilityEnabled = accessibilityEnabled,
                guardPermissionGranted = permissions.writeSecureSettings,
                guardEnabled = store.guardEnabled,
                batteryIgnored = permissions.batteryIgnored,
                bootEnabled = store.bootEnabled(),
                notificationsGranted = permissions.notifications,
                overlayGranted = permissions.overlay,
                usbEnhancedActive = UsbSync.active
            )
        )
    }
    LaunchedEffect(bound, running, permTick) {
        lost = false
        if (!bound && running && store.wasBound) {
            kotlinx.coroutines.delay(3000)
            lost = !RelayA11yService.connected
        }
    }
    LaunchedEffect(permTick, running, a11yTick) {
        permissions = withContext(Dispatchers.IO) { Permissions.status(context) }
    }
    var autoUpdateReport by remember { mutableStateOf<UpdateCheckReport?>(null) }
    var showUpdateDialog by rememberSaveable { mutableStateOf(false) }
    var lastAutoUpdateCheckAt by remember { mutableStateOf(0L) }

    LaunchedEffect(Unit) {
        LogAccessWizard.refresh(context, probe = false)
    }

    LaunchedEffect(resumeTick) {
        if (resumeTick <= 0 || showUpdateDialog) return@LaunchedEffect
        val cached = autoUpdateReport
        if (cached != null && cached.hasUpdate && cached.shouldNotify(store.ignoredUpdateVersion)) {
            showUpdateDialog = true
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (lastAutoUpdateCheckAt > 0L && now - lastAutoUpdateCheckAt < 10_000L) return@LaunchedEffect
        lastAutoUpdateCheckAt = now
        try {
            val next = AppUpdates.checkAll(
                currentVersion = BuildConfig.VERSION_NAME,
                currentBuild = BuildConfig.VERSION_CODE,
                channel = BuildConfig.UPDATE_CHANNEL,
            )
            if (next.hasUpdate) {
                autoUpdateReport = next
                if (next.shouldNotify(store.ignoredUpdateVersion)) {
                    showUpdateDialog = true
                }
            } else if (!next.allFailed) {
                autoUpdateReport = next
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Foreground update check stays silent on network errors.
        }
    }

    val pendingAnnouncement = autoUpdateReport
    if (showUpdateDialog && pendingAnnouncement != null && pendingAnnouncement.hasUpdate) {
        UpdateAnnouncementDialog(
            report = pendingAnnouncement,
            onDismiss = { showUpdateDialog = false },
            onIgnore = {
                pendingAnnouncement.latestVersion?.let { store.ignoredUpdateVersion = it }
                showUpdateDialog = false
            }
        )
    }
    BackHandler(enabled = page == "home" && tab != "控制") { tab = "控制" }
    BackHandler(enabled = page != "home") { page = "home" }

    AnimatedContent(
        targetState = page,
        modifier = Modifier.fillMaxSize().clipToBounds(),
        transitionSpec = {
            val direction = if (targetState == "home") -1 else 1
            (slideInHorizontally(tween(230)) { direction * it / 6 } + fadeIn(tween(190)))
                .togetherWith(slideOutHorizontally(tween(200)) { -direction * it / 9 } + fadeOut(tween(150)))
                .using(SizeTransform(clip = false))
        },
        label = "Settings navigation"
    ) { visiblePage ->
        when (visiblePage) {
            "connection" -> if (store.load().managedRoomId == null) ConnectionPage(store, running, onBack = { page = "home" })
                else RoomPage(store, onStart = ::handleStartService, onBack = { page = "home" })
            "room", "scan", "create", "invite" -> RoomPage(store, onStart = ::handleStartService, onBack = { page = "home" },
                startInvite = visiblePage == "invite",
                startScanning = visiblePage == "scan", startCreating = visiblePage == "create",
                onJoined = {
                    tab = "控制"
                    page = "home"
                })
            "files" -> if (files) TransferPage(null) { page = "home" } else LaunchedEffect(Unit) { page = "home" }
            "sync", "advanced" -> AdvancedSettingsPage(
                store = store,
                managed = currentConfig.managedRoomId != null,
                files = files,
                toggleFiles = { store.transfersEnabled = it; files = store.transfersEnabled },
                onNavigate = { page = it },
                onBack = { page = "home" }
            )
            "keepalive" -> KeepAlivePage(
                permissions = permissions,
                accessibilityBound = bound,
                accessibilityEnabled = accessibilityEnabled,
                store = store,
                onBack = { page = "home" },
                onRefresh = { permTick++ },
                onCopy = { copyToClipboard(context, it, suppressRelay = true) }
            )
            "qs" -> QuickSettingsPage(onBack = { page = "home" })
            "diagnostics" -> DiagnosticsPage(store = store, logs = logs, onBack = { page = "home" })
            "logs" -> LogsPage(logs, onBack = { page = "home" })
            "faults" -> FaultLogPage(store, onBack = { page = "home" })
            "about" -> AboutPage(onNavigate = { page = it }, onBack = { page = "home" })
            "changelog" -> ChangelogPage(onBack = { page = "about" })
            else -> HomePage(
                tab = tab,
                onTab = { tab = it },
                state = state,
                running = running,
                files = files,
                store = store,
                healthReport = healthReport,
                updateReport = autoUpdateReport,
                onOpenUpdateAnnouncement = { showUpdateDialog = true },
                onRefreshHealth = { permTick++ },
                hint = backgroundHint(lost, permissions.writeSecureSettings, bound, permissions.notifications, permissions.batteryIgnored),
                config = currentConfig,
                onSync = { ClipboardWatcher.forceSync("manual") },
                onStart = { handleStartService() },
                onStop = { RelayService.stop(context) },
                onNavigate = { page = it }
            )
        }
    }
}

private fun quickPermissions(context: Context): PermissionStatus {
    return PermissionStatus(
        readLogs = false,
        overlay = Permissions.hasOverlay(context),
        notifications = Permissions.hasNotifications(context),
        batteryIgnored = Permissions.isIgnoringBattery(context),
        notificationListener = Permissions.hasNotificationListener(context),
        accessibility = Permissions.hasAccessibilityService(context),
        writeSecureSettings = Permissions.hasWriteSecureSettings(context),
        readClipboardAppOp = Permissions.readClipboardAppOpAllowed(context)
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomePage(
    files: Boolean,
    store: ConfigStore,
    healthReport: SyncHealthReport,
    updateReport: UpdateCheckReport?,
    onOpenUpdateAnnouncement: () -> Unit,
    onRefreshHealth: () -> Unit,
    hint: String,
    tab: String,
    onTab: (String) -> Unit,
    state: UiState,
    running: Boolean,
    config: AppConfig,
    onSync: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onNavigate: (String) -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (tab == "控制") "剪贴桥" else tab, fontSize = 28.sp, fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
                for ((label, icon) in listOf(
                    "控制" to R.drawable.ic_controls,
                    "记录" to R.drawable.ic_history,
                    "设置" to R.drawable.ic_settings
                )) {
                    NavigationBarItem(
                        selected = tab == label,
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = MaterialTheme.colorScheme.primary, selectedTextColor = MaterialTheme.colorScheme.primary, indicatorColor = Color.Transparent),
                        onClick = { onTab(label) },
                        icon = { Icon(painterResource(icon), contentDescription = null) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { padding ->
        AnimatedContent(
            targetState = tab,
            modifier = Modifier.padding(padding).fillMaxSize(),
            transitionSpec = {
                fadeIn(tween(180)).togetherWith(fadeOut(tween(110)))
            },
            label = "Home tab"
        ) { visibleTab ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                when (visibleTab) {
                    "控制" -> {
                        if (updateReport != null && updateReport.hasUpdate) {
                            SettingsCard(Modifier.fillMaxWidth()) {
                                NavRow(
                                    title = "发现新版本 ${updateReport.latestVersion.orEmpty()}",
                                    subtitle = updateReport.announcementNotes.firstOrNull()
                                        ?: "点击查看更新公告，支持软件内快速更新"
                                ) { onOpenUpdateAnnouncement() }
                            }
                        }
                        if (!config.ready()) {
                            PairingWelcome(onNavigate)
                        } else {
                            StatusCard(state, running, onSync, onStart)
                            SettingsCard {
                                if (config.managedRoomId != null) {
                                    RoomShortcuts(config, state.status, onNavigate)
                                } else {
                                    NavRow("连接设置", "查看或更换配对信息") { onNavigate("connection") }
                                }
                                SettingsDivider()
                                if (files && config.managedRoomId != null) {
                                    NavRow("文件传输", "原图、视频、接收目录与共享报告") { onNavigate("files") }
                                    SettingsDivider()
                                }
                                NavRow("后台权限", hint) { onNavigate("keepalive") }
                            }
                            FirstSyncGuide()
                        }
                    }
                    "记录" -> RecentSyncCard(state.recent)
                    "设置" -> SettingsGroup(
                        store = store,
                        running = running,
                        healthReport = healthReport,
                        updateReport = updateReport,
                        onOpenUpdateAnnouncement = onOpenUpdateAnnouncement,
                        onRefreshHealth = onRefreshHealth,
                        onStart = onStart,
                        onStop = onStop,
                        onNavigate = onNavigate
                    )
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

private fun isAdmin(room: JSONObject): Boolean {
    val members = room.optJSONArray("members") ?: return false
    val self = room.optString("self").takeIf { it.isNotBlank() } ?: return false
    return (0 until members.length()).any { index ->
        val member = members.optJSONObject(index) ?: return@any false
        member.optString("id") == self && member.optBoolean("admin")
    }
}

@Composable
private fun RoomShortcuts(config: AppConfig, status: ConnStatus, navigate: (String) -> Unit) {
    var room by remember(config) { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(config, status) {
        room = try {
            ManagedRooms.request(ManagedRooms.endpoint(config), "info", config.token)
                .takeIf { it.optJSONArray("members") != null && it.optString("name").isNotBlank() }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) { null }
    }
    val current = room
    val admin = current?.let(::isAdmin)
    NavRow(current?.optString("name") ?: "房间与设备",
        if (current == null) "查看成员和在线状态"
        else "${current.getJSONArray("members").length()} 台设备 · 本机是${if (admin == true) "管理员" else "成员"} · 管理房间"
    ) { navigate("room") }
    if (admin == true) {
        SettingsDivider()
        NavRow("邀请设备", "生成一次性二维码") { navigate("invite") }
    }
}

@Composable
private fun FirstSyncGuide() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("getting_started", Context.MODE_PRIVATE) }
    var expanded by rememberSaveable { mutableStateOf(!prefs.getBoolean("dismissed", false)) }
    if (!expanded) {
        TextButton(onClick = { expanded = true }) { Text("查看同步指南") }
        return
    }
    SettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("连接后试一试", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    prefs.edit().putBoolean("dismissed", true).apply()
                    expanded = false
                }) { Text("收起") }
            }
            Text("电脑复制一句话，在手机便签长按粘贴。", style = MaterialTheme.typography.bodyMedium)
            Text("手机复制另一句话，点「立即同步」，再到 Mac 按 ⌘V 粘贴。", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PairingWelcome(navigate: (String) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(painterResource(R.drawable.pair_devices), contentDescription = null,
            modifier = Modifier.fillMaxWidth().height(144.dp))
        Spacer(Modifier.height(26.dp))
        Text("连接手机和电脑", fontSize = 28.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        Text("在 Mac 上打开剪贴桥，进入「房间与设备」，点「创建并显示二维码」。", textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(32.dp))
        Button(onClick = { navigate("scan") }, shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) {
            Text("扫码加入房间", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        TextButton(onClick = { navigate("create") }) { Text("在手机上创建房间", fontSize = 15.sp) }
        Spacer(Modifier.height(16.dp))
        Text("房间内的设备会收到你复制的内容。\n请只扫描可信的邀请。", textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun StatusCard(
    state: UiState,
    running: Boolean,
    onSync: () -> Unit,
    onStart: () -> Unit
) {
    val context = LocalContext.current
    SettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = when {
                !running -> "同步已停止"
                state.paused -> "同步已暂停"
                else -> statusLabel(state.status)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(10.dp).height(10.dp).background(
                    if (state.paused || !running) MaterialTheme.colorScheme.outline else statusColor(state.status),
                    RoundedCornerShape(5.dp)
                ))
                Spacer(Modifier.width(10.dp))
                Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                if (running && !state.paused) {
                    TextButton(onClick = { RelayService.pause(context) }) { Text("暂停同步") }
                }
            }
            Text(
                lastSyncText(state.lastSync),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            when {
                !running -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)) { Text("启动同步") }
                state.paused -> Button(onClick = { RelayService.resume(context) }, modifier = Modifier.fillMaxWidth()) {
                    Text("恢复同步")
                }
                else -> Button(
                    onClick = onSync,
                    enabled = state.status == ConnStatus.CONNECTED && !state.paused,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp)
                ) {
                    val buttonLabel = when {
                        state.status == ConnStatus.CONNECTING -> "正在初始化并连接…"
                        state.status == ConnStatus.RECONNECTING -> "正在重新连接…"
                        else -> "立即同步"
                    }
                    Text(buttonLabel)
                }
            }
        }
    }
}

@Composable
private fun RecentSyncCard(recent: List<SyncEvent>) {
    SettingsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("最近同步", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (recent.isEmpty()) {
                Text("同步过的文字和图片会显示在这里。", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            } else {
                val formatter = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                recent.forEach { event ->
                    val type = if (event.preview.startsWith("图片")) "图片" else "文本"
                    SettingsDivider()
                    Column(Modifier.padding(vertical = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(event.direction + " · " + type, color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                            Text(formatter.format(Date(event.at)), style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(event.preview, style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroup(
    store: ConfigStore,
    running: Boolean,
    healthReport: SyncHealthReport,
    updateReport: UpdateCheckReport?,
    onOpenUpdateAnnouncement: () -> Unit,
    onRefreshHealth: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onNavigate: (String) -> Unit
) {
    val context = LocalContext.current
    var confirmStop by remember { mutableStateOf(false) }
    var images by remember { mutableStateOf(store.imagesEnabled()) }
    if (confirmStop) {
        ConfirmAction(
            title = "停止同步服务？",
            message = "停止后，这台手机将暂停收发剪贴板，直到你再次启动服务。",
            action = "停止服务",
            onDismiss = { confirmStop = false },
            onConfirm = onStop
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SyncHealthCard(
            report = healthReport,
            onRefresh = onRefreshHealth,
            onAction = { action ->
                when (action) {
                    HealthAction.NONE -> Unit
                    HealthAction.OPEN_ROOM -> onNavigate("room")
                    HealthAction.START_SERVICE -> onStart()
                    HealthAction.OPEN_ACCESSIBILITY -> openAccessibilitySettings(context)
                    HealthAction.OPEN_GUARD -> onNavigate("keepalive")
                    HealthAction.REQUEST_BATTERY -> requestIgnoreBattery(context)
                    HealthAction.OPEN_NOTIFICATIONS -> openNotificationSettings(context)
                    HealthAction.ENABLE_BOOT -> {
                        store.setBootEnabled(true)
                        onRefreshHealth()
                    }
                    HealthAction.OPEN_OVERLAY -> openOverlaySettings(context)
                    HealthAction.OPEN_ADVANCED -> onNavigate("advanced")
                }
            }
        )

        Text("常用设置", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        SettingsCard {
            NavRow("房间与设备", "扫码加入、查看成员或切换房间") { onNavigate("room") }
            SettingsDivider()
            Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                SwitchRow(
                    title = "图片同步",
                    subtitle = "收发剪贴板图片",
                    checked = images,
                    onChange = {
                        images = it
                        store.setImagesEnabled(it)
                    }
                )
            }
            SettingsDivider()
            NavRow("后台与权限", "无障碍、无障碍守护、电池优化与通知") { onNavigate("keepalive") }
            if (running) {
                SettingsDivider()
                NavRow("停止服务", "暂停此手机的剪贴板同步") { confirmStop = true }
            }
        }

        Text("更多与诊断", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        SettingsCard {
            NavRow("高级功能", "USB 文字增强、文件传输、单条上限与磁贴") { onNavigate("advanced") }
            SettingsDivider()
            NavRow("日志与故障", "查看运行日志和房间故障记录") { onNavigate("diagnostics") }
            SettingsDivider()
            val updateSubtitle = if (updateReport != null && updateReport.hasUpdate) {
                "发现新版本 ${updateReport.latestVersion.orEmpty()} · 点击查看更新公告"
            } else {
                "版本 " + BuildConfig.VERSION_NAME
            }
            NavRow("关于与更新", updateSubtitle) {
                if (updateReport != null && updateReport.hasUpdate) {
                    onOpenUpdateAnnouncement()
                } else {
                    onNavigate("about")
                }
            }
        }
    }
}

@Composable
private fun ReleaseNotesList(notes: List<String>, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        notes.forEachIndexed { index, line ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = (index + 1).toString(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 10.sp
                    )
                }
                Text(
                    text = line,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}

@Composable
private fun UpdateAnnouncementDialog(
    report: UpdateCheckReport,
    onDismiss: () -> Unit,
    onIgnore: () -> Unit
) {
    val context = LocalContext.current
    val dlState by UpdateDownloader.state.collectAsStateWithLifecycle()
    var needInstallPermission by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }

    val preferred = report.preferredInAppUpdate
    val rawLatest = report.latestVersion ?: "最新版本"
    val displayLatest = "v" + rawLatest.substringBefore('+').removePrefix("v")
    val notes = report.announcementNotes.ifEmpty {
        listOf("包含体验优化与问题修复，建议更新到最新版本。")
    }

    fun openExternal(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: android.content.ActivityNotFoundException) {
            statusMessage = "无法打开浏览器，请手动访问 $url"
        }
    }

    fun triggerInstall(apkFile: java.io.File) {
        when (val result = AppUpdates.launchInstaller(context, apkFile)) {
            InstallLaunchResult.Launched -> {
                needInstallPermission = false
                statusMessage = "安装包校验通过，已打开系统安装界面。"
            }
            InstallLaunchResult.NeedPermission -> {
                needInstallPermission = true
                statusMessage = "请先允许「剪贴桥」安装应用，授权后回来点「立即安装」即可。"
            }
            is InstallLaunchResult.Failed -> {
                statusMessage = "无法拉起安装：${result.reason}"
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("发现新版本", fontWeight = FontWeight.Bold)
                    RoomBadge(displayLatest, MaterialTheme.colorScheme.primary)
                }
                Text(
                    "v${BuildConfig.VERSION_NAME} → $displayLatest",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
                        .padding(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "本次更新",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        ReleaseNotesList(notes)
                    }
                }

                val currentProgress = dlState.progress
                if (dlState.isDownloading && currentProgress != null) {
                    val fraction = currentProgress.fraction
                    if (fraction != null) {
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                        val doneMb = String.format(Locale.US, "%.1f", currentProgress.downloadedBytes / (1024f * 1024f))
                        val totalMb = String.format(Locale.US, "%.1f", currentProgress.totalBytes / (1024f * 1024f))
                        Text(
                            "正在后台下载：${(fraction * 100).toInt()}%（$doneMb / $totalMb MB，切后台不中断）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        val doneMb = String.format(Locale.US, "%.1f", currentProgress.downloadedBytes / (1024f * 1024f))
                        Text(
                            "正在后台下载：已下载 $doneMb MB（切后台不中断）…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                val displayMsg = dlState.error ?: statusMessage
                displayMsg?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (dlState.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                }

                if (preferred != null) {
                    Button(
                        enabled = !dlState.isDownloading,
                        modifier = Modifier.fillMaxWidth().height(44.dp),
                        onClick = {
                            needInstallPermission = false
                            statusMessage = "已开始从${preferred.source.label}下载（切到后台也会继续）…"
                            UpdateDownloader.start(context, preferred) { file ->
                                triggerInstall(file)
                            }
                        }
                    ) {
                        Text(
                            if (dlState.isDownloading) "正在软件内下载…" else "软件内快速更新",
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                val readyApk = dlState.downloadedApk
                if (readyApk != null && readyApk.exists() && !dlState.isDownloading) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (needInstallPermission) {
                            OutlinedButton(
                                onClick = { AppUpdates.openUnknownSourcesSettings(context) },
                                modifier = Modifier.weight(1f).height(40.dp),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)
                            ) { Text("开启安装权限", maxLines = 1, softWrap = false) }
                        }
                        FilledTonalButton(
                            onClick = { triggerInstall(readyApk) },
                            modifier = Modifier.weight(1f).height(40.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp)
                        ) { Text("立即安装", maxLines = 1, softWrap = false) }
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { openExternal(report.hubUpdate?.pageUrl ?: AppUpdates.HUB_PAGE) },
                        modifier = Modifier.weight(1f).height(40.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp)
                    ) { Text("下载站", maxLines = 1, softWrap = false) }
                    OutlinedButton(
                        onClick = { openExternal(report.githubUpdate?.pageUrl ?: AppUpdates.GITHUB_RELEASES) },
                        modifier = Modifier.weight(1f).height(40.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp)
                    ) { Text("GitHub", maxLines = 1, softWrap = false) }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onIgnore) {
                Text("忽略此版本")
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("稍后再说")
            }
        }
    )
}

@Composable
private fun ButtonLabel(
    text: String,
    color: Color = Color.Unspecified,
    style: androidx.compose.ui.text.TextStyle = androidx.compose.material3.LocalTextStyle.current
) {
    Text(
        text = text,
        color = color,
        style = style,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun SyncHealthCard(
    report: SyncHealthReport,
    onRefresh: () -> Unit,
    onAction: (HealthAction) -> Unit
) {
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(false) }

    val scoreColor = when {
        report.estimatedRate >= 90 -> MaterialTheme.colorScheme.secondary
        report.estimatedRate >= 70 -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }

    SettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "${report.estimatedRate}%",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            color = scoreColor,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "预估同步率（最高 99%）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(bottom = 6.dp)
                        )
                    }
                    Text(
                        text = report.summary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Button(
                    enabled = !checking,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    onClick = {
                        checking = true
                        expanded = true
                        onRefresh()
                        scope.launch {
                            kotlinx.coroutines.delay(350)
                            checking = false
                        }
                    }
                ) {
                    ButtonLabel(if (checking) "检测中…" else "一键检测")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                val badge = when {
                    report.missingCount > 0 -> "发现 ${report.missingCount} 项缺失 · ${report.optionalCount} 项可优化"
                    report.optionalCount > 0 -> "核心权限已齐 · ${report.optionalCount} 项可进一步增强"
                    else -> "全部检测项已就绪"
                }
                Text(
                    text = badge,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                ButtonLabel(
                    text = if (expanded) "收起明细" else "查看明细",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            AnimatedVisibility(expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    report.items.forEach { item ->
                        val dotColor = when (item.level) {
                            HealthLevel.OK -> MaterialTheme.colorScheme.secondary
                            HealthLevel.OPTIONAL -> MaterialTheme.colorScheme.tertiary
                            HealthLevel.MISSING -> MaterialTheme.colorScheme.error
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    item.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (item.action != HealthAction.NONE && item.actionLabel.isNotBlank()) {
                                FilledTonalButton(
                                    onClick = { onAction(item.action) },
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                                ) {
                                    ButtonLabel(item.actionLabel, style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                ButtonLabel(
                                    "已就绪",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .heightIn(min = 64.dp)
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis
            )
        }
        Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageScaffold(
    title: String,
    onBack: () -> Unit,
    content: @Composable (Modifier) -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.Bold) },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                navigationIcon = {
                    TextButton(onClick = onBack) { Text("返回") }
                }
            )
        }
    ) { padding ->
        Box(
            Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            content(Modifier)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectionPage(store: ConfigStore, running: Boolean, onBack: () -> Unit) {
    val context = LocalContext.current
    val initial = remember { store.load() }
    var server by remember { mutableStateOf(initial.server) }
    var token by remember { mutableStateOf(initial.token) }
    var passphrase by remember { mutableStateOf(initial.passphrase) }
    var device by remember { mutableStateOf(initial.device) }
    var showPass by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf(listOf<String>()) }

    PageScaffold("连接设置", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = try {
                        cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()
                    } catch (t: Throwable) {
                        null
                    }
                    if (text.isNullOrBlank()) {
                        Toast.makeText(context, "剪贴板没有文本", Toast.LENGTH_SHORT).show()
                    } else {
                        val imported = ConfigParser.importFromText(text, store.load())
                        server = imported.server
                        token = imported.token
                        passphrase = imported.passphrase
                        device = imported.device
                        errors = emptyList()
                        Toast.makeText(context, "已从剪贴板导入", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("从剪贴板导入配置") }

            OutlinedTextField(
                value = server,
                onValueChange = { server = it },
                label = { Text("服务器地址") },
                placeholder = { Text("wss://clip.example.com/ws") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("房间令牌") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = passphrase,
                onValueChange = { passphrase = it },
                label = { Text("加密口令") },
                singleLine = true,
                visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showPass = !showPass }) {
                        Text(if (showPass) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = device,
                onValueChange = { device = it },
                label = { Text("设备名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            if (errors.isNotEmpty()) {
                Text(
                    errors.joinToString("\n"),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Button(
                onClick = {
                    val config = AppConfig(
                        ConfigParser.normalizeServer(server),
                        token.trim(),
                        passphrase,
                        device.trim()
                    )
                    val problems = ConfigParser.validate(config)
                    if (problems.isEmpty()) {
                        store.save(config)
                        errors = emptyList()
                        if (running) RelayService.reload(context)
                        Toast.makeText(context, "已保存", Toast.LENGTH_SHORT).show()
                    } else {
                        errors = problems
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("保存并重连") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdvancedSettingsPage(
    store: ConfigStore,
    managed: Boolean,
    files: Boolean,
    toggleFiles: (Boolean) -> Unit,
    onNavigate: (String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current as? MainActivity
    var maxBytes by remember { mutableStateOf(store.maxPayloadBytes()) }
    var bgPoll by remember { mutableStateOf(store.backgroundPollEnabled()) }
    var hidden by remember { mutableStateOf(store.hideInRecents) }
    val usbState by UsbSync.status.collectAsStateWithLifecycle()
    var confirmUsb by remember { mutableStateOf(false) }

    if (confirmUsb) {
        ConfirmAction(
            title = "开启 USB 文字增强？",
            message = "解锁后，新复制的文字会自动同步给当前房间，包括没有标记为敏感的私人内容。请只连接信任的电脑，在 Mac 剪贴桥设置中点击「激活手机增强」。重启后需重新激活，可随时在此关闭。",
            action = "允许并等待激活",
            onDismiss = { confirmUsb = false },
            onConfirm = { UsbSync.start(context) }
        )
    }

    PageScaffold("高级功能", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (Build.VERSION.SDK_INT >= 29) {
                        SwitchRow(
                            title = "USB 文字增强",
                            subtitle = usbState.ifBlank { "用 Mac 激活，捕获不弹提示的静默复制" },
                            checked = UsbSync.enabled,
                            onChange = { if (it) confirmUsb = true else UsbSync.stop(context) }
                        )
                        Text(
                            "以下情况需要重新用 Mac 激活：重启手机、更新或重装剪贴桥、手动关闭此开关、或系统终止辅助进程。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider()
                    }
                    SwitchRow(
                        title = "文件传输与报告共享",
                        subtitle = "按需发送原图、视频和文件，接收前需确认",
                        checked = files,
                        onChange = toggleFiles
                    )
                    if (files && managed) {
                        OutlinedButton(
                            onClick = { onNavigate("files") },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text("管理文件传输与保存位置") }
                    }
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("单条同步上限", fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 2).forEach { mb ->
                            FilterChip(
                                selected = maxBytes == mb * 1024 * 1024,
                                onClick = {
                                    maxBytes = mb * 1024 * 1024
                                    store.setMaxPayloadBytes(maxBytes)
                                },
                                label = { Text("$mb MiB") }
                            )
                        }
                    }
                    HorizontalDivider()
                    SwitchRow(
                        title = "后台 3 秒轮询",
                        subtitle = if (usbState.isNotBlank() && UsbSync.active) {
                            "USB 文字增强运行中，已暂停轮询"
                        } else {
                            "不建议开启，可能打断输入法"
                        },
                        checked = bgPoll,
                        onChange = {
                            bgPoll = it
                            store.setBackgroundPollEnabled(it)
                        }
                    )
                    HorizontalDivider()
                    SwitchRow(
                        title = "在最近任务中隐藏剪贴桥",
                        subtitle = "仅隐藏任务卡片，不影响后台同步",
                        checked = hidden,
                        onChange = {
                            hidden = it
                            store.hideInRecents = it
                            activity?.updateRecents(it)
                        }
                    )
                }
            }

            SettingsCard {
                NavRow("控制中心磁贴", "添加快捷开关，点按立即同步") { onNavigate("qs") }
                if (!managed) {
                    SettingsDivider()
                    NavRow("旧版连接设置", "手动填写服务器、令牌与加密口令") { onNavigate("connection") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DiagnosticsPage(
    store: ConfigStore,
    logs: List<String>,
    onBack: () -> Unit
) {
    var mode by rememberSaveable { mutableIntStateOf(0) }
    PageScaffold("日志与故障", onBack) { modifier ->
        Column(modifier.fillMaxSize()) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                listOf("故障日志", "运行日志").forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = mode == index,
                        onClick = { mode = index },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = 2)
                    ) { Text(label) }
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (mode == 0) {
                    FaultLogContent(store)
                } else {
                    RunLogsContent(logs)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KeepAlivePage(
    permissions: PermissionStatus,
    accessibilityBound: Boolean,
    accessibilityEnabled: Boolean,
    store: ConfigStore,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onCopy: (String) -> Unit
) {
    val context = LocalContext.current
    var notifyEnabled by remember { mutableStateOf(store.notifyEnabled()) }
    var pendingNotify by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(permissions.notifications, pendingNotify) {
        if (pendingNotify && permissions.notifications) {
            pendingNotify = false
            notifyEnabled = true
            store.setNotifyEnabled(true)
            if (RelayService.running.value) RelayService.applyNotificationMode(context)
        }
    }
    var bootEnabled by remember { mutableStateOf(store.bootEnabled()) }
    var showA11yHelp by remember { mutableStateOf(false) }
    var showMore by rememberSaveable { mutableStateOf(false) }

    PageScaffold("后台与权限", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("核心权限", style = MaterialTheme.typography.titleMedium)
                    PermissionRow(
                        title = "无障碍服务",
                        subtitle = when {
                            accessibilityBound -> "已绑定 · 自动识别复制与后台保活"
                            accessibilityEnabled -> "系统开关已开，服务尚未绑定"
                            else -> "未开启 · 点击前往系统设置启用剪贴桥"
                        },
                        checked = accessibilityEnabled,
                        onChange = { openAccessibilitySettings(context) }
                    )
                    HorizontalDivider()
                    PermissionRow(
                        title = "忽略电池优化",
                        subtitle = if (permissions.batteryIgnored) "已放行后台运行" else "未忽略，锁屏后可能被系统冻结",
                        checked = permissions.batteryIgnored,
                        onChange = { requestIgnoreBattery(context) }
                    )
                    HorizontalDivider()
                    SwitchRow(
                        title = "常驻通知",
                        subtitle = "关闭时在无障碍连上后自动隐藏通知",
                        checked = notifyEnabled && permissions.notifications,
                        onChange = {
                            pendingNotify = it && !Permissions.hasNotifications(context)
                            if (pendingNotify) openNotificationSettings(context)
                            else {
                                notifyEnabled = it
                                store.setNotifyEnabled(it)
                                if (RelayService.running.value) RelayService.applyNotificationMode(context)
                            }
                        }
                    )
                    SwitchRow(
                        title = "开机自启",
                        subtitle = "重启手机后自动恢复同步",
                        checked = bootEnabled,
                        onChange = {
                            bootEnabled = it
                            store.setBootEnabled(it)
                        }
                    )
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    GuardOptions(store, permissions.writeSecureSettings, accessibilityBound, onRefresh, onCopy)
                }
            }

            SettingsCard {
                NavRow(
                    if (showMore) "收起更多选项与排查" else "更多可选权限与排查",
                    "悬浮窗兜底、通知使用权与受限制设置说明"
                ) { showMore = !showMore }
            }

            AnimatedVisibility(showMore) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsCard {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            PermissionRow(
                                title = "悬浮窗权限（兜底）",
                                subtitle = if (!permissions.overlay && accessibilityBound) {
                                    "无障碍已接管读取，开启后可用于异常兜底"
                                } else {
                                    "允许在无障碍未就绪时后台读取剪贴板"
                                },
                                checked = permissions.overlay,
                                onChange = { openOverlaySettings(context) }
                            )
                            HorizontalDivider()
                            PermissionRow(
                                title = "通知使用权（可选）",
                                subtitle = "仅在需要辅助恢复后台服务时开启",
                                checked = permissions.notificationListener,
                                onChange = { openNotificationListenerSettings(context) }
                            )
                            HorizontalDivider()
                            TextButton(onClick = { showA11yHelp = !showA11yHelp }) {
                                Text(if (showA11yHelp) "收起受限制设置说明" else "无障碍开关点开又自己关掉？")
                            }
                            if (showA11yHelp) {
                                Text(
                                    "设置 → 应用 → 剪贴桥 → 右上角 ⋮ → 允许受限制的设置，再回来开启。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                OutlinedButton(
                                    onClick = { openAppDetails(context) },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("打开应用详情页") }
                            }
                        }
                    }
                    TextButton(onClick = onRefresh) { Text("刷新权限状态") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf(QsTileHelper.status(context)) }
    var lastResult by remember { mutableStateOf<String?>(null) }

    PageScaffold("控制中心磁贴", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "状态：" + QsTileHelper.statusLabel(status),
                        color = when (status) {
                            QsTileHelper.Status.ADDED -> MaterialTheme.colorScheme.secondary
                            QsTileHelper.Status.NOT_ADDED -> MaterialTheme.colorScheme.tertiary
                            QsTileHelper.Status.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontWeight = FontWeight.Medium
                    )
                    if (status != QsTileHelper.Status.ADDED) Button(
                        onClick = {
                            if (!QsTileHelper.canRequest(context)) {
                                Toast.makeText(
                                    context,
                                    "Android 13 以下请手动在控制中心编辑页添加",
                                    Toast.LENGTH_LONG
                                ).show()
                                return@Button
                            }
                            QsTileHelper.requestAdd(context) { result ->
                                lastResult = QsTileHelper.resultLabel(result)
                                keepAliveLog("[磁贴] requestAddTileService 结果=" + result)
                                status = QsTileHelper.status(context)
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("添加到控制中心") }
                    if (lastResult != null) {
                        Text(
                            "上次添加结果：" + lastResult,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { status = QsTileHelper.status(context) }) {
                        Text("刷新状态")
                    }
                }
            }
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("说明", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "点按立即同步，长按打开剪贴桥。也可以在控制中心的编辑页管理磁贴。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogsPage(logs: List<String>, onBack: () -> Unit) {
    PageScaffold("运行日志", onBack) { modifier ->
        RunLogsContent(logs = logs, modifier = modifier)
    }
}

@Composable
private fun RunLogsContent(logs: List<String>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    LaunchedEffect(logs.size, tick) {
        scroll.animateScrollTo(scroll.maxValue)
    }
    Column(
        modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            logs.size.toString() + "/200",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp))
                .padding(8.dp)
        ) {
            if (logs.isEmpty()) {
                Text("暂无日志", style = MaterialTheme.typography.bodySmall)
            } else {
                Column(Modifier.verticalScroll(scroll)) {
                    logs.forEach { line ->
                        Text(
                            line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    copyToClipboard(context, logs.joinToString("\n"))
                    tick++
                },
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            ) { ButtonLabel("复制全部") }
            OutlinedButton(
                onClick = { confirmClear = true },
                enabled = logs.isNotEmpty(),
                modifier = Modifier.weight(1f),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            ) { ButtonLabel("清空日志") }
        }
    }
    if (confirmClear) {
        ConfirmAction(
            title = "清空运行日志？",
            message = "当前这批诊断记录将被清除。",
            action = "清空日志",
            onDismiss = { confirmClear = false },
            onConfirm = LogBus::clear
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutPage(onNavigate: (String) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    val dlState by UpdateDownloader.state.collectAsStateWithLifecycle()
    val downloading = dlState.activeSource
    val progress = dlState.progress
    val downloadedApk = dlState.downloadedApk
    var needInstallPermission by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<UpdateCheckReport?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    fun openExternal(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: android.content.ActivityNotFoundException) {
            message = "无法打开浏览器，请手动访问 $url"
        }
    }

    fun triggerInstall(apkFile: java.io.File) {
        when (val result = AppUpdates.launchInstaller(context, apkFile)) {
            InstallLaunchResult.Launched -> {
                needInstallPermission = false
                message = "安装包校验通过，已打开系统安装界面。"
            }
            InstallLaunchResult.NeedPermission -> {
                needInstallPermission = true
                message = "请先允许「剪贴桥」安装应用，授权后回来点「立即安装」即可（无需重新下载）。"
            }
            is InstallLaunchResult.Failed -> {
                message = "安装调起失败：${result.reason}"
            }
        }
    }

    fun startInAppUpdate(update: SourceUpdate) {
        if (dlState.isDownloading) return
        if (update.apkUrl == null) {
            openExternal(update.url)
            return
        }
        needInstallPermission = false
        UpdateDownloader.clearError()
        message = "正在从${update.source.label}后台下载 ${update.version}（切后台不中断）…"
        UpdateDownloader.start(context, update) { file ->
            triggerInstall(file)
        }
    }

    PageScaffold("关于与更新", onBack) { modifier ->
        Column(
            modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("剪贴桥", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                    Text("剪贴板内容在设备上加密后才发往你配置的中转服务。")
                }
            }
            SettingsCard(Modifier.fillMaxWidth()) {
                NavRow(
                    "检查更新",
                    if (checking) "正在同时连接下载站与 GitHub…" else "同时检查下载站与 GitHub，支持软件内直接更新"
                ) {
                    if (!checking && downloading == null) {
                        checking = true
                        message = null
                        needInstallPermission = false
                        scope.launch {
                            try {
                                val next = AppUpdates.checkAll(
                                    currentVersion = BuildConfig.VERSION_NAME,
                                    currentBuild = BuildConfig.VERSION_CODE,
                                    channel = BuildConfig.UPDATE_CHANNEL,
                                )
                                report = next
                                message = next.summaryLine()
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                message = "暂时无法检查更新，请检查网络后重试。"
                            } finally {
                                checking = false
                            }
                        }
                    }
                }
                SettingsDivider()
                NavRow("在浏览器打开下载站", "apps.lioez.top 查看历史版本与校验值") {
                    openExternal(AppUpdates.HUB_PAGE)
                }
                SettingsDivider()
                NavRow("在 GitHub 查看", "在 GitHub Releases 查看发布说明和源码") {
                    openExternal(AppUpdates.GITHUB_RELEASES)
                }
                SettingsDivider()
                NavRow("更新日志", "按时间查看各版本更新内容") {
                    onNavigate("changelog")
                }
            }
            val currentReport = report
            if (currentReport != null && currentReport.hasUpdate) {
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("发现可用更新", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        val notes = currentReport.announcementNotes
                        if (notes.isNotEmpty()) {
                            ReleaseNotesList(notes)
                        }
                        val activeDownload = downloading
                        val currentProgress = progress
                        if (activeDownload != null && currentProgress != null) {
                            val fraction = currentProgress.fraction
                            if (fraction != null) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                val doneMb = String.format(Locale.US, "%.1f", currentProgress.downloadedBytes / (1024f * 1024f))
                                val totalMb = String.format(Locale.US, "%.1f", currentProgress.totalBytes / (1024f * 1024f))
                                Text(
                                    "正在从${activeDownload.label}下载：${(fraction * 100).toInt()}%（$doneMb / $totalMb MB）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            } else {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                val doneMb = String.format(Locale.US, "%.1f", currentProgress.downloadedBytes / (1024f * 1024f))
                                Text(
                                    "正在从${activeDownload.label}下载：已下载 $doneMb MB…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val hubUpdate = currentReport.hubUpdate
                            val githubUpdate = currentReport.githubUpdate
                            if (hubUpdate != null) {
                                Button(
                                    enabled = downloading == null,
                                    onClick = { startInAppUpdate(hubUpdate) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    ButtonLabel(if (downloading == UpdateSource.HUB) "下载中…" else "下载站更新")
                                }
                            }
                            if (githubUpdate != null) {
                                OutlinedButton(
                                    enabled = downloading == null,
                                    onClick = { startInAppUpdate(githubUpdate) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    ButtonLabel(if (downloading == UpdateSource.GITHUB) "下载中…" else "GitHub 更新")
                                }
                            }
                        }
                        val readyApk = downloadedApk
                        if (readyApk != null && readyApk.exists() && downloading == null) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (needInstallPermission) {
                                    OutlinedButton(
                                        onClick = { AppUpdates.openUnknownSourcesSettings(context) },
                                        modifier = Modifier.weight(1f),
                                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                    ) { ButtonLabel("开启安装权限") }
                                }
                                FilledTonalButton(
                                    onClick = { triggerInstall(readyApk) },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                ) { ButtonLabel("立即安装") }
                            }
                        }
                    }
                }
            }
            (dlState.error ?: message)?.let {
                Text(
                    it,
                    Modifier.padding(horizontal = 12.dp),
                    color = if (dlState.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChangelogPage(onBack: () -> Unit) {
    var changelog by remember { mutableStateOf(AppUpdates.builtinChangelog) }
    LaunchedEffect(Unit) {
        changelog = AppUpdates.fetchChangelog()
    }
    PageScaffold("更新日志", onBack) { modifier ->
        Column(
            modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard(Modifier.fillMaxWidth()) {
                Column {
                    changelog.forEachIndexed { index, entry ->
                        if (index > 0) SettingsDivider()
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        entry.version,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (index == 0) {
                                        RoomBadge("最新", MaterialTheme.colorScheme.primary)
                                    }
                                }
                                Text(
                                    entry.date,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            ReleaseNotesList(entry.notes)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmAction(
    title: String,
    message: String,
    action: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onConfirm()
            }) { Text(action, color = MaterialTheme.colorScheme.error) }
        }
    )
}

@Composable
internal fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun PermissionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 17.sp)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        TextButton(onClick = { onChange(!checked) }) {
            Text(if (checked) "已授权 ›" else "去设置 ›")
        }
    }
}

private fun statusLabel(status: ConnStatus): String = when (status) {
    ConnStatus.STOPPED -> "已停止"
    ConnStatus.CONNECTING -> "连接中"
    ConnStatus.CONNECTED -> "已连接"
    ConnStatus.RECONNECTING -> "重连中"
}

@Composable
private fun statusColor(status: ConnStatus): Color = when (status) {
    ConnStatus.CONNECTED -> MaterialTheme.colorScheme.secondary
    ConnStatus.CONNECTING, ConnStatus.RECONNECTING -> MaterialTheme.colorScheme.tertiary
    ConnStatus.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
}

private fun orDash(value: String): String = if (value.isBlank()) "—" else value

private fun lastSyncText(last: SyncEvent?): String {
    if (last == null) return "暂无同步记录"
    val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
    return "最近同步：" + formatter.format(Date(last.at)) + " " + last.direction
}

private fun copyToClipboard(context: Context, text: String, suppressRelay: Boolean = false) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    manager.setPrimaryClip(ClipData.newPlainText("cliprelay", text))
    if (suppressRelay) {
        ClipboardIO.markSuppressed(ClipboardIO.hashText(text))
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    } else if (RelayService.running.value) {
        ClipboardWatcher.forceSync("manual")
        Toast.makeText(context, "已复制并同步", Toast.LENGTH_SHORT).show()
    } else {
        Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
    }
}

private fun openAppDetails(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开应用详情页", Toast.LENGTH_SHORT).show()
    }
}

private fun openNotificationSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        openAppDetails(context)
    }
}

private fun openNotificationListenerSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开通知使用权设置", Toast.LENGTH_SHORT).show()
    }
}

private fun openAccessibilitySettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开无障碍设置", Toast.LENGTH_SHORT).show()
    }
}

private fun openOverlaySettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        Toast.makeText(context, "无法打开悬浮窗设置", Toast.LENGTH_SHORT).show()
    }
}

private fun requestIgnoreBattery(context: Context) {
    try {
        context.startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (t: Throwable) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t2: Throwable) {
            Toast.makeText(context, "无法打开电池优化设置", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
private fun RoomPage(
    store: ConfigStore,
    onStart: () -> Unit,
    onBack: () -> Unit,
    startInvite: Boolean = false,
    startScanning: Boolean = false,
    startCreating: Boolean = false,
    onJoined: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var config by remember { mutableStateOf(store.load()) }
    var info by remember { mutableStateOf<JSONObject?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var invitation by remember { mutableStateOf<String?>(null) }
    var candidate by remember { mutableStateOf<ManagedRooms.Invitation?>(null) }
    var showingCreate by rememberSaveable { mutableStateOf(startCreating) }
    var revoked by remember { mutableStateOf(false) }
    var confirmDissolve by remember { mutableStateOf(false) }
    var confirmRemoval by remember { mutableStateOf<Pair<String, String>?>(null) }
    var server by remember { mutableStateOf(config.server.replace("wss://", "https://").substringBefore("/v2/ws").removeSuffix("/ws")) }
    var roomName by remember { mutableStateOf("") }
    var device by remember { mutableStateOf(config.device) }
    // Retain the generated material for a retry after a lost response.
    var pendingCreate by remember { mutableStateOf<AppConfig?>(null) }

    suspend fun refresh(active: AppConfig) {
        if (active.managedRoomId == null) return
        try {
            info = ManagedRooms.request(ManagedRooms.endpoint(active), "info", active.token)
            revoked = false
        } catch (e: ManagedRooms.Rejected) {
            if (e.status != 401) throw e
            info = null
            revoked = true
            message = "此设备已不在房间内。请让管理员发出新邀请。"
            if (RelayService.running.value) RelayService.stop(context)
        }
    }

    fun runRoomAction(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: ManagedRooms.Rejected) {
                FaultJournal.record("room_request_failed", e.status)
                message = when (e.status) {
                    401 -> "房间成员身份已失效。"
                    422 -> "中转服务尚不支持此操作，请联系管理员更新服务。"
                    403 -> "只有管理员可以执行这个操作。"
                    409 -> "邀请不可用。请让管理员生成新邀请。"
                    503 -> "服务器未启用房间管理，或房间已满。"
                    else -> "房间操作未完成，请检查输入后重试。"
                }
            } catch (_: Exception) {
                message = "房间操作未完成，请检查服务器和网络后重试。"
            } finally {
                busy = false
            }
        }
    }

    fun activate(next: AppConfig) {
        store.save(next)
        config = next
        info = null
        invitation = null
        revoked = false
        if (RelayService.running.value) RelayService.reload(context) else onStart()
        KeepAlive.scheduleRestart(context, 330000)
    }

    val scanner = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (store.lastEnabled) KeepAlive.scheduleRestart(context, 330000)
        val scanned = result.data?.getStringExtra(QrScannerActivity.EXTRA_QR_TEXT)
        if (!scanned.isNullOrBlank()) {
            candidate = runCatching { ManagedRooms.decode(scanned) }.getOrNull()
            if (candidate == null) message = "这不是有效的剪贴桥邀请二维码。"
        }
    }

    val activity = LocalActivity.current
    val cameraPrefs = remember(context) {
        context.getSharedPreferences("room_scanner", Context.MODE_PRIVATE)
    }
    var showCameraHelp by rememberSaveable { mutableStateOf(false) }
    var cameraNeedsSettings by rememberSaveable { mutableStateOf(false) }

    fun hasCameraPermission() = PermissionChecker.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PermissionChecker.PERMISSION_GRANTED

    fun launchScanner() {
        scanner.launch(Intent(context, QrScannerActivity::class.java))
    }

    val requestCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && hasCameraPermission()) {
            message = null
            launchScanner()
        } else {
            FaultJournal.record("camera_permission_denied")
            message = "相机权限未开启。再次点击「扫码加入」可授权或前往系统设置。"
        }
    }

    fun scanInvite() {
        if (hasCameraPermission()) {
            launchScanner()
        } else {
            val mayRequestAgain = activity?.let {
                ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.CAMERA)
            } == true
            cameraNeedsSettings = cameraPrefs.getBoolean("requested", false) && !mayRequestAgain
            showCameraHelp = true
        }
    }

    var scanPending by rememberSaveable { mutableStateOf(startScanning) }
    LaunchedEffect(Unit) {
        if (scanPending) {
            scanPending = false
            scanInvite()
        }
    }

    if (showCameraHelp) {
        AlertDialog(
            onDismissRequest = { showCameraHelp = false },
            title = { Text("扫码需要相机权限") },
            text = { Text(
                if (cameraNeedsSettings) "请在系统的应用权限中允许剪贴桥使用相机，再回来扫码。"
                else "允许剪贴桥在使用时访问相机，即可扫描房间邀请二维码。日常剪贴板同步无需相机。"
            ) },
            dismissButton = { TextButton(onClick = { showCameraHelp = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    showCameraHelp = false
                    if (cameraNeedsSettings) {
                        openAppDetails(context)
                    } else {
                        cameraPrefs.edit().putBoolean("requested", true).apply()
                        requestCamera.launch(Manifest.permission.CAMERA)
                    }
                }) { Text(if (cameraNeedsSettings) "去设置" else "授权相机") }
            }
        )
    }



    suspend fun generateInvite() {
        val base = ManagedRooms.endpoint(config)
        val result = ManagedRooms.request(base, "invite", config.token)
        invitation = ManagedRooms.encode(ManagedRooms.Invitation(
            base, checkNotNull(config.managedRoomId), result.getString("code"), config.passphrase
        ))
    }

    var invitePending by rememberSaveable { mutableStateOf(startInvite) }
    var silentRefreshing by remember { mutableStateOf(false) }

    LaunchedEffect(config, revoked) {
        while (config.managedRoomId != null && !revoked) {
            if (!busy && !silentRefreshing && !confirmDissolve && confirmRemoval == null && invitation == null) {
                silentRefreshing = true
                try {
                    val requested = invitePending
                    invitePending = false
                    refresh(config)
                    if (requested && !revoked) {
                        if (isAdmin(checkNotNull(info))) generateInvite()
                        else message = "请让房间管理员生成邀请二维码。"
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (info == null) message = "暂时无法读取房间信息，请检查网络。"
                } finally {
                    silentRefreshing = false
                }
            }
            kotlinx.coroutines.delay(5000)
        }
    }

    PageScaffold("房间与设备", onBack) { modifier ->
        Column(
            modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            message?.let {
                SettingsCard(Modifier.fillMaxWidth()) {
                    Text(
                        it,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            val current = info
            if (current != null) {
                val members = current.getJSONArray("members")
                val self = current.getString("self")
                val rows = (0 until members.length()).map(members::getJSONObject)
                val onlineCount = rows.count { it.optBoolean("online") }
                val admin = isAdmin(current)
                val hostLabel = runCatching { Uri.parse(config.server).host }.getOrNull().orEmpty().ifBlank { config.server }

                // 1. 房间概览卡片
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    current.getString("name"),
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    listOfNotNull(
                                        hostLabel.takeIf { it.isNotBlank() },
                                        if (admin) "管理员" else "成员"
                                    ).joinToString(" · "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Text(
                                    "$onlineCount/${rows.size} 在线",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                        if (admin) {
                            Button(
                                enabled = !busy,
                                onClick = { runRoomAction { generateInvite() } },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("生成邀请二维码")
                            }
                        }
                    }
                }

                // 2. 房间设备列表卡片
                val memberIps = rows.mapNotNull { it.optString("ip", "").trim().takeIf(String::isNotEmpty) }.distinct()
                var ipLocations by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
                LaunchedEffect(memberIps) {
                    if (memberIps.isEmpty()) return@LaunchedEffect
                    val resolved = withContext(Dispatchers.IO) {
                        memberIps.associateWith { IpGeoCache.resolve(it) }.filterValues { it.isNotEmpty() }
                    }
                    if (resolved.isNotEmpty()) {
                        ipLocations = ipLocations + resolved
                    }
                }
                val joinedFormatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

                Text(
                    "房间设备（${rows.size}）",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column {
                        rows.forEachIndexed { index, member ->
                            if (index > 0) SettingsDivider()
                            val id = member.getString("id")
                            val isSelf = id == self
                            val isMemberAdmin = member.optBoolean("admin")
                            val isOnline = member.optBoolean("online")
                            val joinedAt = member.optLong("joined_at", 0L)
                            val ip = member.optString("ip", "").trim()
                            val location = ipLocations[ip].orEmpty()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isOnline) MaterialTheme.colorScheme.secondary
                                            else MaterialTheme.colorScheme.outlineVariant
                                        )
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            member.getString("device"),
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium
                                        )
                                        if (isSelf) {
                                            RoomBadge("本机", MaterialTheme.colorScheme.primary)
                                        }
                                        if (isMemberAdmin) {
                                            RoomBadge("管理员", MaterialTheme.colorScheme.tertiary)
                                        }
                                    }
                                    Text(
                                        if (isOnline) "在线 · 同步就绪" else "离线",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isOnline) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    if (joinedAt > 0L) {
                                        Text(
                                            "加入时间：${joinedFormatter.format(Date(joinedAt))}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    if (ip.isNotEmpty()) {
                                        val ipText = if (location.isNotEmpty()) "$ip（$location）" else ip
                                        Text(
                                            "IP：$ipText",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                if (admin && !isSelf) {
                                    TextButton(
                                        enabled = !busy,
                                        onClick = { confirmRemoval = id to member.getString("device") }
                                    ) {
                                        Text("移除", color = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. 房间管理操作卡片
                Text(
                    "房间管理",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            "管理员可解散房间，解散后所有设备会断开同步。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (rows.size == 1) {
                            Text(
                                "当前仅剩本机，连续离线 30 天后房间会自动清理。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                enabled = !busy,
                                onClick = { confirmRemoval = self to "" },
                                modifier = Modifier.weight(1f),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) { ButtonLabel("退出房间") }
                            if (admin) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { confirmDissolve = true },
                                    modifier = Modifier.weight(1f),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    ButtonLabel("解散房间", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            } else if ((config.managedRoomId == null || revoked) && !(startCreating && showingCreate)) {
                SettingsCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("加入或创建房间", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            "加入同一个房间的手机和电脑会自动同步剪贴板。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = { scanInvite() }, modifier = Modifier.fillMaxWidth()) { Text("扫码加入房间") }
                        OutlinedButton(onClick = { showingCreate = !showingCreate }, modifier = Modifier.fillMaxWidth()) { Text("创建新房间") }
                        if (revoked) TextButton(onClick = {
                            val standalone = AppConfig(device = config.device)
                            store.save(standalone)
                            config = standalone
                            revoked = false
                            message = null
                        }) { Text("清除失效配对") }
                    }
                }
            }
            if (showingCreate) {
                SettingsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("请向架设剪贴桥中转服务器的人索取 HTTPS 地址。如果电脑上已创建房间，直接扫码加入即可。")
                        OutlinedTextField(server, { server = it; pendingCreate = null }, label = { Text("HTTPS 服务器地址") }, singleLine = true)
                        OutlinedTextField(roomName, { roomName = it; pendingCreate = null }, label = { Text("房间名称") }, singleLine = true)
                        OutlinedTextField(device, { device = it; pendingCreate = null }, label = { Text("设备名称") }, singleLine = true)
                        Text("创建成功后，这台设备会切换到新房间。")
                        Button(enabled = !busy && server.isNotBlank() && roomName.isNotBlank() && device.isNotBlank(), onClick = {
                            runRoomAction {
                                val base = ManagedRooms.origin(server)
                                val next = pendingCreate ?: ManagedRooms.config(base,
                                    ManagedRooms.randomHex(16), ManagedRooms.randomHex(16),
                                    ManagedRooms.randomHex(32), ManagedRooms.randomHex(32), device.trim()
                                ).also { pendingCreate = it }
                                val parts = next.token.split('.')
                                ManagedRooms.request(base, "create", fields = JSONObject()
                                    .put("room", parts[1]).put("member", parts[2]).put("secret", parts[3])
                                    .put("name", roomName.trim()).put("device", next.device))
                                showingCreate = false
                                pendingCreate = null
                                activate(next)
                            }
                        }) { Text("创建并加入") }
                    }
                }
            }
            if ((busy || silentRefreshing) && current == null) Text("正在查询房间…")
        }
    }

    candidate?.let { invite ->
        var joinDevice by remember(invite) { mutableStateOf(config.device) }
        AlertDialog(
            onDismissRequest = { candidate = null },
            title = { Text("加入房间？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("中转服务器：${invite.server}。加入后会切换本机的同步房间。")
                    OutlinedTextField(
                        value = joinDevice,
                        onValueChange = { joinDevice = it },
                        label = { Text("设备名称") },
                        placeholder = { Text("例如：我的手机") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { candidate = null }) { Text("取消") }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && joinDevice.trim().isNotEmpty(),
                    onClick = {
                        val displayName = joinDevice.trim()
                        candidate = null
                        runRoomAction {
                            if (config.managedRoomId == invite.room && ManagedRooms.endpoint(config) == invite.server && !revoked) {
                                message = "此设备已在房间内。"
                                return@runRoomAction
                            }
                            if (config.managedRoomId != null && !revoked) {
                                message = "请先退出当前房间，再扫描新房间的邀请。"
                                return@runRoomAction
                            }
                            val (member, secret) = ManagedRooms.registration(ManagedRooms.installationSecret(context), invite)
                            ManagedRooms.request(invite.server, "join", fields = JSONObject()
                                .put("room", invite.room).put("member", member).put("secret", secret)
                                .put("code", invite.code).put("device", displayName))
                            activate(ManagedRooms.config(invite.server, invite.room, member, secret, invite.key, displayName))
                            onJoined?.invoke()
                        }
                    }
                ) { Text("加入") }
            }
        )
    }
    suspend fun depart(op: String) {
        ManagedRooms.request(ManagedRooms.endpoint(config), op, config.token)
        RelayService.stop(context)
        config = AppConfig(device = config.device)
        store.save(config)
        info = null
        invitation = null
        onBack()
    }
    if (confirmDissolve) {
        val room = info
        if (room != null && isAdmin(room)) {
            ConfirmAction("解散「${room.getString("name")}」？",
                "全部 ${room.getJSONArray("members").length()} 台设备将断开，邀请和房间缓存失效。此操作无法撤销。",
                "确认解散", onDismiss = { confirmDissolve = false }, onConfirm = {
                    confirmDissolve = false
                    runRoomAction { depart("dissolve") }
                })
        }
    }
    confirmRemoval?.let { (id, name) ->
        val leaving = name.isEmpty()
        ConfirmAction(if (leaving) "退出房间？" else "移除 $name？",
            if (leaving) when {
                info?.getJSONArray("members")?.length() == 1 -> "本机是最后一台设备，退出会删除房间。"
                info?.let(::isAdmin) == true -> "本机退出后，最早加入的其他设备将接任管理员。重新加入需要新邀请。"
                else -> "仅本机退出，重新加入需要管理员发出新邀请。"
            } else "此设备将断开，重新加入需要新邀请。",
            if (leaving) "退出" else "移除",
            onDismiss = { confirmRemoval = null }, onConfirm = {
                runRoomAction {
                    val base = ManagedRooms.endpoint(config)
                    if (leaving) {
                        depart("leave")
                    } else {
                        ManagedRooms.request(base, "kick", config.token, JSONObject().put("member", id))
                        refresh(config)
                    }
                }
            })
    }
    invitation?.let { text ->
        val code = remember(text) {
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 512, 512)
            val pixels = IntArray(512 * 512) { if (matrix[it % 512, it / 512]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
            Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888).asImageBitmap()
        }
        AlertDialog(onDismissRequest = { invitation = null }, title = { Text("扫码加入房间") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Image(code, contentDescription = "房间邀请二维码", modifier = Modifier.fillMaxWidth())
                    Text("仅可使用一次，十分钟后失效。请只分享给要加入的人。")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    context.startActivity(Intent.createChooser(send, "分享房间邀请"))
                }) { Text("分享邀请") }
            },
            confirmButton = { TextButton(onClick = { invitation = null }) { Text("关闭") } })
    }
}


private object IpGeoCache {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
        .build()

    fun resolve(ip: String): String {
        val clean = ip.trim()
        if (clean.isEmpty()) return ""
        cache[clean]?.let { return it }
        if (isPrivateOrLocal(clean)) {
            cache[clean] = "局域网"
            return "局域网"
        }
        val location = runCatching {
            val req = okhttp3.Request.Builder()
                .url("https://ipwho.is/${java.net.URLEncoder.encode(clean, "UTF-8")}?lang=zh-CN")
                .header("Accept", "application/json")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val json = JSONObject(resp.body?.string().orEmpty())
                if (!json.optBoolean("success", false)) return@use ""
                listOf(
                    json.optString("country", "").trim(),
                    json.optString("region", "").trim(),
                    json.optString("city", "").trim()
                ).filter { it.isNotEmpty() }.distinct().joinToString(" ")
            }
        }.getOrDefault("")
        if (location.isNotEmpty()) {
            cache[clean] = location
        }
        return location
    }

    private fun isPrivateOrLocal(ip: String): Boolean {
        val lower = ip.lowercase()
        if (lower == "::1" || lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) return true
        val parts = lower.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
    }
}

@Composable
private fun RoomBadge(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun FaultLogPage(store: ConfigStore, onBack: () -> Unit) {
    PageScaffold("故障日志", onBack) { modifier ->
        FaultLogContent(store = store, modifier = modifier)
    }
}

@Composable
private fun FaultLogContent(store: ConfigStore, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var room by rememberSaveable { mutableStateOf(false) }
    var refreshed by remember { mutableIntStateOf(0) }
    var lines by remember { mutableStateOf(emptyList<String>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) {
            val records = lines.joinToString("\n", postfix = "\n")
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        checkNotNull(context.contentResolver.openOutputStream(uri)).use {
                            it.write(records.encodeToByteArray())
                        }
                    }.isSuccess
                }
                message = if (saved) "故障日志已导出。" else "无法保存故障日志。"
            }
        }
    }

    LaunchedEffect(room, refreshed) {
        busy = true
        message = null
        lines = emptyList()
        try {
            val remote = room
            lines = withContext(Dispatchers.IO) {
                val config = store.load()
                val catalog = context.assets.open("faults-zh.json").bufferedReader().use { JSONObject(it.readText()) }
                val rows = if (remote) FaultJournal.roomLines(config)
                    else FaultJournal.localLines().takeLast(100).reversed()
                val localName = if (remote) null else config.device
                rows.map { FaultJournal.describe(JSONObject(it), catalog, localName).toString() }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            message = "无法读取房间故障日志。请检查连接和中转版本。"
        } finally {
            busy = false
        }
    }
    Column(modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = !room, onClick = { room = false }, label = { Text("本机") })
            FilterChip(selected = room, onClick = { room = true }, label = { Text("当前房间") })
        }
        Text("房间成员可查看设备名和故障码。导出文件也包含显示的设备名。", style = MaterialTheme.typography.bodySmall)
        if (busy) Text("正在读取…")
        message?.let { Text(it) }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!busy && message == null && lines.isEmpty()) Text("暂无故障")
            val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
            for (line in lines) {
                val event = JSONObject(line)
                val time = formatter.format(Date(event.optLong("time_ms")))
                val source = event.getString("device_label")
                val status = event.optInt("http_status", 0)
                SettingsCard {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(event.getString("summary"), style = MaterialTheme.typography.titleMedium)
                        Text("$source · $time", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                        Text(event.getString("advice"), style = MaterialTheme.typography.bodyMedium)
                        val http = if (status > 0) " · HTTP $status" else ""
                        Text("${event.optString("fault")}$http · v${event.optString("version")}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { refreshed++ }, enabled = !busy) { Text("刷新") }
            Button(onClick = { export.launch("cliprelay-faults.jsonl") }, enabled = lines.isNotEmpty()) {
                Text("导出故障日志")
            }
        }
    }
}
