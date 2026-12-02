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
import org.json.JSONArray
import org.json.JSONObject

class AiAgentController(
    private val context: Context,
    private val changed: (Snapshot) -> Unit
) : SshConnectionManager.SshCallback {
    data class Snapshot(
        val status: String = "Hazır",
        val lines: List<String> = emptyList(),
        val busy: Boolean = false,
        val jobId: String? = null
    )

    private val prefs = context.applicationContext.getSharedPreferences("dyssh_ai", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var manager: SshConnectionManager? = null
    private var profile: SshServerProfile? = null
    private var pendingPrompt: String? = null
    private var jobId: String? = null
    private var cursor = 0
    private var polling = false
    private var snapshot = Snapshot(lines = readHistory())

    private val pollTask = object : Runnable {
        override fun run() { poll() }
    }

    fun snapshot() = snapshot

    fun resume(server: SshServerProfile?) {
        if (manager != null || server == null) return
        val saved = prefs.getString("job_id", null) ?: return
        profile = server
        jobId = saved
        cursor = prefs.getInt("cursor", 0)
        update("VM görev durumu alınıyor…", true, saved)
        connect()
    }

    fun send(server: SshServerProfile?, text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        if (snapshot.busy) {
            add("Sistem: Devam eden görev bitmeden yeni emir gönderilemez.")
            return
        }
        if (server == null) {
            add("Hata: Önce bir SSH sunucusu eklemelisin.")
            return
        }
        profile = server
        jobId = null
        cursor = 0
        pendingPrompt = prompt
        add("SEN: $prompt")
        update("VM bağlantısı kuruluyor…", true, null)
        if (manager?.isConnected() == true) enqueue() else connect()
    }

    fun cancel() {
        val id = jobId ?: return
        manager?.executeCommand("python3 /opt/dyssh-ai/agent.py cancel --id $id") { result ->
            handler.post {
                result.onSuccess { add("Sistem: İptal isteği VM'ye gönderildi.") }
                    .onFailure { add("İptal hatası: ${it.message}") }
            }
        }
    }

    private fun connect() {
        if (manager == null) manager = SshConnectionManager(context.applicationContext)
        update("SSH / Cloudflare bağlantısı kuruluyor…", true)
        manager?.connect(profile ?: return, this)
    }

    private fun enqueue() {
        val prompt = pendingPrompt ?: return
        pendingPrompt = null
        val encoded = Base64.encodeToString(prompt.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val command = "python3 /opt/dyssh-ai/agent.py submit --app dyssh --prompt-b64 $encoded"
        update("Emir VM'ye gönderiliyor…", true)
        manager?.executeCommand(command) { result ->
            handler.post {
                result.onSuccess { output ->
                    runCatching { JSONObject(output.trim()) }.onSuccess { data ->
                        val id = data.optString("id")
                        if (id.isBlank()) {
                            add("Görev kuyruğa alınamadı: ${data.optString("error", output.take(300))}")
                            update("Gönderim hatası", false)
                        } else {
                            jobId = id
                            cursor = 0
                            prefs.edit().putString("job_id", id).putInt("cursor", 0).apply()
                            add("VM: Görev alındı · ${id.take(8)}")
                            update("Kuyrukta…", true, id)
                            polling = true
                            handler.post(pollTask)
                        }
                    }.onFailure {
                        add("VM yanıtı okunamadı: ${output.take(400)}")
                        update("Yanıt hatası", false)
                    }
                }.onFailure {
                    add("SSH gönderim hatası: ${it.message}")
                    update("Bağlantı hatası", false)
                }
            }
        }
    }

    private fun poll() {
        if (!polling) return
        val id = jobId ?: return
        manager?.executeCommand("python3 /opt/dyssh-ai/agent.py status --id $id --after $cursor") { result ->
            handler.post {
                result.onSuccess { output ->
                    runCatching { JSONObject(output.trim()) }.onSuccess { data ->
                        val events = data.optJSONArray("events") ?: JSONArray()
                        for (i in 0 until events.length()) {
                            val item = events.optJSONObject(i) ?: continue
                            cursor = maxOf(cursor, item.optInt("index", cursor))
                            val type = item.optString("type")
                            val message = item.optString("message")
                            when (type) {
                                "thinking" -> update(message, true, id)
                                "progress" -> {
                                    add("İLERLEME: ${message.take(1200)}")
                                    update(message.take(100), true, id)
                                }
                                "command" -> add("ÇALIŞTIRILIYOR: ${message.take(180)}")
                                "command_output" -> add(message.takeLast(1000))
                                "command_result" -> add("SONUÇ: ${message.takeLast(1200)}")
                                "assistant", "complete" -> add("AI: ${message.take(3000)}")
                                "error" -> add("HATA: ${message.take(1200)}")
                                "file" -> add("DOSYA: $message")
                                "status" -> add("VM: $message")
                            }
                        }
                        prefs.edit().putInt("cursor", cursor).apply()
                        val job = data.optJSONObject("job") ?: JSONObject()
                        val state = job.optString("status", "unknown")
                        val reply = job.optString("reply", "")
                        when (state) {
                            "queued" -> update("Kuyrukta…", true, id)
                            "running" -> {
                                val phase = job.optString("phase")
                                val progress = job.optString("progress")
                                val label = if (progress.isNotBlank()) "${phase.uppercase()} · $progress"
                                    else "Çalışıyor · adım ${job.optInt("step")}"
                                update(label.take(140), true, id)
                            }
                            "completed" -> {
                                if (reply.isNotBlank() && snapshot.lines.none { it.contains(reply.take(80)) }) add("AI: ${reply.take(4000)}")
                                polling = false
                                update("Tamamlandı", false, id)
                            }
                            "failed", "interrupted", "cancelled" -> {
                                if (reply.isNotBlank()) add("AI: $reply")
                                polling = false
                                update("Görev: $state", false, id)
                            }
                            else -> update("Görev durumu: $state", true, id)
                        }
                        if (polling) schedulePoll()
                    }.onFailure {
                        add("VM durum yanıtı okunamadı: ${output.take(250)}")
                        schedulePoll()
                    }
                }.onFailure {
                    add("SSH durum bağlantısı: ${it.message}")
                    schedulePoll()
                }
            }
        }
    }

    private fun schedulePoll() {
        if (polling) handler.postDelayed(pollTask, 3500)
    }

    fun clearHistory() {
        prefs.edit().remove("history").apply()
        update(lines = emptyList())
    }

    private fun add(line: String) {
        val lines = (snapshot.lines + line).takeLast(60)
        val json = JSONArray()
        lines.forEach { json.put(it) }
        prefs.edit().putString("history", json.toString()).apply()
        update(lines = lines)
    }

    private fun readHistory(): List<String> = runCatching {
        val json = JSONArray(prefs.getString("history", "[]"))
        (0 until json.length()).map { json.optString(it) }.takeLast(60)
    }.getOrDefault(emptyList())

    private fun update(
        status: String = snapshot.status,
        busy: Boolean = snapshot.busy,
        id: String? = snapshot.jobId,
        lines: List<String> = snapshot.lines
    ) {
        snapshot = Snapshot(status, lines, busy, id)
        changed(snapshot)
    }

    override fun onConnecting() { handler.post { update("SSH bağlantısı kuruluyor…", true) } }

    override fun onConnected() {
        handler.post {
            update("VM'ye SSH bağlantısı kuruldu", true)
            if (pendingPrompt != null) enqueue()
            else if (jobId != null) {
                polling = true
                handler.post(pollTask)
            }
        }
    }

    override fun onDisconnected() {
        handler.post { update("SSH kesildi; VM'deki görev arka planda devam eder.", polling) }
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
        polling = false
        handler.removeCallbacksAndMessages(null)
        manager?.disconnect()
        manager = null
    }
}
