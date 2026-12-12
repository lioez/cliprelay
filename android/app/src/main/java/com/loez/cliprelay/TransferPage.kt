package com.loez.cliprelay

import android.content.*
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.*
import org.json.JSONObject

class TransferActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri=IntentCompat.getParcelableExtra(intent,Intent.EXTRA_STREAM,Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount>0 }?.getItemAt(0)?.uri
        if (!ConfigStore(this).transfersEnabled || intent.action != Intent.ACTION_SEND || uri?.scheme != "content") {
            finish()
            return
        }
        setContent { ClipRelayTheme { TransferPage(uri) { finish() } } }
    }
}

private fun JSONObject.safeName() = getString("name").substringAfterLast('/').substringAfterLast('\\')
    .filter { it >= ' ' && it !in '\u202A'..'\u202E' }.trim('.',' ').take(180).ifBlank { "ClipRelay-file" }

@Composable
internal fun TransferPage(shared: Uri?, back:()->Unit) {
    val context=LocalContext.current
    val config=remember { ConfigStore(context).load() }
    val exchange=remember { FileExchange(context.applicationContext,config) }
    val prefs=remember { context.getSharedPreferences("transfer",Context.MODE_PRIVATE) }
    var folder by remember { mutableStateOf(prefs.getString("folder",null)?.let(Uri::parse)) }
    var incoming by remember { mutableStateOf(emptyList<JSONObject>()) }
    var members by remember { mutableStateOf(emptyList<JSONObject>()) }
    var picked by remember { mutableStateOf(shared) }
    var message by remember { mutableStateOf("") }
    var offline by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<Job?>(null) }
    var prompt by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf<Pair<JSONObject,Boolean>?>(null) }
    val scope=rememberCoroutineScope()
    val resolver=context.contentResolver
    fun task(action: suspend ()->String) {
        if(working!=null) return
        message="正在处理…"
        working=scope.launch {
            try { message=withContext(Dispatchers.IO) { action() } }
            catch(e:CancellationException) {message="已停止，可再次尝试"}
            catch(e:Exception) {
                Trace.record("transfer_failed",(e as? ManagedRooms.Rejected)?.status?.toLong() ?: 0)
                message=when((e as? ManagedRooms.Rejected)?.status) {
                    404->"请求已失效、被拒绝或中转尚未升级。"
                    409->"请求冲突或列表已满，请稍后重试。"
                    else->"未完成，请检查连接与存储权限。直连失败时可手动选择中转接收。"
                }
            } finally {working=null}
        }
    }
    val tree=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri!=null) runCatching {
            resolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            prefs.edit().putString("folder",uri.toString()).apply()
            folder=uri
        }.onFailure {message="未获得文件夹写入权限，请重新选择。"}
    }
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if(it!=null) picked=it }
    fun save(v:JSONObject,lan:Boolean,destination:Uri?) {
        val treeUri=folder
        task {
            val file=exchange.receive(v,lan) { message=it }
            val uri=destination ?: checkNotNull(treeUri).let {
                val parent=DocumentsContract.buildDocumentUriUsingTree(it,DocumentsContract.getTreeDocumentId(it))
                checkNotNull(DocumentsContract.createDocument(resolver,parent,"application/octet-stream",v.safeName()))
            }
            try {
                checkNotNull(resolver.openOutputStream(uri,"w")).use { out -> file.inputStream().use { it.copyTo(out) } }
            } catch(e:Exception) {
                if(destination==null) runCatching { DocumentsContract.deleteDocument(resolver,uri) }
                throw e
            }
            file.delete()
            exchange.complete(v)
            "已保存 "+v.safeName()
        }
    }
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { dest ->
        val choice=saving
        saving=null
        if(choice!=null && dest!=null) save(choice.first,choice.second,dest)
    }
    fun receive(item:JSONObject,lan:Boolean) {
        if(folder!=null) save(item,lan,null)
        else {
            saving=item to lan
            create.launch(item.safeName())
        }
    }
    LaunchedEffect(config) {
        if(config.managedRoomId==null) {message="请先在剪贴桥首页加入房间";return@LaunchedEffect}
        while(isActive) {
            try {
                val info=ManagedRooms.request(ManagedRooms.endpoint(config),"info",config.token)
                val all=info.getJSONArray("members")
                members=(0 until all.length()).map { all.getJSONObject(it) }.filter { it.getString("id")!=exchange.me }
                incoming=withContext(Dispatchers.IO) { exchange.inbox() }
                offline=false
            } catch(e:CancellationException) {throw e}
            catch(_:Exception) {offline=true;incoming=emptyList()}
            delay(5000)
        }
    }
    PageScaffold("文件传输",back) { modifier ->
        Column(modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            if(offline) Text("暂时无法获取请求，请确认中转支持文件传输。")
            if(message.isNotBlank()) Text(message,color=MaterialTheme.colorScheme.primary)
            if(working!=null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick={working?.cancel()}) { Text("停止本次操作") }
            }
            SettingsCard {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text("发送原文件",style=MaterialTheme.typography.titleMedium)
                    Text("对方确认后才发送。请保持此页面打开，直连失败不会自动切换到中转。",style=MaterialTheme.typography.bodySmall)
                    Button(onClick={pick.launch(arrayOf("*/*"))},enabled=working==null) {
                        Text(if(picked==null) "选择照片、视频或文件" else "重新选择文件")
                    }
                    if(picked!=null) {
                        Text("选择接收设备")
                        members.forEach { member ->
                            OutlinedButton(onClick={
                                val uri=checkNotNull(picked)
                                task {
                                    exchange.send(uri,member.getString("id")) {message=it}
                                    "对方已接收文件"
                                }
                            },enabled=working==null) { Text(member.getString("device")+if(member.optBoolean("online")) " · 在线" else " · 离线") }
                        }
                    }
                }
            }
            SettingsCard {
                Column(Modifier.padding(16.dp)) {
                    Text("接收位置",style=MaterialTheme.typography.titleMedium)
                    Text(folder?.let { DocumentsContract.getTreeDocumentId(it) } ?: "每次接收时选择保存位置",style=MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick={tree.launch(folder)}) {Text("设置默认文件夹")}
                        if(folder!=null) TextButton(onClick={
                            prefs.edit().remove("folder").apply()
                            folder=null
                        }) {Text("每次询问")}
                    }
                }
            }
            Text("待接收与共享报告",style=MaterialTheme.typography.titleMedium)
            if(incoming.isEmpty()) Text("暂无文件",style=MaterialTheme.typography.bodyMedium)
            incoming.forEach { v ->
                val report=v.getString("to").isEmpty()
                SettingsCard {
                    Column(Modifier.padding(14.dp)) {
                        Text(v.safeName(),style=MaterialTheme.typography.titleMedium)
                        Text(v.getString("device")+" · "+Formatter.formatFileSize(context,v.getLong("size")))
                        if(!report && v.has("host")) Button(onClick={receive(v,true)},enabled=working==null) {Text("局域网接收")}
                        Row {
                            TextButton(onClick={receive(v,false)},enabled=working==null) {Text(if(report)"下载报告" else "通过中转接收")}
                            if(!report || v.getString("from")==exchange.me) TextButton(onClick={
                                task { exchange.cancel(v.getString("id")); "已处理" }
                            },enabled=working==null) {Text(if(report)"删除" else "拒绝")}
                        }
                    }
                }
            }
            OutlinedButton(onClick={prompt=true},enabled=working==null) {Text("共享诊断报告")}
        }
    }
    if(prompt) AlertDialog(onDismissRequest={prompt=false},title={Text("共享给当前房间成员？")},
        text={Text("报告包含最近的运行时间、状态和故障代码，不包含剪贴板内容。加密报告最多保留七天。")},
        confirmButton={TextButton(onClick={prompt=false;task {exchange.shareReport();"已共享诊断报告"}}){Text("共享")}},
        dismissButton={TextButton(onClick={prompt=false}){Text("取消")}})
}
