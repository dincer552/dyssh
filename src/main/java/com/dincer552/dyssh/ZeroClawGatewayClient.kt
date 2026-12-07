package com.dincer552.dyssh

import com.dincer552.dyssh.security.SecureKeyStorage
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Native DYSSH transport for the ZeroClaw Gateway.
 * The pairing code is fetched over the already-authenticated SSH session;
 * all chat/history operations then use the paired Gateway token over HTTPS/WSS.
 */
class ZeroClawGatewayClient(
    private val secureStorage: SecureKeyStorage,
    private val profileId: String
) {
    companion object {
        const val BASE_URL = "https://zeroclaw.dinceryuksek.com"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val PAIR_COMMAND = "\$HOME/.cargo/bin/zeroclaw gateway get-paircode --new --json"
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null

    fun ensureToken(
        executeSsh: (String, (Result<String>) -> Unit) -> Unit,
        completion: (Result<String>) -> Unit
    ) {
        secureStorage.loadGatewayToken(profileId)?.takeIf { it.isNotBlank() }?.let {
            completion(Result.success(it))
            return
        }
        executeSsh(PAIR_COMMAND) { commandResult ->
            commandResult.fold(
                onSuccess = { output ->
                    val pairingCode = runCatching { JSONObject(output.trim()).optString("pairing_code") }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                    if (pairingCode == null) {
                        completion(Result.failure(IOException("ZeroClaw eşleştirme kodu alınamadı.")))
                        return@fold
                    }
                    val request = Request.Builder()
                        .url("$BASE_URL/pair")
                        .header("X-Pairing-Code", pairingCode)
                        .post("{}".toRequestBody(JSON))
                        .build()
                    http.newCall(request).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            completion(Result.failure(IOException("ZeroClaw eşleştirmesi başarısız: ${e.message}", e)))
                        }

                        override fun onResponse(call: Call, response: Response) {
                            response.use {
                                if (!it.isSuccessful) {
                                    completion(Result.failure(IOException("ZeroClaw eşleştirmesi HTTP ${it.code} döndürdü.")))
                                    return
                                }
                                val paired = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrNull()
                                val token = paired?.optString("token")?.takeIf { value -> value.isNotBlank() }
                                val pairingPersisted = paired != null && paired.optBoolean("paired") && paired.optBoolean("persisted")
                                if (!pairingPersisted || token == null || !secureStorage.storeGatewayToken(profileId, token)) {
                                    completion(Result.failure(IOException("ZeroClaw tokenı Android Keystore ile kaydedilemedi.")))
                                    return
                                }
                                completion(Result.success(token))
                            }
                        }
                    })
                },
                onFailure = { completion(Result.failure(it)) }
            )
        }
    }

    fun open(
        sessionId: String,
        token: String,
        listener: WebSocketListener
    ): WebSocket {
        val encodedSession = URLEncoder.encode(sessionId, Charsets.UTF_8.name())
        val request = Request.Builder()
            .url("$BASE_URL/ws/chat?session_id=$encodedSession&agent=ops")
            .header("Authorization", "Bearer $token")
            .header("Sec-WebSocket-Protocol", "zeroclaw.v1")
            .build()
        return http.newWebSocket(request, listener).also { socket = it }
    }

    fun sendConnectFrame(sessionId: String) {
        socket?.send(JSONObject()
            .put("type", "connect")
            .put("session_id", sessionId)
            .put("device_name", "DYSSH Android")
            .put("capabilities", org.json.JSONArray())
            .toString())
    }

    fun sendMessage(content: String): Boolean =
        socket?.send(JSONObject().put("type", "message").put("content", content).toString()) == true

    /**
     * Upload an image to ZeroClaw's authenticated multimodal upload endpoint.
     * The returned [IMAGE:...] marker is then embedded in the next WS message.
     */
    fun uploadImage(
        imageBytes: ByteArray,
        token: String,
        completion: (Result<String>) -> Unit
    ) {
        val request = Request.Builder()
            .url("$BASE_URL/api/upload?agent=ops")
            .header("Authorization", "Bearer $token")
            .post(imageBytes.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                completion(Result.failure(e))
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val payload = runCatching { JSONObject(it.body?.string().orEmpty()) }.getOrNull()
                    if (!it.isSuccessful) {
                        val message = payload?.optString("message")
                            ?.takeIf(String::isNotBlank)
                            ?: "ZeroClaw resim yükleme HTTP ${it.code} hatası verdi."
                        completion(Result.failure(IOException(message)))
                        return
                    }
                    val marker = payload?.optString("marker")?.takeIf(String::isNotBlank)
                    if (marker == null) {
                        completion(Result.failure(IOException("ZeroClaw resim yükleme yanıtı geçersiz.")))
                    } else {
                        completion(Result.success(marker))
                    }
                }
            }
        })
    }

    fun sendApprovalResponse(requestId: String, decision: String) {
        socket?.send(JSONObject()
            .put("type", "approval_response")
            .put("request_id", requestId)
            .put("decision", decision)
            .toString())
    }

    fun getMessages(sessionId: String, token: String, completion: (Result<JSONObject>) -> Unit) {
        val id = URLEncoder.encode(sessionId, Charsets.UTF_8.name())
        val request = Request.Builder().url("$BASE_URL/api/sessions/$id/messages")
            .header("Authorization", "Bearer $token").get().build()
        http.newCall(request).enqueue(jsonCallback(completion, notFoundAsEmpty = true))
    }

    fun deleteSession(sessionId: String, token: String, completion: (Result<JSONObject>) -> Unit) {
        val id = URLEncoder.encode(sessionId, Charsets.UTF_8.name())
        val request = Request.Builder().url("$BASE_URL/api/sessions/$id")
            .header("Authorization", "Bearer $token").delete().build()
        http.newCall(request).enqueue(jsonCallback(completion, notFoundAsEmpty = true))
    }

    fun abortSession(sessionId: String, token: String, completion: (Result<JSONObject>) -> Unit) {
        val id = URLEncoder.encode(sessionId, Charsets.UTF_8.name())
        val request = Request.Builder().url("$BASE_URL/api/sessions/$id/abort")
            .header("Authorization", "Bearer $token")
            .post("{}".toRequestBody(JSON)).build()
        http.newCall(request).enqueue(jsonCallback(completion))
    }

    private fun jsonCallback(completion: (Result<JSONObject>) -> Unit, notFoundAsEmpty: Boolean = false) = object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            completion(Result.failure(e))
        }
        override fun onResponse(call: Call, response: Response) {
            response.use {
                if (!it.isSuccessful) {
                    if (notFoundAsEmpty && it.code == 404) {
                        completion(Result.success(JSONObject().put("messages", org.json.JSONArray())))
                    } else completion(Result.failure(IOException("ZeroClaw Gateway HTTP ${it.code} döndürdü.")))
                    return
                }
                val body = it.body?.string().orEmpty()
                completion(if (body.isBlank()) Result.success(JSONObject()) else runCatching { JSONObject(body) })
            }
        }
    }

    fun close() {
        socket?.close(1000, "DYSSH session closed")
        socket = null
    }
}
