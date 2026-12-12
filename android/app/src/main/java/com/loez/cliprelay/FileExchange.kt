package com.loez.cliprelay

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

private const val BLOCK = 524288
private val client = OkHttpClient.Builder().callTimeout(15,TimeUnit.SECONDS).followRedirects(false).build()
private val hexId = Regex("[a-f0-9]{32}")
private fun localAddress(): Inet4Address? = NetworkInterface.getNetworkInterfaces().toList()
    .filter { it.isUp && !it.isLoopback && (it.name.startsWith("wlan") || it.name.startsWith("eth")) }
    .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }

internal class FileExchange(private val context: Context, val config: AppConfig) {
    val me = config.token.split('.').getOrNull(2).orEmpty()
    private val key by lazy { ClipCrypto.deriveKey(config.passphrase, "transfer-v1/" + checkNotNull(config.managedRoomId)) }

    private fun seal(value: JSONObject): String {
        val blob = ClipCrypto.seal(key, PayloadCodec.encode(ClipPayload.Text(value.toString())))
        return JSONObject().put("n",blob.n).put("c",blob.c).toString()
    }

    private fun open(text: String): JSONObject {
        val blob = JSONObject(text)
        val plain = checkNotNull(ClipCrypto.open(key,Blob(blob.getString("n"),blob.getString("c"))))
        return JSONObject((PayloadCodec.decode(plain) as ClipPayload.Text).t)
    }

    private fun call(op:String, id:String="", body:JSONObject=JSONObject()): JSONObject {
        val store=ConfigStore(context)
        check(store.transfersEnabled && config == store.load())
        val req = Request.Builder().url(ManagedRooms.endpoint(config)+"/v2/transfers")
            .header("Authorization","Bearer "+config.token)
            .post(body.put("op",op).put("id",id).toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use {
            if (!it.isSuccessful) throw ManagedRooms.Rejected(it.code)
            val reader = checkNotNull(it.body).source()
            check(!reader.request(3000001))
            return JSONObject(reader.readUtf8())
        }
    }

    fun pending(): Set<String> {
        val rows=call("pending").getJSONArray("ids")
        return (0 until rows.length()).map { rows.getString(it) }.toSet()
    }

    fun inbox(): List<JSONObject> {
        val entries = call("list").getJSONArray("items")
        return (0 until entries.length()).mapNotNull { n ->
            val row = entries.getJSONObject(n)
            runCatching {
                val v = open(row.getString("meta"))
                check(hexId.matches(v.getString("id")) && v.getInt("index")==-1)
                check(listOf("id","from","to").all { row.getString(it)==v.getString(it) })
                check(v.getLong("size")>=0 && v.has("name") && v.has("device"))
                v
            }.getOrNull()
        }
    }
    fun cancel(id:String) { call("cancel",id) }
    private fun envelope(id:String,to:String,index:Long = -1) = JSONObject()
        .put("id",id).put("from",me).put("to",to).put("index",index)

    fun shareReport() {
        val id = Wire.randomId()
        val text = Trace.report() + "\n" + FaultJournal.localLines().takeLast(70).joinToString("\n")
        val meta = envelope(id,"").put("device",config.device).put("time",Wire.nowMs())
            .put("name","ClipRelay-diagnostics.txt").put("size",text.toByteArray().size).put("report",text)
        call("report",id,JSONObject().put("meta",seal(meta)))
    }

    suspend fun send(uri:Uri,to:String, progress:(String)->Unit) {
        require(uri.scheme=="content" && to!=me && hexId.matches(to))
        val resolver=context.contentResolver
        val name=resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
            if(it.moveToFirst()) it.getString(0) else null
        } ?: "File"
        val id=Wire.randomId()
        val tmp=File.createTempFile("out-", ".tmp",context.cacheDir)
        var offered=false
        try {
            progress("正在校验原文件…")
            val hash=MessageDigest.getInstance("SHA-256")
            checkNotNull(resolver.openInputStream(uri)).use { input ->
                tmp.outputStream().use { out ->
                    val buf=ByteArray(65536)
                    while(true) {
                        currentCoroutineContext().ensureActive()
                        val n=input.read(buf)
                        if(n<0) break
                        hash.update(buf,0,n)
                        out.write(buf,0,n)
                    }
                }
            }
            val cap=Wire.randomId()
            val meta=envelope(id,to).put("name",name.take(200)).put("size",tmp.length())
                .put("device",config.device).put("time",Wire.nowMs()).put("sha",ClipCrypto.hex(hash.digest()))
            val listener=runCatching { localAddress()?.let { ServerSocket(0,4,it).apply { soTimeout=1500 } } }.getOrNull()
            listener.use { server ->
                if(server!=null) meta.put("host",server.inetAddress.hostAddress).put("port",server.localPort).put("cap",cap)
                call("offer",id,JSONObject().put("to",to).put("meta",seal(meta)))
                offered=true
                progress("等待对方接收，请保留此页面")
                var last=SystemClock.elapsedRealtime()
                RandomAccessFile(tmp,"r").use { file ->
                    while(SystemClock.elapsedRealtime()-last<600000L) {
                        currentCoroutineContext().ensureActive()
                        val state=call("status",id)
                        if(state.optBoolean("done")) return
                        val lan=state.optString("route")=="lan"
                        if(!lan && (state.optString("route")!="relay" || !state.optBoolean("ready"))) {
                            delay(if(state.optString("route").isEmpty()) 850 else 100)
                            continue
                        }
                        val peer=if(lan) try { checkNotNull(server).accept() } catch (_:SocketTimeoutException) {continue} else null
                        peer.use { socket ->
                            val index=if(socket!=null) {
                                socket.soTimeout=2000
                                val line=runCatching { socket.getInputStream().limitedLine(80) }.getOrNull() ?: return@use
                                if(!line.startsWith("$cap ")) return@use
                                line.substringAfter(' ').toLongOrNull() ?: return@use
                            } else state.getLong("index")
                            if(index<0 || index>=(file.length()+BLOCK-1)/BLOCK) {delay(80);return@use}
                            file.seek(index*BLOCK)
                            val bytes=ByteArray(minOf(BLOCK.toLong(),file.length()-file.filePointer).toInt())
                            file.readFully(bytes)
                            val data=seal(envelope(id,to,index).put("data",Base64.getEncoder().encodeToString(bytes)))
                            if(socket!=null) socket.getOutputStream().write((data+"\n").toByteArray())
                            else call("put",id,JSONObject().put("index",index).put("data",data))
                            last=SystemClock.elapsedRealtime()
                            progress((if(lan) "局域网发送 " else "中转发送 ")+file.filePointer*100/file.length()+"%")
                        }
                    }
                    error("timeout")
                }
            }
        } catch(e:Exception) {
            if(offered) runCatching { cancel(id) }
            throw e
        } finally { tmp.delete() }
    }

    suspend fun receive(v:JSONObject,lan:Boolean,progress:(String)->Unit): File {
        val id=v.getString("id")
        require(hexId.matches(id))
        val file=File(context.cacheDir,"in-$id.part")
        if(v.getString("to").isEmpty()) {
            file.writeText(v.getString("report"))
            return file
        }
        val size=v.getLong("size")
        val start=minOf(file.length(),size)/BLOCK
        val host=if(lan) {
            val ip=v.getString("host")
            require(ip.matches(Regex("[0-9.]{7,15}")) && v.getInt("port") in 1024..65535 && hexId.matches(v.getString("cap")))
            InetAddress.getByName(ip).also { require(it is Inet4Address && it.isSiteLocalAddress) }
        } else null
        call("accept",id,JSONObject().put("route",if(lan)"lan" else "relay").put("start",start))
        RandomAccessFile(file,"rw").use { out ->
            out.setLength(start*BLOCK)
            out.seek(start*BLOCK)
            var index=start
            while(out.filePointer<size) {
                currentCoroutineContext().ensureActive()
                val data=if(host!=null) Socket().use { socket ->
                    socket.connect(InetSocketAddress(host,v.getInt("port")),3000)
                    socket.soTimeout=12000
                    socket.getOutputStream().write((v.getString("cap")+" "+index+"\n").toByteArray())
                    socket.getInputStream().limitedLine(1000000)
                } else withTimeout(30000) {
                    var s:String?=null
                    while(s==null) {
                        val row=call("get",id,JSONObject().put("index",index))
                        if(!row.isNull("data")) s=row.getString("data") else delay(100)
                    }
                    s
                }
                val part=open(data)
                check(part.getLong("index")==index && part.getString("to")==me &&
                    part.getString("from")==v.getString("from") && part.getString("id")==id)
                val bytes=Base64.getDecoder().decode(part.getString("data"))
                check(bytes.size.toLong()==minOf(BLOCK.toLong(),size-out.filePointer))
                out.write(bytes)
                index++
                progress("正在接收 "+out.filePointer*100/size+"%")
            }
        }
        val hash=MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf=ByteArray(65536)
            while(true) { val n=input.read(buf); if(n<0) break; hash.update(buf,0,n) }
        }
        if(ClipCrypto.hex(hash.digest())!=v.getString("sha")) {file.delete();error("checksum")}
        return file
    }
    fun complete(v:JSONObject) {
        if(v.getString("to").isNotEmpty()) runCatching { call("done",v.getString("id")) }
    }
}
private fun InputStream.limitedLine(max:Int):String {
    val input=buffered()
    val line=StringBuilder()
    while(line.length<max) {
        val c=input.read()
        if(c==10) return line.toString()
        if(c<0) break
        line.append(c.toChar())
    }
    throw IOException("invalid frame")
}
