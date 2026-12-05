package com.dincer552.dyssh

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dincer552.dyssh.security.SshKeyImportManager
import com.dincer552.dyssh.ssh.AuthenticationMethod
import com.dincer552.dyssh.ssh.SshConnectionManager
import com.dincer552.dyssh.ssh.SshServerProfile
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private val MiniBarBackground = Color(0xFF121B24)
private val MiniBarGreen = Color(0xFF38D98A)
private val MiniBarMuted = Color(0xFF91A1B2)
private data class MiniVmMetrics(val cpu: Int, val memoryUsed: Long, val memoryTotal: Long)

@Composable
fun VmMiniStatusBar(profile: SshServerProfile?, modifier: Modifier = Modifier, dark: Boolean = false) {
    val barBackground = if (dark) Color(0xFF121B24) else Color.White
    val barGreen = if (dark) Color(0xFF38D98A) else Color(0xFF168A5A)
    val barMuted = if (dark) Color(0xFF91A1B2) else Color(0xFF69756E)
    val context = androidx.compose.ui.platform.LocalContext.current
    val manager = remember(profile?.id) { profile?.let { SshConnectionManager(context.applicationContext) } }
    var connected by remember(profile?.id) { mutableStateOf(false) }
    var metrics by remember(profile?.id) { mutableStateOf<MiniVmMetrics?>(null) }
    var message by remember(profile?.id) { mutableStateOf("VM seçilmedi") }
    val handler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(profile?.id, manager) {
        val active = AtomicBoolean(true)
        if (profile != null && manager != null) {
            val hasKey = profile.authenticationMethod != AuthenticationMethod.PRIVATE_KEY ||
                SshKeyImportManager(context.applicationContext).hasPrivateKey(profile.id)
            if (!hasKey) message = "SSH anahtarı eksik"
            else {
                message = "VM'ye bağlanıyor…"
                manager.connect(profile, object : SshConnectionManager.SshCallback {
                    override fun onConnecting() { handler.post { if (active.get()) message = "VM'ye bağlanıyor…" } }
                    override fun onConnected() { handler.post { if (active.get()) { connected = true; message = "Canlı" } } }
                    override fun onDisconnected() { handler.post { if (active.get()) { connected = false; message = "Bağlantı kesildi" } } }
                    override fun onError(messageText: String) {
                        handler.post { if (active.get()) { connected = false; message = if (messageText.contains("host", true) && messageText.contains("key", true)) "SSH anahtarını doğrula" else "VM verisi alınamıyor" } }
                    }
                    override fun onAuthRequired(uri: android.net.Uri) {
                        handler.post {
                            if (active.get()) {
                                message = "Cloudflare girişini tamamla"
                                try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (_: Exception) {
                                    message = "Cloudflare giriş bağlantısı açılamadı"
                                }
                            }
                        }
                    }
                    override fun onHostKeyVerification(messageText: String, answer: (Boolean) -> Unit) {
                        handler.post { if (active.get()) message = "SSH anahtarını ana bağlantıda doğrula" }
                        answer(false)
                    }
                    override fun onDiagnostic(messageText: String) = Unit
                })
            }
        } else message = "VM seçilmedi"
        onDispose {
            active.set(false)
            connected = false
            try { manager?.disconnect() } catch (_: Exception) {}
        }
    }

    LaunchedEffect(manager, connected) {
        if (manager == null || !connected) return@LaunchedEffect
        val script = """
            import time
            def cpu():
                p=open('/proc/stat').readline().split()
                return list(map(int,p[1:]))
            a=cpu(); time.sleep(0.25); b=cpu()
            total=sum(b)-sum(a)
            idle=(b[3]+(b[4] if len(b)>4 else 0))-(a[3]+(a[4] if len(a)>4 else 0))
            usage=0 if total<=0 else max(0,min(100,round((1-idle/total)*100)))
            mem={}
            for line in open('/proc/meminfo'):
                p=line.split()
                if len(p)>1 and p[0].rstrip(':') in ('MemTotal','MemAvailable'): mem[p[0].rstrip(':')]=int(p[1])*1024
            total_mem=mem.get('MemTotal',0); used=max(0,total_mem-mem.get('MemAvailable',total_mem))
            print(str(usage)+'|'+str(used)+'|'+str(total_mem))
        """.trimIndent()
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = "python3 -c \"import base64;exec(base64.b64decode('$encoded'))\""
        while (connected) {
            manager.executeCommand(command, timeoutMs = 8_000) { result ->
                handler.post {
                    if (connected) result.onSuccess { output ->
                        val v=output.trim().split('|')
                        if(v.size==3) {
                            metrics=MiniVmMetrics(v[0].toIntOrNull()?.coerceIn(0,100)?:0,v[1].toLongOrNull()?:0L,v[2].toLongOrNull()?:0L)
                            message="Canlı"
                        }
                    }.onFailure { message="Ölçüm bekleniyor" }
                }
            }
            delay(5_000)
        }
    }

    Row(
        modifier=modifier.fillMaxWidth().height(28.dp).background(barBackground,RoundedCornerShape(8.dp)).padding(horizontal=9.dp),
        verticalAlignment=Alignment.CenterVertically
    ) {
        Text("●",color=if(metrics!=null) barGreen else barMuted,fontSize=8.sp)
        Spacer(Modifier.width(5.dp))
        Text(profile?.name?:"VM",color=barMuted,fontSize=9.sp,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.width(58.dp))
        Spacer(Modifier.width(5.dp))
        if(metrics!=null) {
            val used=metrics!!.memoryUsed/(1024.0*1024.0*1024.0)
            val total=metrics!!.memoryTotal/(1024.0*1024.0*1024.0)
            Text("CPU ${metrics!!.cpu}%  •  RAM ${String.format(Locale.getDefault(),"%.1f",used)}/${String.format(Locale.getDefault(),"%.1f",total)} GiB",color=barGreen,fontSize=10.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Clip)
        } else Text(message,color=MiniBarMuted,fontSize=9.sp,maxLines=1,overflow=TextOverflow.Ellipsis)
    }
}
