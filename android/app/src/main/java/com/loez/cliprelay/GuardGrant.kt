package com.loez.cliprelay

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.annotation.Keep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

// Runs only as a short-lived Shizuku UserService. No caller-supplied commands or packages.
@Keep
class GuardGrant : IGuardGrant.Stub() {
    override fun destroy(): Unit = exitProcess(0)

    override fun grantGuard(): Boolean {
        val child = ProcessBuilder("/system/bin/pm", "grant", "com.loez.cliprelay",
            "android.permission.WRITE_SECURE_SETTINGS").start()
        return try {
            child.waitFor(8, TimeUnit.SECONDS) && child.exitValue() == 0
        } finally {
            child.destroy()
        }
    }
}

private const val GUARD_REQUEST = 417
private suspend fun requestShizukuAccess(): Boolean {
    if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
    val result = CompletableDeferred<Boolean>()
    val listener = Shizuku.OnRequestPermissionResultListener { code, grant ->
        if (code == GUARD_REQUEST) result.complete(grant == PackageManager.PERMISSION_GRANTED)
    }
    Shizuku.addRequestPermissionResultListener(listener)
    return try {
        Shizuku.requestPermission(GUARD_REQUEST)
        result.await()
    } finally {
        Shizuku.removeRequestPermissionResultListener(listener)
    }
}

internal suspend fun grantWithShizuku(context: Context): String {
    try {
        if (!Shizuku.pingBinder()) return "请先安装并启动 Shizuku 服务，再回来重试。也可以使用电脑授权。"
        if (withTimeoutOrNull(60_000) { requestShizukuAccess() } != true) return "未获得 Shizuku 授权，守护未开启。"
        val args = Shizuku.UserServiceArgs(ComponentName(context, GuardGrant::class.java))
            .daemon(false).processNameSuffix("guard_grant").version(BuildConfig.VERSION_CODE)
        val ready = CompletableDeferred<IBinder>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { ready.complete(binder) }
            override fun onServiceDisconnected(name: ComponentName) { ready.cancel() }
        }
        try {
            Shizuku.bindUserService(args, connection)
            val binder = withTimeoutOrNull(12_000) { ready.await() } ?: return "连接 Shizuku 超时，请重试。"
            withContext(Dispatchers.IO) { IGuardGrant.Stub.asInterface(binder).grantGuard() }
        } finally {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
        return if (AccessibilityHealer.hasPermission(context)) "授权成功，可按需打开自动守护。"
        else "系统未授予权限，请检查 Shizuku 运行状态或使用电脑授权。"
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        return "Shizuku 授权未完成，请检查服务和授权状态，或使用电脑授权。"
    }
}
