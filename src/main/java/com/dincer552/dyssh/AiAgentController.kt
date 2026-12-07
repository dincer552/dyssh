package com.dincer552.dyssh

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.dincer552.dyssh.ssh.SshConnectionManager
import com.dincer552.dyssh.ssh.SshServerProfile
import com.dincer552.dyssh.security.SecureKeyStorage
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.util.PriorityQueue
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    val zeroClawServiceLoaded: Boolean,
    val zeroClawServiceEnabled: String,
    val zeroClawSourceCommit: String,
    val zeroClawPid: Long,
    val integrationVersion: String
)

private val SYNTHETIC_AGENT_CONTINUATION_PROMPT = Regex(
    """^Agent exceeded maximum tool iterations \(\d+\)\. Please provide your best answer based on the work completed so far\. Summarize what you accomplished and what remains to be done\.$"""
)

private const val SYNTHETIC_CONTEXT_PLACEHOLDER =
    "[earlier turns omitted to fit the context window]"

internal fun isSyntheticHistoryMessage(role: String, content: String): Boolean {
    if (role != "user") return false
    val normalized = content.trim()
    return SYNTHETIC_AGENT_CONTINUATION_PROMPT.matches(normalized) ||
        normalized == SYNTHETIC_CONTEXT_PLACEHOLDER
}

private fun JSONObject.optLongOrNull(key: String): Long? {
    if (!has(key) || isNull(key)) return null
    return optLong(key).takeIf { it >= 0 }
}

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
        val historyLoading: Boolean = false,
        val agentRuntimeStatus: AgentRuntimeStatus? = null,
        val agentControlBusy: Boolean = false,
        val agentControlMessage: String? = null,
        val gatewayTestBusy: Boolean = false,
        val gatewayTestSuccess: Boolean? = null,
        val gatewayTestMessage: String? = null,
    )

    private data class ApiRequest(
        val command: String,
        val priority: Int,
        val sequence: Long,
        val timeoutMs: Int,
        val completion: (Result<JSONObject>) -> Unit
    )

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("dyssh_ai", Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private var manager: SshConnectionManager? = null
    private var profile: SshServerProfile? = null
    private val secureKeyStorage = SecureKeyStorage(appContext)
    private var gatewayClient: ZeroClawGatewayClient? = null
    private var gatewayProfileId: String? = null
    private var gatewayToken: String? = null
    private var gatewaySessionId: String? = null
    private var gatewaySocketConnected = false
    private var gatewayConnecting = false
    private val gatewayConnectCallbacks = mutableListOf<(Result<String>) -> Unit>()
    private var pendingGatewayTaskId: String? = null
    private var gatewayStreamingAnswer = StringBuilder()
    private var connectionPending = false
    private var remoteInFlight = false
    private val apiQueue = PriorityQueue<ApiRequest>(
        compareBy<ApiRequest> { it.priority }.thenBy { it.sequence }
    )
    private var requestSequence = 0L
    private var messageSequence = 0L
    private var conversationLoadGeneration = 0L
    private var snapshot = Snapshot(
        chats = readChats(),
        selectedChatId = prefs.getString("selected_chat_id", null),
        gatewayTestSuccess = if (prefs.contains(LAST_GATEWAY_TEST_SUCCESS_KEY)) prefs.getBoolean(LAST_GATEWAY_TEST_SUCCESS_KEY, false) else null,
        gatewayTestMessage = prefs.getString(LAST_GATEWAY_TEST_MESSAGE_KEY, null),
    )

    fun snapshot() = snapshot

    fun resume(server: SshServerProfile?) {
        profile = server
        if (server == null) {
            update(status = "Önce bir SSH sunucusu ekle.", busy = false)
            return
        }
        refreshChats()
        refreshAgentStatus()
        refreshGatewayStatus()
    }

    fun refreshChats() {
        val chats = readChats()
        if (chats.isEmpty()) {
            createChat()
            return
        }
        val selectedId = chats.firstOrNull { it.id == snapshot.selectedChatId }?.id ?: chats.first().id
        setSelectedChat(selectedId)
        update(chats = chats, selectedChatId = selectedId, status = "Tasklar yükleniyor…")
        refreshChatPreviews(chats)
        loadConversation(selectedId)
    }

    private fun resetGatewayForChatSwitch() {
        conversationLoadGeneration++
        gatewayClient?.close()
        gatewaySocketConnected = false
        gatewayConnecting = false
        gatewaySessionId = null
        gatewayConnectCallbacks.clear()
        pendingGatewayTaskId = null
        gatewayStreamingAnswer = StringBuilder()
    }

    fun createChat() {
        resetGatewayForChatSwitch()
        val chat = AiConversation(
            id = UUID.randomUUID().toString(),
            title = "Yeni task",
            lastMessage = null,
            taskCount = 0,
            activeTaskCount = 0
        )
        val chats = listOf(chat) + readChats()
        writeChats(chats)
        setSelectedChat(chat.id)
        update(
            chats = chats,
            selectedChatId = chat.id,
            messages = emptyList(),
            tasks = emptyList(),
            selectedTaskId = null,
            taskEvents = emptyList(),
            checkpoints = emptyList(),
            hasOlderMessages = false,
            olderMessagesCursor = null,
            historyLoading = false,
            status = "Yeni ZeroClaw task hazır.",
            busy = false
        )
    }

    fun renameChat(title: String) {
        val chatId = snapshot.selectedChatId ?: return
        val cleaned = title.trim().take(80).ifBlank { "Task" }
        val chats = snapshot.chats.map { if (it.id == chatId) it.copy(title = cleaned) else it }
        writeChats(chats)
        update(chats = chats, status = "Task adı güncellendi.")
    }

    fun deleteChat() {
        snapshot.selectedChatId?.let { deleteChat(it) }
    }

    fun deleteChat(chatId: String) {
        if (snapshot.chats.none { it.id == chatId }) return
        val deletingSelected = chatId == snapshot.selectedChatId
        update(status = "Task ZeroClaw VM geçmişinden siliniyor…", busy = true)
        ensureGatewayToken { result ->
            result.onSuccess { token ->
                if (deletingSelected) {
                    gatewayClient?.close()
                    gatewaySocketConnected = false
                    gatewayConnecting = false
                    gatewaySessionId = null
                    gatewayConnectCallbacks.clear()
                }
                gatewayClient?.deleteSession(chatId, token) { deleted ->
                    handler.post {
                        deleted.onSuccess {
                            val remaining = snapshot.chats.filterNot { it.id == chatId }
                            writeChats(remaining)
                            if (deletingSelected) {
                                prefs.edit().remove("selected_chat_id").apply()
                                update(
                                    chats = remaining,
                                    selectedChatId = null,
                                    messages = emptyList(),
                                    tasks = emptyList(),
                                    selectedTaskId = null,
                                    taskEvents = emptyList(),
                                    checkpoints = emptyList(),
                                    hasOlderMessages = false,
                                    olderMessagesCursor = null,
                                    historyLoading = false,
                                    status = "Task hem DYSSH listesinden hem ZeroClaw VM'den silindi.",
                                    busy = false
                                )
                                if (remaining.isNotEmpty()) {
                                    selectChat(remaining.first().id)
                                } else {
                                    createChat()
                                }
                            } else {
                                update(
                                    chats = remaining,
                                    status = "Task hem DYSSH listesinden hem ZeroClaw VM'den silindi.",
                                    busy = false
                                )
                            }
                        }.onFailure { error ->
                            update(status = friendlyError(error), busy = false)
                        }
                    }
                }
            }.onFailure { error ->
                update(status = friendlyError(error), busy = false)
            }
        }
    }

    fun selectChat(chatId: String) {
        if (chatId == snapshot.selectedChatId) return
        if (!snapshot.chats.any { it.id == chatId }) return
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
            status = "ZeroClaw taskı yükleniyor…",
            busy = false
        )
        loadConversation(chatId)
    }

    fun send(server: SshServerProfile?, text: String, imageUris: List<Uri> = emptyList()) {
        val prompt = text.trim()
        if ((prompt.isEmpty() && imageUris.isEmpty()) || snapshot.busy) return
        if (prompt.toByteArray(Charsets.UTF_8).size > MAX_PROMPT_BYTES) {
            update(status = "Mesaj 10 KB sınırını aşıyor.", busy = false)
            return
        }
        val chatId = snapshot.selectedChatId ?: run { createChat(); return }
        update(taskEvents = emptyList())
        profile = server ?: profile
        val taskId = UUID.randomUUID().toString()
        val displayPrompt = buildString {
            if (prompt.isNotBlank()) append(prompt)
            if (imageUris.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("📎 ${imageUris.size} resim eklendi")
            }
        }
        val userMessage = AiChatMessage(
            UUID.randomUUID().toString(), taskId, "user", displayPrompt, false, ++messageSequence
        )
        update(
            messages = snapshot.messages + userMessage,
            tasks = snapshot.tasks + AiTask(
                taskId, displayPrompt, "running", "ZeroClaw",
                "ZeroClaw WebSocket yanıtı bekleniyor…", 1, null, "", ""
            ),
            selectedTaskId = taskId,
            taskEvents = emptyList(),
            checkpoints = emptyList(),
            status = if (imageUris.isEmpty()) "ZeroClaw WebSocket üzerinden NVIDIA NIM'e bağlanıyor…"
                else "Resimler ZeroClaw'a yükleniyor…",
            busy = true
        )
        pendingGatewayTaskId = taskId
        gatewayStreamingAnswer = StringBuilder()
        ensureGatewayConnected(chatId) { result ->
            result.onSuccess {
                if (snapshot.selectedChatId != chatId || gatewaySessionId != chatId) return@onSuccess
                if (imageUris.isNotEmpty()) {
                    val token = gatewayToken
                    if (token.isNullOrBlank()) {
                        pendingGatewayTaskId = null
                        update(status = "Resim yüklemek için ZeroClaw oturum anahtarı bulunamadı.", busy = false)
                    } else {
                        uploadImagesAndSend(chatId, prompt, imageUris, token)
                    }
                } else if (gatewayClient?.sendMessage(prompt) != true) {
                    pendingGatewayTaskId = null
                    update(status = "ZeroClaw WebSocket mesajı gönderilemedi.", busy = false)
                } else {
                    update(status = "ZeroClaw görev üzerinde çalışıyor…", busy = true)
                }
            }.onFailure { error ->
                pendingGatewayTaskId = null
                update(
                    tasks = snapshot.tasks.filterNot { it.id == taskId },
                    selectedTaskId = null,
                    status = friendlyError(error),
                    busy = false
                )
            }
        }
    }

    private fun uploadImagesAndSend(chatId: String, prompt: String, imageUris: List<Uri>, token: String) {
        val client = gatewayClient
        if (client == null) {
            pendingGatewayTaskId = null
            update(status = "ZeroClaw bağlantısı resim yükleme sırasında kapandı.", busy = false)
            return
        }

        fun fail(error: Throwable) {
            if (snapshot.selectedChatId != chatId || gatewaySessionId != chatId) return
            pendingGatewayTaskId = null
            update(status = "Resim ZeroClaw'a yüklenemedi: ${error.message ?: "bilinmeyen hata"}", busy = false)
        }

        fun uploadAt(index: Int, markers: List<String>) {
            if (snapshot.selectedChatId != chatId || gatewaySessionId != chatId) return
            if (index >= imageUris.size) {
                val wireContent = listOf(prompt, markers.joinToString("\n"))
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                if (client.sendMessage(wireContent)) {
                    update(status = "Resimler eklendi; ZeroClaw görev üzerinde çalışıyor…", busy = true)
                } else {
                    fail(IOException("ZeroClaw WebSocket mesajı gönderilemedi."))
                }
                return
            }

            val uri = imageUris[index]
            Thread({
                val bytesResult = runCatching {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: throw IOException("Seçilen resim okunamadı.")
                    input.use { stream ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8 * 1024)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            if (output.size() + count > MAX_IMAGE_UPLOAD_BYTES) {
                                throw IOException("Bir resim 20 MB sınırını aşıyor.")
                            }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    }.also { data ->
                        if (data.isEmpty()) throw IOException("Seçilen resim boş.")
                    }
                }
                handler.post {
                    bytesResult.fold(
                        onSuccess = { bytes ->
                            client.uploadImage(bytes, token) { uploadResult ->
                                handler.post {
                                    if (snapshot.selectedChatId != chatId || gatewaySessionId != chatId) return@post
                                    uploadResult.fold(
                                        onSuccess = { marker -> uploadAt(index + 1, markers + marker) },
                                        onFailure = ::fail
                                    )
                                }
                            }
                        },
                        onFailure = ::fail
                    )
                }
            }, "DYSSH-ImageUpload").start()
        }

        uploadAt(0, emptyList())
    }

    fun refreshAgentStatus() {
        if (profile == null) {
            update(agentControlMessage = "Önce bir SSH sunucusu seç.")
            return
        }
        update(agentControlBusy = true, agentControlMessage = "ZeroClaw sürümü ve servis durumu sorgulanıyor…")
        requestCommand("/usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py status", timeoutMs = 30_000) { result ->
            result.onSuccess { response ->
                update(
                    agentRuntimeStatus = parseAgentRuntimeStatus(response),
                    agentControlBusy = false,
                    agentControlMessage = null
                )
            }.onFailure { error ->
                update(agentControlBusy = false, agentControlMessage = friendlyAgentControlError(error))
            }
        }
    }

    fun refreshGatewayStatus() {
        update(gatewayTestSuccess=null, gatewayTestMessage="Native ZeroClaw WebSocket bağlantısı kullanılıyor.")
    }
    fun testGatewayConnection() {
        val chatId=snapshot.selectedChatId ?: return
        update(gatewayTestBusy=true,gatewayTestSuccess=null,gatewayTestMessage="WebSocket bağlantısı deneniyor…")
        ensureGatewayConnected(chatId){ result ->
            result.onSuccess { update(gatewayTestBusy=false,gatewayTestSuccess=true,gatewayTestMessage="ZeroClaw WebSocket bağlantısı kuruldu.") }
                .onFailure { error -> update(gatewayTestBusy=false,gatewayTestSuccess=false,gatewayTestMessage=friendlyError(error)) }
        }
    }

    fun restartAgent() {
        if (profile == null || snapshot.agentControlBusy) return
        update(agentControlBusy = true, agentControlMessage = "ZeroClaw yeniden başlatılıyor…")
        requestCommand(
            "sudo -n /usr/bin/python3 /usr/local/libexec/dyssh-zeroclaw-agent-control.py restart-zeroclaw",
            priority = 0,
            timeoutMs = 60_000
        ) { result ->
            result.onSuccess { response ->
                update(
                    agentRuntimeStatus = parseAgentRuntimeStatus(response),
                    agentControlBusy = false,
                    agentControlMessage = "ZeroClaw yeniden başlatıldı ve aktif."
                )
                handler.postDelayed({ refreshAgentStatus() }, 1_000)
            }.onFailure { error ->
                update(agentControlBusy = false, agentControlMessage = friendlyAgentControlError(error))
            }
        }
    }

    fun loadOlderMessages() {
        update(hasOlderMessages=false,olderMessagesCursor=null,historyLoading=false,status="ZeroClaw sohbet geçmişi tek istekte yüklendi.")
    }

    fun cancelTask(taskId: String? = null) {
        val chatId=snapshot.selectedChatId ?: return
        ensureGatewayToken { result ->
            result.onSuccess { token ->
                gatewayClient?.abortSession(chatId,token){ aborted ->
                    handler.post { aborted.onSuccess {
                        update(status="ZeroClaw görevi durdurma isteği gönderildi.",busy=false);pendingGatewayTaskId=null
                    }.onFailure { error -> update(status=friendlyError(error),busy=snapshot.busy) } }
                }
            }.onFailure { error -> update(status=friendlyError(error),busy=snapshot.busy) }
        }
    }

    fun resumeTask(taskId: String? = null) {
        update(status = "Tamamlanan istek yeniden başlatılamaz; yeni mesaj gönder.", busy = false)
    }

    fun deleteTask(taskId: String) {
        update(status = "Geçmiş, Task sil seçeneğiyle silinir.")
    }

    fun selectTask(taskId: String) {
        update(selectedTaskId = taskId, taskEvents = emptyList(), checkpoints = emptyList())
    }

    fun cancel() = cancelTask()

    private fun refreshChatPreviews(chats: List<AiConversation>) {
        if (chats.isEmpty()) return
        ensureGatewayToken { tokenResult ->
            tokenResult.onSuccess { token ->
                chats.forEach { chat ->
                    gatewayClient?.getMessages(chat.id, token) { response ->
                        handler.post {
                            response.onSuccess { json ->
                                val messages = parseHistory(json.optJSONArray("messages"))
                                val firstPrompt = messages.firstOrNull { it.role == "user" }?.content.orEmpty()
                                val preview = messages.lastOrNull { it.content.isNotBlank() }?.content.orEmpty()
                                val updated = snapshot.chats.map { current ->
                                    if (current.id == chat.id) current.copy(
                                        title = if (current.title == "Yeni task" && firstPrompt.isNotBlank()) firstPrompt.take(48) else current.title,
                                        lastMessage = preview.ifBlank { firstPrompt },
                                        taskCount = messages.count { it.role == "user" }
                                    ) else current
                                }
                                writeChats(updated)
                                update(chats = updated)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadConversation(chatId: String) {
        resetGatewayForChatSwitch()
        val loadGeneration = conversationLoadGeneration
        update(historyLoading=true,status="ZeroClaw sohbet geçmişi yükleniyor…")
        ensureGatewayToken { result ->
            result.onSuccess { token ->
                gatewayClient?.getMessages(chatId,token){ response ->
                    handler.post {
                        if (loadGeneration != conversationLoadGeneration || snapshot.selectedChatId != chatId) return@post
                        response.onSuccess { json ->
                        val messages = parseHistory(json.optJSONArray("messages"))
                        val tasks = buildTasks(messages)
                        val firstPrompt = messages.firstOrNull { it.role == "user" }?.content.orEmpty()
                        val preview = messages.lastOrNull { it.content.isNotBlank() }?.content
                            ?: firstPrompt
                        val chats = snapshot.chats.map {
                            if (it.id == chatId) it.copy(
                                title = if (it.title == "Yeni task" && firstPrompt.isNotBlank()) firstPrompt.take(48) else it.title,
                                lastMessage = preview,
                                taskCount = messages.count { message -> message.role == "user" },
                                activeTaskCount = 0,
                                latestTaskStatus = if (tasks.isNotEmpty()) "completed" else null
                            ) else it
                        }
                        writeChats(chats)
                        update(chats=chats,messages=messages,tasks=tasks,selectedTaskId=tasks.lastOrNull()?.id,
                            taskEvents=emptyList(),checkpoints=emptyList(),hasOlderMessages=false,olderMessagesCursor=null,
                            historyLoading=false,status="ZeroClaw task hazır · Native WebSocket",busy=false)
                    }.onFailure{error->update(historyLoading=false,status=friendlyError(error),busy=false)}
                    }
                }
            }.onFailure{error->
                if (loadGeneration == conversationLoadGeneration && snapshot.selectedChatId == chatId) {
                    update(historyLoading=false,status=friendlyError(error),busy=false)
                }
            }
        }
    }

    private fun ensureGatewayToken(completion:(Result<String>)->Unit) {
        val server=profile ?: run{completion(Result.failure(IOException("Önce bir SSH sunucusu seç.")));return}
        if(gatewayClient==null || gatewayProfileId!=server.id){
            gatewayClient?.close();gatewayClient=ZeroClawGatewayClient(secureKeyStorage,server.id)
            gatewayProfileId=server.id;gatewayToken=null;gatewaySessionId=null;gatewaySocketConnected=false
        }
        gatewayClient!!.ensureToken(
            executeSsh={command,callback->requestCommand(command,timeoutMs=30_000){result->callback(result.map{it.toString()})}},
            completion={result->handler.post{result.onSuccess{token->gatewayToken=token;completion(Result.success(token))}.onFailure{completion(Result.failure(it))}}}
        )
    }

    private fun ensureGatewayConnected(sessionId:String,completion:(Result<String>)->Unit) {
        if(gatewaySocketConnected && gatewaySessionId==sessionId && !gatewayToken.isNullOrBlank()){completion(Result.success(gatewayToken!!));return}
        if(gatewayConnecting && gatewaySessionId==sessionId){gatewayConnectCallbacks+=completion;return}
        gatewayClient?.close();gatewaySocketConnected=false;gatewaySessionId=sessionId;gatewayConnecting=true
        gatewayConnectCallbacks.clear();gatewayConnectCallbacks+=completion
        ensureGatewayToken { tokenResult ->
            tokenResult.onSuccess { token ->
                if (gatewaySessionId != sessionId || snapshot.selectedChatId != sessionId) return@onSuccess
                val client=gatewayClient
                if(client==null){finishGatewayConnect(Result.failure(IOException("ZeroClaw istemcisi oluşturulamadı.")));return@onSuccess}
                client.open(sessionId,token,object:WebSocketListener(){
                    override fun onOpen(webSocket:WebSocket,response:Response){
                        if (gatewaySessionId != sessionId || snapshot.selectedChatId != sessionId) {
                            webSocket.close(1000, "Stale DYSSH session")
                            return
                        }
                        client.sendConnectFrame(sessionId)
                        handler.post{
                            if (gatewaySessionId != sessionId || snapshot.selectedChatId != sessionId) return@post
                            gatewaySocketConnected=true;gatewayConnecting=false;finishGatewayConnect(Result.success(token));update(status="ZeroClaw WebSocket bağlı.")
                        }
                    }
                    override fun onMessage(webSocket:WebSocket,text:String){handler.post{
                        if (gatewaySessionId == sessionId && snapshot.selectedChatId == sessionId) handleGatewayFrame(sessionId,text)
                    }}
                    override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){
                        handler.post{
                            if (gatewaySessionId != sessionId || snapshot.selectedChatId != sessionId) return@post
                            gatewaySocketConnected=false;gatewayConnecting=false;finishGatewayConnect(Result.failure(IOException("ZeroClaw WebSocket bağlantısı başarısız: "+(t.message?:"bilinmeyen hata"),t)));update(status=friendlyError(t),busy=false)
                        }
                    }
                    override fun onClosed(webSocket:WebSocket,code:Int,reason:String){
                        handler.post{if(gatewaySessionId==sessionId && snapshot.selectedChatId==sessionId){gatewaySocketConnected=false;update(status="ZeroClaw WebSocket bağlantısı kapandı.")}}
                    }
                })
            }.onFailure{error->
                if (gatewaySessionId == sessionId && snapshot.selectedChatId == sessionId) finishGatewayConnect(Result.failure(error))
            }
        }
    }

    private fun finishGatewayConnect(result:Result<String>){
        gatewayConnecting = false
        val callbacks=gatewayConnectCallbacks.toList();gatewayConnectCallbacks.clear();callbacks.forEach{it(result)}
    }

    private fun appendGatewayEvent(type: String, message: String) {
        val event = AiTaskEvent(
            id = System.nanoTime(),
            type = type,
            message = message.take(500),
            time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        )
        update(taskEvents = (snapshot.taskEvents + event).takeLast(80))
    }

    private fun handleGatewayFrame(sessionId: String, raw:String){
        if (gatewaySessionId != sessionId || snapshot.selectedChatId != sessionId) return
        val frame=runCatching{JSONObject(raw)}.getOrNull()?:return
        when(frame.optString("type")){
            "session_start","connected"->{
                appendGatewayEvent(frame.optString("type"), "WebSocket oturumu hazır")
                update(status="ZeroClaw WebSocket hazır.",busy=snapshot.busy)
            }
            "chunk"->{
                val content=frame.optString("content")
                gatewayStreamingAnswer.append(content)
                appendGatewayEvent("chunk", if(content.isBlank()) "Yanıt akışı güncellendi" else content)
                update(tasks=snapshot.tasks.map{if(it.id==pendingGatewayTaskId)it.copy(progress="ZeroClaw yanıtı hazırlanıyor…",reply=gatewayStreamingAnswer.toString())else it})
            }
            "thinking"->{
                appendGatewayEvent("thinking", frame.optString("content").ifBlank{"ZeroClaw düşünüyor"})
                update(status="ZeroClaw düşünüyor…",busy=true)
            }
            "tool_call"->{
                val tool=frame.optString("name").ifBlank{"araç"}
                val detail=frame.optString("arguments").takeIf{it.isNotBlank()} ?: frame.optString("input")
                appendGatewayEvent("tool_call", if(detail.isNullOrBlank()) "Araç başlatıldı: $tool" else "$tool · $detail")
                update(tasks=snapshot.tasks.map{if(it.id==pendingGatewayTaskId)it.copy(progress="Çalışıyor: "+tool)else it})
            }
            "tool_result"->{
                val tool=frame.optString("name").ifBlank{"araç"}
                val result=frame.optString("result").ifBlank{frame.optString("content")}
                appendGatewayEvent("tool_result", if(result.isBlank()) "Araç tamamlandı: $tool" else "$tool · $result")
                update(tasks=snapshot.tasks.map{if(it.id==pendingGatewayTaskId)it.copy(progress="Tamamlandı: "+tool)else it})
            }
            "message","done"->{
                appendGatewayEvent(frame.optString("type"), "ZeroClaw yanıtı tamamladı")
                val taskId=pendingGatewayTaskId?:return;if(!snapshot.busy)return
                val answer=frame.optString("full_response").ifBlank{frame.optString("content")}.ifBlank{gatewayStreamingAnswer.toString()}.trim()
                if(answer.isBlank())return
                val assistant=AiChatMessage(UUID.randomUUID().toString(),taskId,"assistant",answer,false,++messageSequence)
                val completed=snapshot.tasks.map{if(it.id==taskId)it.copy(status="completed",phase="complete",progress="ZeroClaw yanıtladı",step=1,reply=answer)else it}
                val chatId=snapshot.selectedChatId
                if(chatId!=null)update(chats=refreshChatMetadata(chatId,snapshot.tasks.firstOrNull{it.id==taskId}?.prompt.orEmpty(),answer,completed.size),
                    messages=snapshot.messages+assistant,tasks=completed,status="ZeroClaw yanıt verdi.",busy=false)
                pendingGatewayTaskId=null;gatewayStreamingAnswer=StringBuilder()
            }
            "error"->{
                val error=frame.optString("message").ifBlank{"ZeroClaw isteği başarısız oldu."}
                appendGatewayEvent("error", error)
                update(status=error.take(240),busy=false);pendingGatewayTaskId=null
            }
            "aborted"->{
                appendGatewayEvent("aborted", "ZeroClaw oturumu durduruldu")
                update(status="ZeroClaw görevi durduruldu.",busy=false);pendingGatewayTaskId=null
            }
            else -> appendGatewayEvent(frame.optString("type").ifBlank{"unknown"}, frame.toString())
        }
    }

    private fun isHistoryPagingUnsupported(error: Throwable): Boolean {
        val message = error.message.orEmpty()
        return message.contains("unrecognized arguments", true) ||
            message.contains("unknown option", true) ||
            message.contains("unexpected argument", true)
    }

    private fun parseHistory(array: JSONArray?): List<AiChatMessage> {
        if (array == null) return emptyList()
        val result = mutableListOf<AiChatMessage>()
        var turnId: String? = null
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val role = item.optString("role")
            val content = item.optString("content").ifBlank { item.optString("text") }
            if (role !in setOf("user", "assistant") || content.isBlank()) continue
            // ZeroClaw's tool-iteration fallback is an internal continuation instruction, not a user turn.
            if (isSyntheticHistoryMessage(role, content)) continue
            if (role == "user") turnId = UUID.randomUUID().toString()
            result += AiChatMessage(
                id = UUID.randomUUID().toString(),
                taskId = turnId,
                role = role,
                content = content,
                truncated = false,
                cursor = ++messageSequence
            )
        }
        return result
    }

    private fun buildTasks(messages: List<AiChatMessage>): List<AiTask> {
        val grouped = messages.filter { it.role == "user" }.map { user ->
            val reply = messages.firstOrNull { it.taskId == user.taskId && it.role == "assistant" }?.content.orEmpty()
            AiTask(
                id = user.taskId ?: user.id,
                prompt = user.content,
                status = if (reply.isBlank()) "failed" else "completed",
                phase = if (reply.isBlank()) "failed" else "complete",
                progress = if (reply.isBlank()) "Yanıt bulunamadı" else "ZeroClaw yanıtladı",
                step = 1,
                checkpointId = null,
                reply = reply,
                createdAt = ""
            )
        }
        return grouped
    }

    private fun refreshChatMetadata(chatId: String, prompt: String, answer: String, count: Int): List<AiConversation> {
        val chats = snapshot.chats.map {
            if (it.id == chatId) it.copy(
                lastMessage = answer,
                taskCount = count,
                activeTaskCount = 0,
                latestTaskStatus = "completed"
            ) else it
        }
        writeChats(chats)
        return chats
    }

    private fun readChats(): List<AiConversation> {
        val raw = prefs.getString(CHATS_KEY, null) ?: return emptyList()
        return runCatching {
            val items = JSONArray(raw)
            (0 until items.length()).mapNotNull { index ->
                val item = items.optJSONObject(index) ?: return@mapNotNull null
                val id = item.optString("id").takeIf { it.matches(UUID_PATTERN) } ?: return@mapNotNull null
                AiConversation(
                    id = id,
                    title = item.optString("title", "Task").take(80),
                    lastMessage = item.optString("last_message").takeIf { it.isNotBlank() },
                    taskCount = item.optInt("task_count", 0),
                    activeTaskCount = 0
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun writeChats(chats: List<AiConversation>) {
        val items = JSONArray()
        chats.forEach { chat ->
            items.put(JSONObject()
                .put("id", chat.id)
                .put("title", chat.title)
                .put("last_message", chat.lastMessage.orEmpty())
                .put("task_count", chat.taskCount))
        }
        prefs.edit().putString(CHATS_KEY, items.toString()).apply()
    }

    private fun setSelectedChat(chatId: String) {
        prefs.edit().putString("selected_chat_id", chatId).apply()
    }

    private fun requestCommand(
        command: String,
        priority: Int = 10,
        timeoutMs: Int = RESPONSE_TIMEOUT_MS,
        completion: (Result<JSONObject>) -> Unit
    ) {
        apiQueue.add(ApiRequest(command, priority, requestSequence++, timeoutMs, completion))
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
            timeoutMs = request.timeoutMs,
            maxOutputBytes = 262_144
        ) { result ->
            handler.post {
                remoteInFlight = false
                val parsed = result.mapCatching { output ->
                    val response = JSONObject(output.trim())
                    if (response.has("ok") && !response.optBoolean("ok")) {
                        throw IOException(response.optString("error", "ZeroClaw işlemi başarısız oldu."))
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
            dysshAgentVersion = "Kaldırılacak",
            dysshAgentSourceRef = "ZeroClaw kullanılacak",
            dysshAgentSourceCommit = "unknown",
            dysshAgentFingerprint = "",
            dysshAgentServiceState = response.optString("dyssh_agent_service_state", "inactive"),
            dysshAgentServiceActive = false,
            dysshAgentServiceLoaded = response.optBoolean("dyssh_agent_service_loaded"),
            dysshAgentServiceEnabled = response.optString("dyssh_agent_service_enabled", "disabled"),
            dysshAgentPid = 0L,
            zeroClawVersion = response.optString("zeroclaw_version", "not-installed"),
            zeroClawServiceState = response.optString("zeroclaw_service_state", "unknown"),
            zeroClawServiceActive = response.optBoolean("zeroclaw_service_active"),
            zeroClawServiceLoaded = response.optBoolean("zeroclaw_service_loaded"),
            zeroClawServiceEnabled = response.optString("zeroclaw_service_enabled", "unknown"),
            zeroClawSourceCommit = response.optString("zeroclaw_source_commit", "unknown"),
            zeroClawPid = response.optLong("zeroclaw_main_pid"),
            integrationVersion = response.optString("integration_version", "Bilinmiyor")
        )

    private fun friendlyAgentControlError(error: Throwable): String = friendlyError(error)

    private fun friendlyError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("timed out", true) || message.contains("zaman aşımı", true) ->
                "ZeroClaw yanıtı zaman aşımına uğradı; daha kısa mesajla tekrar dene."
            message.contains("No such file", true) || message.contains("can't open file", true) ->
                "ZeroClaw köprüsü VM'de kurulu değil. Updater sürümünü kontrol et."
            message.contains("SSH bağlantısı etkin değil", true) || message.contains("disconnected", true) ->
                "SSH bağlantısı kesildi. Bağlantıyı yenileyip tekrar dene."
            else -> message.take(300).ifBlank { "ZeroClaw isteği tamamlanamadı." }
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
        historyLoading: Boolean = snapshot.historyLoading,
        agentRuntimeStatus: AgentRuntimeStatus? = snapshot.agentRuntimeStatus,
        agentControlBusy: Boolean = snapshot.agentControlBusy,
        agentControlMessage: String? = snapshot.agentControlMessage,
        gatewayTestBusy: Boolean = snapshot.gatewayTestBusy,
        gatewayTestSuccess: Boolean? = snapshot.gatewayTestSuccess,
        gatewayTestMessage: String? = snapshot.gatewayTestMessage,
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
            historyLoading = historyLoading,
            agentRuntimeStatus = agentRuntimeStatus,
            agentControlBusy = agentControlBusy,
            agentControlMessage = agentControlMessage,
            gatewayTestBusy = gatewayTestBusy,
            gatewayTestSuccess = gatewayTestSuccess,
            gatewayTestMessage = gatewayTestMessage,
        )
        changed(snapshot)
    }

    override fun onConnecting() {
        handler.post { update(status = "SSH / Cloudflare bağlantısı kuruluyor…") }
    }

    override fun onConnected() {
        handler.post {
            connectionPending = false
            update(status = "SSH hazır · ZeroClaw ops agent kullanılacak")
            dispatchNextApi()
        }
    }

    override fun onDisconnected() {
        handler.post {
            connectionPending = false
            update(status = if (snapshot.busy) {
                "SSH kesildi; yanıt tamamlanmamış olabilir. Durumu kontrol edip gerekirse yeniden gönder."
            } else "SSH bağlantısı kesildi.")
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
        conversationLoadGeneration++
        gatewayClient?.close()
        gatewaySocketConnected = false
        gatewayConnecting = false
        gatewayConnectCallbacks.clear()
        connectionPending = false
        apiQueue.clear()
        manager?.disconnect()
        manager = null
    }

    companion object {
        private const val MAX_PROMPT_BYTES = 10_000
        private const val MAX_IMAGE_UPLOAD_BYTES = 20 * 1024 * 1024
        private const val HISTORY_PAGE_SIZE = 12
        private const val RESPONSE_TIMEOUT_MS = 300_000
        private const val CHATS_KEY = "zeroclaw_chat_metadata"
        private const val LAST_GATEWAY_TEST_SUCCESS_KEY = "zeroclaw_gateway_last_test_success"
        private const val LAST_GATEWAY_TEST_MESSAGE_KEY = "zeroclaw_gateway_last_test_message"
        private val UUID_PATTERN = Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
