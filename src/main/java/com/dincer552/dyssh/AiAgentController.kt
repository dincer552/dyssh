package com.dincer552.dyssh

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.dincer552.dyssh.ssh.SshConnectionManager
import com.dincer552.dyssh.ssh.SshServerProfile
import org.json.JSONObject

class AiAgentController(
    private val context: Context,
    private val changed: (Snapshot) -> Unit
) : SshConnectionManager.SshCallback {
    data class Snapshot(
        val status: String = "Hazır",
        val lines: List<String> = emptyList(),
        val busy: Boolean = false
    )

    private val prefs = context.applicationContext.getSharedPreferences("dyssh_ai", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var manager: SshConnectionManager? = null
    private var profile: SshServerProfile? = null
    private var pendingPrompt: String? = null
    private var requestSequence = 0
    private var activeCommandRequest: Int? = null
    private var cancelledCommandRequest: Int? = null
    private var snapshot = Snapshot(lines = readHistory())

    fun snapshot() = snapshot

    fun resume(server: SshServerProfile?) {
        profile = server
        prefs.edit().remove("job_id").remove("cursor").apply()
        if (!snapshot.busy) update(
            status = if (server == null) "Önce bir SSH sunucusu ekle." else "ZeroClaw ops · SSH üzerinden hazır",
            busy = false
        )
    }

    fun send(server: SshServerProfile?, text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        if (prompt.toByteArray(Charsets.UTF_8).size > 8192) {
            add("HATA: Mesaj 8 KB sınırını aşıyor.")
            update("Mesaj çok uzun", false)
            return
        }
        if (snapshot.busy) {
            add("Sistem: Devam eden istek bitmeden yeni mesaj gönderilemez.")
            return
        }
        if (server == null) {
            add("Hata: Önce bir SSH sunucusu eklemelisin.")
            return
        }

        profile = server
        pendingPrompt = prompt
        add("SEN: $prompt")
        update("SSH / Cloudflare bağlantısı kuruluyor…", true)
        if (manager?.isConnected() == true) {
            sendToAgent()
        } else {
            connect()
        }
    }

    fun cancel() {
        if (!snapshot.busy) return
        val request = activeCommandRequest
        if (request != null) {
            if (manager?.cancelCommand() == true) {
                cancelledCommandRequest = request
                update("SSH isteği kesiliyor…", true)
            } else {
                update("ZeroClaw yanıtı işleniyor…", true)
            }
            return
        }
        requestSequence++
        pendingPrompt = null
        update("ZeroClaw'a gönderilmeden önce istek iptal edildi.", false)
    }

    private fun connect() {
        if (manager == null) manager = SshConnectionManager(context.applicationContext)
        update("SSH / Cloudflare bağlantısı kuruluyor…", true)
        manager?.connect(profile ?: return, this)
    }

    private fun sendToAgent() {
        val prompt = pendingPrompt ?: return
        pendingPrompt = null
        val request = ++requestSequence
        activeCommandRequest = request
        val encoded = Base64.encodeToString(prompt.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = "python3 \"\$HOME/.zeroclaw/dyssh-zeroclaw-bridge.py\" --prompt-b64 $encoded"
        update("ZeroClaw ops yanıtı bekleniyor… (gateway ilerleme olayı sağlamıyor)", true)
        manager?.executeCommand(command, timeoutMs = 300_000) { result ->
            handler.post {
                if (request != requestSequence) return@post
                activeCommandRequest = null
                if (cancelledCommandRequest == request) {
                    cancelledCommandRequest = null
                    add("Sistem: SSH isteği kesildi. ZeroClaw gateway'in VM'deki işlemi durdurduğu doğrulanamıyor.")
                    update("İstek bağlantısı kesildi; VM işlemi sürüyor olabilir.", false)
                    return@post
                }
                result.onSuccess { output ->
                    val response = runCatching { JSONObject(output.trim()) }.getOrElse {
                        add("HATA: ZeroClaw köprüsünün yanıtı okunamadı.")
                        update("Yanıt biçimi hatalı", false)
                        return@onSuccess
                    }
                    if (!response.optBoolean("ok")) {
                        val error = response.optString("error", "ZeroClaw isteği tamamlayamadı.")
                        add("HATA: ${error.take(1200)}")
                        update("ZeroClaw hatası", false)
                        return@onSuccess
                    }
                    val answer = response.optString("response").trim()
                    if (answer.isEmpty()) {
                        add("HATA: ZeroClaw boş yanıt döndürdü.")
                        update("Boş yanıt", false)
                        return@onSuccess
                    }
                    add("AI: ${answer.take(4000)}")
                    update("Tamamlandı", false)
                }.onFailure { error ->
                    val message = error.message.orEmpty()
                    if (message.contains("zaman aşımına", true) || message.contains("timed out", true)) {
                        add("HATA: ZeroClaw zamanında yanıt vermedi; VM'deki işlem devam ediyor olabilir.")
                        update("ZeroClaw zaman aşımı", false)
                    } else if (message.contains("can't open file", true) ||
                        message.contains("No such file or directory", true)
                    ) {
                        add("HATA: ZeroClaw köprüsü VM'de kurulu değil; vm-agent kurulum yönergesini uygula.")
                        update("ZeroClaw köprüsü bulunamadı", false)
                    } else {
                        add("SSH / ZeroClaw hatası: ${message.take(500)}")
                        update("Bağlantı veya agent hatası", false)
                    }
                }
            }
        }
    }

    fun clearHistory() {
        prefs.edit().remove("history").apply()
        update(lines = emptyList())
    }

    private fun add(line: String) {
        val lines = (snapshot.lines + line).takeLast(60)
        val json = org.json.JSONArray()
        lines.forEach { json.put(it) }
        prefs.edit().putString("history", json.toString()).apply()
        update(lines = lines)
    }

    private fun readHistory(): List<String> = runCatching {
        val json = org.json.JSONArray(prefs.getString("history", "[]"))
        (0 until json.length()).map { json.optString(it) }.takeLast(60)
    }.getOrDefault(emptyList())

    private fun update(
        status: String = snapshot.status,
        busy: Boolean = snapshot.busy,
        lines: List<String> = snapshot.lines
    ) {
        snapshot = Snapshot(status, lines, busy)
        changed(snapshot)
    }

    override fun onConnecting() {
        handler.post { if (pendingPrompt != null) update("SSH bağlantısı kuruluyor…", true) }
    }

    override fun onConnected() {
        handler.post {
            if (pendingPrompt != null) sendToAgent()
            else if (!snapshot.busy) update("SSH bağlantısı hazır", false)
        }
    }

    override fun onDisconnected() {
        handler.post {
            if (snapshot.busy) {
                if (activeCommandRequest != null) {
                    add("Sistem: SSH bağlantısı kesildi; ZeroClaw VM işleminin durumu bilinmiyor.")
                    update("SSH kesildi; istek durumu alınıyor…", true)
                } else {
                    update("SSH bağlantısı kesildi.", false)
                }
            }
        }
    }

    override fun onError(message: String) {
        handler.post {
            add("SSH HATASI: $message")
            update("SSH bağlantı hatası", false)
        }
    }

    override fun onAuthRequired(uri: Uri) {
        handler.post {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { add("Cloudflare girişi açılamadı: ${it.message}") }
        }
    }

    override fun onHostKeyVerification(message: String, answer: (Boolean) -> Unit) {
        handler.post {
            val changedKey = message.contains("REMOTE HOST IDENTIFICATION HAS CHANGED", true) ||
                message.contains("host key has been changed", true)
            AlertDialog.Builder(context)
                .setTitle(if (changedKey) "SSH sunucu anahtarı değişti" else "İlk SSH sunucu doğrulaması")
                .setMessage("$message\n\n" + if (changedKey) {
                    "Güvenlik nedeniyle değişmiş anahtar kabul edilmeyecek."
                } else {
                    "Parmak izini VM'deki gerçek SSH fingerprint değeriyle karşılaştırmadan kabul etme."
                })
                .setNegativeButton(if (changedKey) "Kapat" else "Reddet") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }
                .apply { if (!changedKey) setPositiveButton("Parmak izini kaydet") { _, _ -> answer(true) } }
                .show()
        }
    }

    override fun onDiagnostic(message: String) = Unit

    fun close() {
        requestSequence++
        pendingPrompt = null
        manager?.cancelCommand()
        manager?.disconnect()
        manager = null
    }
}
