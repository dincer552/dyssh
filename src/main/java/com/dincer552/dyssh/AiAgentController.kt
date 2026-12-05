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
import java.io.IOException
import java.util.PriorityQueue

data class AiConversation(
    val id: String,
    val title: String,
    val lastMessage: String?,
    val taskCount: Int,
    val activeTaskCount: Int,
    val latestTaskStatus: String? = null
)

data class AiChatMessage(
    val id: String,
    val taskId: String?,
    val role: String,
    val content: String,
    val truncated: Boolean,
    val cursor: Long
)

data class AiTask(
    val id: String,
    val prompt: String,
    val status: String,
    val phase: String,
    val progress: String,
    val step: Int,
    val checkpointId: String?,
    val reply: String,
    val createdAt: String
)

data class AiTaskEvent(
    val id: Long,
    val type: String,
    val message: String,
    val time: String
)

data class AiTaskCheckpoint(
    val id: String,
    val sequence: Int,
    val summary: String,
    val reason: String,
    val createdAt: String
)

data class AgentRuntimeStatus(
    val dysshAgentVersion: String,
    val dysshAgentSourceRef: String,
    val dysshAgentSourceCommit: String,
    val dysshAgentFingerprint: String,
    val dysshAgentServiceState: String,
    val dysshAgentServiceActive: Boolean,
    val dysshAgentServiceLoaded: Boolean,
    val dysshAgentServiceEnabled: String,
    val dysshAgentPid: Long,
    val zeroClawVersion: String,
    val zeroClawServiceState: String,
    val zeroClawServiceActive: Boolean,
    val zeroClawServiceEnabled: String,
    val zeroClawSourceCommit: String,
    val zeroClawPid: Long,
    val integrationVersion: String
)

class AiAgentController(
    private val context: Context,
    private val changed: (Snapshot) -> Unit
) : SshConnectionManager.SshCallback {
    data class Snapshot(
        val status: String = "Hazır",
        val busy: Boolean = false,
        val chats: List<AiConversation> = emptyList(),
        val selectedChatId: String? = null,
        val messages: List<AiChatMessage> = emptyList(),
        val tasks: List<AiTask> = emptyList(),
        val selectedTaskId: String? = null,
        val taskEvents: List<AiTaskEvent> = emptyList(),
        val checkpoints: List<AiTaskCheckpoint> = emptyList(),
        val hasOlderMessages: Boolean = false,
        val olderMessagesCursor: Long? = null,
        val agentRuntimeStatus: AgentRuntimeStatus? = null,
        val agentControlBusy: Boolean = false,
        val agentControlMessage: String? = null
    )

    private data class ApiRequest(
        val command: String,
        val priority: Int,
        val sequence: Long,
        val completion: (Result<JSONObject>) -> Unit
    )

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("dyssh_ai", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var manager: SshConnectionManager? = null
    private var profile: SshServerProfile? = null
    private var connectionPending = false
    private var remoteInFlight = false
    private val apiQueue = PriorityQueue<ApiRequest>(
        compareBy<ApiRequest> { it.priority }.thenBy { it.sequence }
    )
    private var requestSequence = 0L
    private val eventCursors = mutableMapOf<String, Long>()
    private var snapshot = Snapshot(
        selectedChatId = prefs.getString("selected_chat_id", null)
    )

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (snapshot.tasks.any { it.status in ACTIVE_STATUSES }) {
                refreshSelectedChat(showLoading = false)
            }
        }
    }

    fun snapshot() = snapshot

    fun resume(server: SshServerProfile?) {
        profile = server
        if (server == null) {
            update(status = "Önce bir SSH sunucusu ekle.", busy = false)
            return
        }
        refreshChats()
        refreshAgentStatus()
    }

    fun refreshChats() {
        requestApi(JSONObject().put("action", "chat.list")) { result ->
            result.onSuccess { response ->
                val chats = parseChats(response.optJSONArray("chats"))
                if (chats.isEmpty()) {
                    createChat()
                    return@onSuccess
                }
                val selected = chats.firstOrNull { it.id == snapshot.selectedChatId } ?: chats.first()
                setSelectedChat(selected.id)
                update(chats = chats, selectedChatId = selected.id)
                refreshSelectedChat()
            }.onFailure { error ->
                update(status = friendlyError(error), busy = false)
            }
        }
    }

    fun createChat() {
        requestApi(JSONObject().put("action", "chat.create").put("title", "Yeni sohbet")) { result ->
            result.onSuccess { response ->
                val chat = parseChat(response.optJSONObject("chat"))
                if (chat == null) {
                    update(status = "Yeni sohbet yanıtı okunamadı.", busy = false)
                    return@onSuccess
                }
                setSelectedChat(chat.id)
                update(
                    chats = listOf(chat) + snapshot.chats,
                    selectedChatId = chat.id,
                    messages = emptyList(),
                    tasks = emptyList(),
                    selectedTaskId = null,
                    taskEvents = emptyList(),
                    checkpoints = emptyList(),
                    hasOlderMessages = false,
                    olderMessagesCursor = null,
                    status = "Yeni sohbet hazır.",
                    busy = false
                )
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun renameChat(title: String) {
        val chatId = snapshot.selectedChatId ?: return
        requestApi(
            JSONObject().put("action", "chat.rename")
                .put("chat_id", chatId)
                .put("title", title)
        ) { result ->
            result.onSuccess { response ->
                val renamed = parseChat(response.optJSONObject("chat"))
                if (renamed != null) {
                    update(chats = snapshot.chats.map { if (it.id == renamed.id) renamed else it })
                }
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun deleteChat() {
        val chatId = snapshot.selectedChatId ?: return
        handler.removeCallbacks(refreshRunnable)
        requestApi(JSONObject().put("action", "chat.delete").put("chat_id", chatId)) { result ->
            result.onSuccess {
                eventCursors.clear()
                update(
                    chats = snapshot.chats.filterNot { it.id == chatId },
                    messages = emptyList(),
                    tasks = emptyList(),
                    selectedChatId = null,
                    selectedTaskId = null,
                    taskEvents = emptyList(),
                    checkpoints = emptyList(),
                    hasOlderMessages = false,
                    olderMessagesCursor = null,
                    status = "Sohbet ve ilişkili görev hafızası silindi.",
                    busy = false
                )
                refreshChats()
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun selectChat(chatId: String) {
        if (chatId == snapshot.selectedChatId) return
        handler.removeCallbacks(refreshRunnable)
        eventCursors.clear()
        setSelectedChat(chatId)
        update(
            selectedChatId = chatId,
            messages = emptyList(),
            tasks = emptyList(),
            selectedTaskId = null,
            taskEvents = emptyList(),
            checkpoints = emptyList(),
            hasOlderMessages = false,
            olderMessagesCursor = null,
            status = "Sohbet yükleniyor…",
            busy = false
        )
        refreshSelectedChat()
    }

    fun send(server: SshServerProfile?, text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty()) return
        if (prompt.toByteArray(Charsets.UTF_8).size > 12_000) {
            update(status = "Mesaj 12 KB sınırını aşıyor.", busy = false)
            return
        }
        profile = server
        val chatId = snapshot.selectedChatId
        if (chatId == null) {
            createChat()
            update(status = "Sohbet oluşturuluyor. Mesajı tekrar gönder.", busy = false)
            return
        }
        update(status = "Kalıcı görev kuyruğuna ekleniyor…", busy = true)
        requestApi(
            JSONObject().put("action", "task.submit")
                .put("chat_id", chatId)
                .put("prompt", prompt)
        ) { result ->
            result.onSuccess { response ->
                val task = response.optJSONObject("task")
                val taskId = task?.optString("id")?.takeUnless { it.isNullOrBlank() || it == "null" }
                if (taskId == null) {
                    update(status = "Görev kuyruğa eklenemedi.", busy = false)
                    return@onSuccess
                }
                update(
                    selectedTaskId = taskId,
                    status = "Görev bekliyor. Uygulama kapansa da VM'de devam eder.",
                    busy = true,
                    taskEvents = emptyList(),
                    checkpoints = emptyList()
                )
                eventCursors[taskId] = 0L
                refreshSelectedChat()
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun refreshAgentStatus() {
        if (profile == null) {
            update(agentControlMessage = "Önce bir SSH sunucusu seç.")
            return
        }
        update(agentControlBusy = true, agentControlMessage = "Agent sürümü ve servis durumu sorgulanıyor…")
        requestCommand(
            "/usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py status"
        ) { result ->
            result.onSuccess { response ->
                update(
                    agentRuntimeStatus = parseAgentRuntimeStatus(response),
                    agentControlBusy = false,
                    agentControlMessage = null
                )
            }.onFailure { error ->
                update(
                    agentControlBusy = false,
                    agentControlMessage = friendlyAgentControlError(error)
                )
            }
        }
    }

    fun restartAgent() {
        if (profile == null || snapshot.agentControlBusy) return
        update(agentControlBusy = true, agentControlMessage = "DYSSH AI Agent güvenli şekilde yeniden başlatılıyor…")
        requestCommand(
            "sudo -n /usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py restart-dyssh-agent",
            priority = 0
        ) { result ->
            result.onSuccess { response ->
                update(
                    agentRuntimeStatus = parseAgentRuntimeStatus(response),
                    agentControlBusy = false,
                    agentControlMessage = "DYSSH AI Agent yeniden başlatıldı ve tekrar aktif."
                )
                handler.postDelayed({ refreshAgentStatus() }, 1_000)
            }.onFailure { error ->
                update(
                    agentControlBusy = false,
                    agentControlMessage = friendlyAgentControlError(error)
                )
            }
        }
    }

    fun loadOlderMessages() {
        val chatId = snapshot.selectedChatId ?: return
        val before = snapshot.olderMessagesCursor ?: return
        requestApi(
            JSONObject().put("action", "chat.messages")
                .put("chat_id", chatId)
                .put("before", before)
            .put("limit", 8)
        ) { result ->
            result.onSuccess { response ->
                val page = parseMessages(response.optJSONArray("messages"))
                update(
                    messages = page + snapshot.messages,
                    hasOlderMessages = response.optBoolean("has_more"),
                    olderMessagesCursor = response.longOrNull("before")
                )
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun cancelTask(taskId: String? = null) {
        val targetId = taskId ?: selectedTaskIdOrActive() ?: return
        requestApi(JSONObject().put("action", "task.cancel").put("task_id", targetId)) { result ->
            result.onSuccess {
                update(status = "Görev durduruluyor…", busy = true)
                refreshSelectedChat(showLoading = false)
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun resumeTask(taskId: String? = null) {
        val targetId = taskId ?: selectedTaskIdOrActive() ?: return
        requestApi(JSONObject().put("action", "task.resume").put("task_id", targetId)) { result ->
            result.onSuccess {
                update(
                    selectedTaskId = targetId,
                    status = "Görev son checkpoint'ten devam ediyor…",
                    busy = true,
                    taskEvents = emptyList(),
                    checkpoints = emptyList()
                )
                eventCursors[targetId] = 0L
                refreshSelectedChat(showLoading = false)
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun deleteTask(taskId: String) {
        requestApi(JSONObject().put("action", "task.delete").put("task_id", taskId)) { result ->
            result.onSuccess {
                update(
                    tasks = snapshot.tasks.filterNot { it.id == taskId },
                    messages = snapshot.messages.filterNot { it.taskId == taskId },
                    selectedTaskId = if (snapshot.selectedTaskId == taskId) null else snapshot.selectedTaskId,
                    taskEvents = if (snapshot.selectedTaskId == taskId) emptyList() else snapshot.taskEvents,
                    checkpoints = if (snapshot.selectedTaskId == taskId) emptyList() else snapshot.checkpoints,
                    status = "Görev silindi.",
                    busy = false
                )
                refreshSelectedChat(showLoading = false)
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    fun selectTask(taskId: String) {
        update(selectedTaskId = taskId, taskEvents = emptyList(), checkpoints = emptyList())
        eventCursors[taskId] = 0L
        loadTaskDetails(taskId)
    }

    fun cancel() = cancelTask()

    private fun selectedTaskIdOrActive(): String? =
        snapshot.selectedTaskId
            ?: snapshot.tasks.firstOrNull { it.status in ACTIVE_STATUSES }?.id

    private fun refreshSelectedChat(showLoading: Boolean = true) {
        val chatId = snapshot.selectedChatId ?: return
        if (showLoading) update(status = "Sohbet ve görevler yükleniyor…", busy = snapshot.busy)
        requestApi(JSONObject().put("action", "chat.get").put("chat_id", chatId)) { result ->
            result.onSuccess { response ->
                val tasks = parseTasks(response.optJSONArray("tasks"))
                val selectedTask = snapshot.selectedTaskId
                    ?.takeIf { id -> tasks.any { it.id == id } }
                    ?: tasks.firstOrNull { it.status in ACTIVE_STATUSES }?.id
                val wasBusy = snapshot.busy
                val busy = tasks.any { it.status in ACTIVE_STATUSES }
                update(
                    chats = snapshot.chats.map {
                        if (it.id == chatId) {
                            it.copy(
                                taskCount = tasks.size,
                                activeTaskCount = tasks.count { task -> task.status in ACTIVE_STATUSES },
                                latestTaskStatus = tasks.maxByOrNull { it.createdAt }?.status
                            )
                        } else it
                    },
                    tasks = tasks,
                    selectedTaskId = selectedTask,
                    busy = busy,
                    status = when {
                        busy -> tasks.firstOrNull { it.status in ACTIVE_STATUSES }?.progress ?: "Görev çalışıyor…"
                        wasBusy -> "Görev durumu güncellendi."
                        else -> snapshot.status
                    }
                )
                if (snapshot.messages.isEmpty() || showLoading) loadLatestMessages()
                selectedTask?.let(::loadTaskStatus)
                if (busy) handler.removeCallbacks(refreshRunnable).also {
                    handler.postDelayed(refreshRunnable, POLL_INTERVAL_MS)
                } else handler.removeCallbacks(refreshRunnable)
            }.onFailure { error ->
                update(status = friendlyError(error), busy = false)
            }
        }
    }

    private fun loadLatestMessages() {
        val chatId = snapshot.selectedChatId ?: return
        requestApi(
            JSONObject().put("action", "chat.messages")
                .put("chat_id", chatId)
            .put("limit", 8)
        ) { result ->
            result.onSuccess { response ->
                update(
                    messages = parseMessages(response.optJSONArray("messages")),
                    hasOlderMessages = response.optBoolean("has_more"),
                    olderMessagesCursor = response.longOrNull("before")
                )
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    private fun loadTaskStatus(taskId: String) {
        val cursor = eventCursors[taskId] ?: 0L
        requestApi(
            JSONObject().put("action", "task.status")
                .put("task_id", taskId)
                .put("after", cursor)
        ) { result ->
            result.onSuccess { response ->
                val job = response.optJSONObject("job") ?: return@onSuccess
                val updatedTask = parseTask(job) ?: return@onSuccess
                val current = snapshot.tasks.map { if (it.id == taskId) updatedTask else it }
                val events = parseEvents(response.optJSONArray("events"))
                if (events.isNotEmpty()) {
                    eventCursors[taskId] = events.maxOf { it.id }
                }
                val selected = snapshot.selectedTaskId == taskId
                val terminal = updatedTask.status !in ACTIVE_STATUSES
                update(
                    tasks = current,
                    taskEvents = if (selected) snapshot.taskEvents + events else snapshot.taskEvents,
                    busy = current.any { it.status in ACTIVE_STATUSES },
                    status = if (terminal) updatedTask.progress else snapshot.status
                )
                if (terminal) loadLatestMessages()
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
    }

    private fun loadTaskDetails(taskId: String) {
        requestApi(
            JSONObject().put("action", "task.checkpoints").put("task_id", taskId)
        ) { result ->
            result.onSuccess { response ->
                val items = response.optJSONArray("checkpoints") ?: JSONArray()
                val parsed = (0 until items.length()).mapNotNull { index ->
                    val item = items.optJSONObject(index) ?: return@mapNotNull null
                    AiTaskCheckpoint(
                        id = item.optString("id"),
                        sequence = item.optInt("sequence"),
                        summary = item.optString("summary"),
                        reason = item.optString("reason"),
                        createdAt = item.optString("created_at")
                    )
                }
                update(checkpoints = parsed)
            }.onFailure { error -> update(status = friendlyError(error), busy = false) }
        }
        loadTaskStatus(taskId)
    }

    private fun setSelectedChat(chatId: String) {
        prefs.edit().putString("selected_chat_id", chatId).apply()
    }

    private fun requestApi(
        body: JSONObject,
        completion: (Result<JSONObject>) -> Unit
    ) {
        val encoded = Base64.encodeToString(
            body.toString().toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )
        val action = body.optString("action")
        val priority = if (action in HIGH_PRIORITY_ACTIONS) 0 else 10
        enqueueCommand("python3 /opt/dyssh-ai/agent.py api --request-b64 $encoded", priority, completion)
    }

    private fun requestCommand(
        command: String,
        priority: Int = 10,
        completion: (Result<JSONObject>) -> Unit
    ) {
        enqueueCommand(command, priority, completion)
    }

    private fun enqueueCommand(
        command: String,
        priority: Int,
        completion: (Result<JSONObject>) -> Unit
    ) {
        apiQueue.add(ApiRequest(command, priority, requestSequence++, completion))
        ensureConnected()
        dispatchNextApi()
    }

    private fun ensureConnected() {
        val server = profile ?: run {
            failQueued(IOException("Önce bir SSH sunucusu eklemelisin."))
            return
        }
        val activeManager = manager ?: SshConnectionManager(appContext).also { manager = it }
        if (activeManager.isConnected()) {
            connectionPending = false
            return
        }
        if (!connectionPending) {
            connectionPending = true
            activeManager.connect(server, this)
        }
    }

    private fun dispatchNextApi() {
        if (remoteInFlight || apiQueue.isEmpty()) return
        val activeManager = manager ?: return
        if (!activeManager.isConnected()) {
            ensureConnected()
            return
        }
        val request = apiQueue.poll() ?: return
        remoteInFlight = true
        activeManager.executeCommand(
            request.command,
            timeoutMs = if (
                request.command.endsWith(" restart") ||
                request.command.endsWith(" restart-dyssh-agent") ||
                request.command.endsWith(" restart-zeroclaw")
            ) 60_000 else 30_000,
            maxOutputBytes = 262_144
        ) { result ->
            handler.post {
                remoteInFlight = false
                val parsed = result.mapCatching { output ->
                    val response = JSONObject(output.trim())
                    if (!response.optBoolean("ok")) {
                        throw IOException(response.optString("error", "AI işlemi başarısız oldu."))
                    }
                    response
                }
                request.completion(parsed)
                dispatchNextApi()
            }
        }
    }

    private fun failQueued(error: Throwable) {
        while (apiQueue.isNotEmpty()) {
            apiQueue.poll()?.completion?.invoke(Result.failure(error))
        }
    }

    private fun parseAgentRuntimeStatus(response: JSONObject): AgentRuntimeStatus =
        AgentRuntimeStatus(
            dysshAgentVersion = response.optString("dyssh_agent_version", "Bilinmiyor"),
            dysshAgentSourceRef = response.optString("dyssh_agent_source_ref", "unknown"),
            dysshAgentSourceCommit = response.optString("dyssh_agent_source_commit", "unknown"),
            dysshAgentFingerprint = response.optString("dyssh_agent_fingerprint", ""),
            dysshAgentServiceState = response.optString("dyssh_agent_service_state", "unknown"),
            dysshAgentServiceActive = response.optBoolean("dyssh_agent_service_active"),
            dysshAgentServiceLoaded = response.optBoolean("dyssh_agent_service_loaded"),
            dysshAgentServiceEnabled = response.optString("dyssh_agent_service_enabled", "unknown"),
            dysshAgentPid = response.optLong("dyssh_agent_main_pid"),
            zeroClawVersion = response.optString("zeroclaw_version", "not-installed"),
            zeroClawServiceState = response.optString("zeroclaw_service_state", "unknown"),
            zeroClawServiceActive = response.optBoolean("zeroclaw_service_active"),
            zeroClawServiceEnabled = response.optString("zeroclaw_service_enabled", "unknown"),
            zeroClawSourceCommit = response.optString("zeroclaw_source_commit", "unknown"),
            zeroClawPid = response.optLong("zeroclaw_main_pid"),
            integrationVersion = response.optString("integration_version", "Bilinmiyor")
        )

    private fun friendlyAgentControlError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("No such file", true) ||
                message.contains("can't open file", true) ->
                "Agent kontrol aracı VM'de kurulu değil. zeroclawdyssh kurulum betiğini SSH kullanıcısıyla çalıştır."
            message.contains("password is required", true) ||
                message.contains("not allowed to execute", true) ||
                message.contains("sudoers", true) ->
                "Yeniden başlatma yetkisi kurulu değil. Agent-control kurulum betiğini SSH kullanıcısıyla çalıştır."
            message.contains("SSH", true) || message.contains("disconnected", true) ->
                "SSH bağlantısı yok. Bağlantıyı yenileyip tekrar dene."
            else -> message.take(300).ifBlank { "Agent durumu alınamadı." }
        }
    }

    private fun parseChats(array: JSONArray?): List<AiConversation> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            parseChat(array.optJSONObject(index))
        }
    }

    private fun parseChat(item: JSONObject?): AiConversation? {
        item ?: return null
        val id = item.optString("id").takeUnless { it.isBlank() || it == "null" } ?: return null
        return AiConversation(
            id = id,
            title = item.optString("title", "Sohbet"),
            lastMessage = item.optString("last_message").takeUnless { it.isBlank() || it == "null" },
            taskCount = item.optInt("task_count"),
            activeTaskCount = item.optInt("active_task_count"),
            latestTaskStatus = item.optString("latest_task_status").takeUnless { it.isBlank() || it == "null" }
        )
    }

    private fun parseMessages(array: JSONArray?): List<AiChatMessage> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            AiChatMessage(
                id = item.optString("id"),
                taskId = item.optString("task_id").takeUnless { it.isBlank() || it == "null" },
                role = item.optString("role"),
                content = item.optString("content"),
                truncated = item.optBoolean("truncated"),
                cursor = item.optLong("cursor")
            )
        }
    }

    private fun parseTasks(array: JSONArray?): List<AiTask> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            parseTask(array.optJSONObject(index))
        }
    }

    private fun parseTask(item: JSONObject?): AiTask? {
        item ?: return null
        val id = item.optString("id").takeUnless { it.isBlank() || it == "null" } ?: return null
        return AiTask(
            id = id,
            prompt = item.optString("prompt"),
            status = item.optString("status", "queued"),
            phase = item.optString("phase"),
            progress = item.optString("progress"),
            step = item.optInt("step"),
            checkpointId = item.optString("latest_checkpoint_id")
                .takeUnless { it.isBlank() || it == "null" },
            reply = item.optString("reply", item.optString("reply_preview")),
            createdAt = item.optString("created_at")
        )
    }

    private fun parseEvents(array: JSONArray?): List<AiTaskEvent> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            AiTaskEvent(
                id = item.optLong("id"),
                type = item.optString("type"),
                message = item.optString("message"),
                time = item.optString("time")
            )
        }
    }

    private fun JSONObject.longOrNull(key: String): Long? {
        if (isNull(key)) return null
        return optLong(key).takeIf { it > 0L }
    }

    private fun friendlyError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("timed out", true) || message.contains("zaman aşımı", true) ->
                "SSH isteği zaman aşımına uğradı; VM görevi sürüyor olabilir."
            message.contains("No such file", true) || message.contains("can't open file", true) ->
                "Kalıcı DYSSH AI worker VM'de kurulu değil."
            message.contains("SSH bağlantısı etkin değil", true) ||
                message.contains("disconnected", true) ->
                "SSH bağlantısı kesildi. Bağlantı kurulduğunda yenileyip devam edebilirsin."
            else -> message.take(400).ifBlank { "AI isteği tamamlanamadı." }
        }
    }

    private fun update(
        status: String = snapshot.status,
        busy: Boolean = snapshot.busy,
        chats: List<AiConversation> = snapshot.chats,
        selectedChatId: String? = snapshot.selectedChatId,
        messages: List<AiChatMessage> = snapshot.messages,
        tasks: List<AiTask> = snapshot.tasks,
        selectedTaskId: String? = snapshot.selectedTaskId,
        taskEvents: List<AiTaskEvent> = snapshot.taskEvents,
        checkpoints: List<AiTaskCheckpoint> = snapshot.checkpoints,
        hasOlderMessages: Boolean = snapshot.hasOlderMessages,
        olderMessagesCursor: Long? = snapshot.olderMessagesCursor,
        agentRuntimeStatus: AgentRuntimeStatus? = snapshot.agentRuntimeStatus,
        agentControlBusy: Boolean = snapshot.agentControlBusy,
        agentControlMessage: String? = snapshot.agentControlMessage
    ) {
        snapshot = Snapshot(
            status = status,
            busy = busy,
            chats = chats,
            selectedChatId = selectedChatId,
            messages = messages,
            tasks = tasks,
            selectedTaskId = selectedTaskId,
            taskEvents = taskEvents,
            checkpoints = checkpoints,
            hasOlderMessages = hasOlderMessages,
            olderMessagesCursor = olderMessagesCursor,
            agentRuntimeStatus = agentRuntimeStatus,
            agentControlBusy = agentControlBusy,
            agentControlMessage = agentControlMessage
        )
        changed(snapshot)
    }

    override fun onConnecting() {
        handler.post { update(status = "SSH / Cloudflare bağlantısı kuruluyor…") }
    }

    override fun onConnected() {
        handler.post {
            connectionPending = false
            update(status = "SSH bağlantısı hazır · NIM görev servisine bağlanılıyor")
            dispatchNextApi()
        }
    }

    override fun onDisconnected() {
        handler.post {
            connectionPending = false
            update(
                status = if (snapshot.busy) {
                    "SSH kesildi; VM görevi kalıcı olarak çalışmayı sürdürüyor."
                } else "SSH bağlantısı kesildi."
            )
            if (snapshot.busy) handler.postDelayed(refreshRunnable, POLL_INTERVAL_MS)
        }
    }

    override fun onError(message: String) {
        handler.post {
            connectionPending = false
            val error = IOException(message)
            failQueued(error)
            update(status = friendlyError(error), busy = false)
        }
    }

    override fun onAuthRequired(uri: Uri) {
        handler.post {
            runCatching {
                appContext.startActivity(
                    Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { update(status = "Cloudflare girişi açılamadı: ${it.message}") }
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
        handler.removeCallbacks(refreshRunnable)
        connectionPending = false
        apiQueue.clear()
        manager?.disconnect()
        manager = null
    }

    companion object {
        private const val POLL_INTERVAL_MS = 3_000L
        private val ACTIVE_STATUSES = setOf("queued", "waiting", "running", "resuming")
        private val HIGH_PRIORITY_ACTIONS = setOf(
            "task.submit", "task.cancel", "task.resume", "task.delete",
            "chat.create", "chat.rename", "chat.delete"
        )
    }
}
