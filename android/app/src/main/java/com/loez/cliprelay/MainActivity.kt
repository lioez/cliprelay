package com.loez.cliprelay

import android.Manifest
import android.app.ActivityManager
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Shapes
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
        excludeFromRecents()
        setContent {
            ClipRelayTheme { ClipRelayRoot() }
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
        excludeFromRecents()
        val store = ConfigStore(this)
        if (store.lastEnabled && !RelayService.running.value) {
            RelayService.start(this)
        }
    }

    override fun onPause() {
        AppVisibility.foreground = false
        super.onPause()
    }

    private fun excludeFromRecents() {
        try {
            val manager = getSystemService(ActivityManager::class.java)
            manager.appTasks.forEach { it.setExcludeFromRecents(true) }
        } catch (t: Throwable) {
            LogBus.log("设置 excludeFromRecents 失败：" + t.javaClass.simpleName)
        }
    }
}

@Composable
private fun ClipRelayTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) {
        darkColorScheme(
            primary = Color(0xFF8DB8FF), onPrimary = Color(0xFF082A5F),
            primaryContainer = Color(0xFF233B60), onPrimaryContainer = Color(0xFFD5E5FF),
            background = Color(0xFF101113), surface = Color(0xFF1D1E21),
            surfaceVariant = Color(0xFF27292E), outlineVariant = Color(0xFF35373C),
            secondary = Color(0xFF8DDBAE)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF0066D9), onPrimary = Color.White,
            primaryContainer = Color(0xFFE4EFFF), onPrimaryContainer = Color(0xFF004895),
            background = Color(0xFFF5F5F7), surface = Color.White,
            surfaceVariant = Color(0xFFEEEEF2), outlineVariant = Color(0xFFEAEAF0),
            secondary = Color(0xFF13743C)
        )
    }
    val shapes = Shapes(
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(20.dp),
        large = RoundedCornerShape(28.dp)
    )
    MaterialTheme(colorScheme = colors, shapes = shapes, content = content)
}

@Composable
private fun SettingsCard(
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
private fun ClipRelayRoot() {
    val context = LocalContext.current
    val store = remember { ConfigStore(context) }
    val state by RelayState.state.collectAsStateWithLifecycle()
    val logs by LogBus.flow.collectAsStateWithLifecycle()
    val running by RelayService.running.collectAsStateWithLifecycle()
    val a11yTick by RelayA11yService.ticks.collectAsStateWithLifecycle()

    var page by rememberSaveable { mutableStateOf("home") }
    var tab by rememberSaveable { mutableStateOf("控制") }
    var permTick by remember { mutableIntStateOf(0) }
    var permissions by remember { mutableStateOf(quickPermissions(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) permTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(permTick, running, a11yTick) {
        permissions = withContext(Dispatchers.IO) { Permissions.status(context) }
    }
    LaunchedEffect(Unit) {
        LogAccessWizard.refresh(context, probe = false)
    }
    BackHandler(enabled = page == "home" && tab != "控制") { tab = "控制" }
    BackHandler(enabled = page != "home") { page = "home" }

    when (page) {
        "connection" -> ConnectionPage(store, running, onBack = { page = "home" })
        "sync" -> SyncSettingsPage(store, onBack = { page = "home" })
        "keepalive" -> KeepAlivePage(
            permissions = permissions,
            accessibilityBound = remember(a11yTick, permTick) { RelayA11yService.connected },
            accessibilityEnabled = remember(a11yTick, permTick) {
                AccessibilityHealer.isEnabledInSettings(context)
            },
            store = store,
            onBack = { page = "home" },
            onRefresh = { permTick++ },
            onCopy = { copyToClipboard(context, it) }
        )
        "qs" -> QuickSettingsPage(onBack = { page = "home" })
        "logs" -> LogsPage(logs, onBack = { page = "home" })
        "about" -> AboutPage(onBack = { page = "home" })
        else -> HomePage(
            tab = tab,
            onTab = { tab = it },
            state = state,
            running = running,
            configured = store.load().ready(),
            onSync = { ClipboardWatcher.forceSync("manual") },
            onStart = { RelayService.start(context) },
            onStop = { RelayService.stop(context) },
            onNavigate = { page = it }
        )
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
    tab: String,
    onTab: (String) -> Unit,
    state: UiState,
    running: Boolean,
    configured: Boolean,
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
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                for ((label, icon) in listOf(
                    "控制" to R.drawable.ic_controls,
                    "记录" to R.drawable.ic_history,
                    "设置" to R.drawable.ic_settings
                )) {
                    NavigationBarItem(
                        selected = tab == label,
                        colors = NavigationBarItemDefaults.colors(indicatorColor = MaterialTheme.colorScheme.primaryContainer),
                        onClick = { onTab(label) },
                        icon = { Icon(painterResource(icon), contentDescription = null) },
                        label = { Text(label) }
                    )
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(androidx.compose.runtime.key(tab) { rememberScrollState() })
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (tab) {
                "控制" -> {
                    StatusCard(state, running, configured, onSync, onStart, onStop) { onNavigate("connection") }
                    SettingsCard {
                        NavRow("后台权限", "管理自动同步所需的系统权限") { onNavigate("keepalive") }
                        SettingsDivider()
                        NavRow("控制中心磁贴", "添加后可从控制中心立即同步") { onNavigate("qs") }
                    }
                }
                "记录" -> {
                    RecentSyncCard(state.recent)
                    NavRow("运行日志", "查看连接、权限与服务事件") { onNavigate("logs") }
                }
                "设置" -> SettingsGroup(onNavigate, state)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun StatusCard(
    state: UiState,
    running: Boolean,
    configured: Boolean,
    onSync: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onConfigure: () -> Unit
) {
    SettingsCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = when {
                !configured -> "连接你的设备"
                !running -> "同步已停止"
                state.paused -> "同步已暂停"
                else -> statusLabel(state.status)
            }
            Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(
                if (!configured) "填写与你的电脑相同的连接信息，即可开始同步剪贴板。"
                else lastSyncText(state.lastSync),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            when {
                !configured -> Button(onClick = onConfigure, modifier = Modifier.fillMaxWidth()) { Text("设置连接") }
                !running -> Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) { Text("启动服务") }
                else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onSync,
                        enabled = state.status == ConnStatus.CONNECTED && !state.paused,
                        modifier = Modifier.weight(1f)
                    ) { Text("立即同步") }
                    OutlinedButton(onClick = onStop) { Text("停止服务") }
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
                Text("暂无同步记录", style = MaterialTheme.typography.bodySmall)
            } else {
                val formatter = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
                recent.forEach { event ->
                    val type = if (event.preview.startsWith("图片")) "图片" else "文本"
                    Text(
                        formatter.format(Date(event.at)) + "  " + event.direction +
                            " · " + type + " · " + event.preview,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsGroup(
    onNavigate: (String) -> Unit,
    state: UiState
) {
    SettingsCard {
        Column {
            NavRow("连接设置", state.server.ifBlank { "服务地址、token、口令、设备名" }) { onNavigate("connection") }
            SettingsDivider()
            NavRow("同步设置", "图片同步、单条上限、后台轮询") { onNavigate("sync") }
            SettingsDivider()
            NavRow("后台权限", "权限、常驻通知与开机启动") { onNavigate("keepalive") }
            SettingsDivider()
            NavRow("控制中心磁贴", "添加到控制中心，点一下立即同步") { onNavigate("qs") }
            SettingsDivider()
            NavRow("运行日志", "排查连接与同步问题") { onNavigate("logs") }
            SettingsDivider()
            NavRow("关于", "版本 " + BuildConfig.VERSION_NAME) { onNavigate("about") }
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        Text("›", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageScaffold(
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
private fun SyncSettingsPage(store: ConfigStore, onBack: () -> Unit) {
    var images by remember { mutableStateOf(store.imagesEnabled()) }
    var maxBytes by remember { mutableStateOf(store.maxPayloadBytes()) }
    var bgPoll by remember { mutableStateOf(store.backgroundPollEnabled()) }

    PageScaffold("同步设置", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SwitchRow(
                        title = "图片同步",
                        subtitle = "关闭后不再发送/接收图片",
                        checked = images,
                        onChange = {
                            images = it
                            store.setImagesEnabled(it)
                        }
                    )
                    HorizontalDivider()
                    Text("单条上限", fontWeight = FontWeight.Medium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 2).forEach { mb ->
                            FilterChip(
                                selected = maxBytes == mb * 1024 * 1024,
                                onClick = {
                                    maxBytes = mb * 1024 * 1024
                                    store.setMaxPayloadBytes(maxBytes)
                                },
                                label = { Text(mb.toString() + " MiB") }
                            )
                        }
                    }
                    Text(
                        "超过上限的文本/图片会被跳过并记日志。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    SwitchRow(
                        title = "后台剪贴板轮询",
                        subtitle = "打开后会每 3 秒抢焦点，可能影响输入法",
                        checked = bgPoll,
                        onChange = {
                            bgPoll = it
                            store.setBackgroundPollEnabled(it)
                        }
                    )
                    Text(
                        "当前触发方式：复制/剪切点击后抢读一次",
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
    var bootEnabled by remember { mutableStateOf(store.bootEnabled()) }
    var showA11yHelp by remember { mutableStateOf(false) }
    var showHealerHelp by remember { mutableStateOf(false) }

    PageScaffold("后台权限", onBack) { modifier ->
        Column(
            modifier
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PermissionRow(
                        title = "无障碍服务",
                        subtitle = when {
                            accessibilityBound -> "已连接 · 用于识别复制动作和后台保活"
                            accessibilityEnabled -> "系统开关已打开，服务尚未连接"
                            else -> "未开启 · 点击前往系统设置"
                        },
                        checked = accessibilityEnabled,
                        onChange = { openAccessibilitySettings(context) }
                    )
                    TextButton(onClick = { showA11yHelp = !showA11yHelp }) {
                        Text(if (showA11yHelp) "收起受限制设置说明" else "开关点开又自己关掉？")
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
                        ) { Text("打开应用详情页（允许受限制的设置）") }
                    }
                    val healerLabel = if (permissions.writeSecureSettings) {
                        AccessibilityHealer.statusLabel(context)
                    } else {
                        "需要授权"
                    }
                    Text(
                        "无障碍守护：" + healerLabel,
                        color = if (permissions.writeSecureSettings) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Medium
                    )
                    if (permissions.writeSecureSettings) {
                        val healerDetail = AccessibilityHealer.statusDetail(context)
                        if (healerDetail.isNotBlank()) {
                            Text(
                                healerDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (!permissions.writeSecureSettings) {
                        Text(
                            "执行一次下面的命令，vivo 抹掉无障碍后可自动写回：",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                onCopy("adb shell pm grant com.loez.cliprelay android.permission.WRITE_SECURE_SETTINGS")
                            }) { Text("复制") }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            AccessibilityHealer.checkAndHeal(context, "manual", force = true)
                            Toast.makeText(context, "已发起无障碍修复，查看日志", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("立即修复无障碍") }
                    TextButton(onClick = { showHealerHelp = !showHealerHelp }) {
                        Text(if (showHealerHelp) "收起守护说明" else "无障碍守护是什么？")
                    }
                    if (showHealerHelp) {
                        Text(
                            "守护会读取并写回系统无障碍设置，抵抗 vivo 退出设置页后的抹除；需要 WRITE_SECURE_SETTINGS。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    PermissionRow(
                        title = "悬浮窗权限",
                        subtitle = "允许应用在后台读取剪贴板",
                        checked = permissions.overlay,
                        onChange = { openOverlaySettings(context) }
                    )
                    PermissionRow(
                        title = "通知使用权",
                        subtitle = if (permissions.notificationListener) "已授权，可协助后台运行" else "未授权：建议开启",
                        checked = permissions.notificationListener,
                        onChange = { openNotificationListenerSettings(context) }
                    )
                    PermissionRow(
                        title = "忽略电池优化",
                        subtitle = if (permissions.batteryIgnored) "已忽略" else "未忽略，后台可能被冻结",
                        checked = permissions.batteryIgnored,
                        onChange = { requestIgnoreBattery(context) }
                    )
                    HorizontalDivider()
                    SwitchRow(
                        title = "常驻通知（前台服务）",
                        subtitle = if (notifyEnabled) "已开启：通知栏显示停止动作" else "关闭后隐藏常驻通知",
                        checked = notifyEnabled,
                        onChange = {
                            notifyEnabled = it
                            store.setNotifyEnabled(it)
                            if (RelayService.running.value) RelayService.applyNotificationMode(context)
                            if (it && !Permissions.hasNotifications(context)) {
                                Toast.makeText(context, "请先允许通知权限", Toast.LENGTH_LONG).show()
                                openNotificationSettings(context)
                            }
                        }
                    )
                    SwitchRow(
                        title = "开机自启",
                        subtitle = if (bootEnabled) "开机后自动恢复服务" else "开机后不自动启动",
                        checked = bootEnabled,
                        onChange = {
                            bootEnabled = it
                            store.setBootEnabled(it)
                        }
                    )
                }
            }

            SettingsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("最近任务加锁", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "1. 打开系统最近任务（多任务）界面。\n" +
                            "2. 找到剪贴桥的卡片，长按或下拉。\n" +
                            "3. 选择「锁定」/「加锁」，防止一键清理时被杀。\n" +
                            "4. 不要把它从最近任务里划掉。",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "注意：锁定的卡片在部分系统上无法直接划掉；需要测试划卡时可先解锁。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            OutlinedButton(onClick = onRefresh, modifier = Modifier.fillMaxWidth()) {
                Text("刷新权限状态")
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
                        "剪贴桥 · 点击立即同步",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "下拉控制中心后点一下，强制把当前剪贴板发出去",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        "状态：" + QsTileHelper.statusLabel(status),
                        color = when (status) {
                            QsTileHelper.Status.ADDED -> MaterialTheme.colorScheme.secondary
                            QsTileHelper.Status.NOT_ADDED -> MaterialTheme.colorScheme.tertiary
                            QsTileHelper.Status.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        fontWeight = FontWeight.Medium
                    )
                    Button(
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
                        "• 长按磁贴可打开剪贴桥。\n" +
                            "• 磁贴点击与 App 首页「立即同步」等价：即使内容和上次相同也会发送一次。\n" +
                            "• 如果系统没有弹出添加确认框，请到控制中心编辑页手动添加「剪贴桥」。",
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
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    LaunchedEffect(logs.size, tick) {
        scroll.animateScrollTo(scroll.maxValue)
    }
    PageScaffold("日志", onBack) { modifier ->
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
                    modifier = Modifier.weight(1f)
                ) { Text("复制全部") }
                OutlinedButton(
                    onClick = { LogBus.clear() },
                    modifier = Modifier.weight(1f)
                ) { Text("清空") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun openReleases(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: android.content.ActivityNotFoundException) {
            message = "无法打开浏览器，请访问 GitHub 上的剪贴桥项目。"
        }
    }

    PageScaffold("关于", onBack) { modifier ->
        Column(
            modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("剪贴桥", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("版本 " + BuildConfig.VERSION_NAME)
                    Text("剪贴板内容在设备上加密后才发往你配置的中转服务。")
                }
            }
            SettingsCard(Modifier.fillMaxWidth()) {
                NavRow("检查更新", if (checking) "正在连接 GitHub…" else "检查 GitHub 上的最新稳定版本") {
                    if (!checking) {
                        checking = true
                        message = null
                        scope.launch {
                            try {
                                val url = AppUpdates.latestDownload(BuildConfig.VERSION_NAME)
                                if (url == null) message = "已是最新版本" else openReleases(url)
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
                NavRow("版本下载", "在 GitHub 查看发布说明和安装包") { openReleases(AppUpdates.RELEASES) }
            }
            message?.let { Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium)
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
            Text(title, fontWeight = FontWeight.Medium)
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
    if (last == null) return "最近同步：—"
    val formatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    return "最近同步：" + formatter.format(Date(last.at)) + " " + last.direction + " · " + last.preview
}

private fun copyToClipboard(context: Context, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    manager.setPrimaryClip(ClipData.newPlainText("cliprelay", text))
    ClipboardIO.markSuppressed(ClipboardIO.hashText(text))
    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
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
