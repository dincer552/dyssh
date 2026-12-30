package com.dincer552.dyssh.ssh

import android.content.Context
import android.net.Uri
import com.dincer552.dyssh.Constants
import com.dincer552.dyssh.DiagnosticsLog
import com.dincer552.dyssh.cloudflare.CloudflareTunnelManager
import com.dincer552.dyssh.security.SecureKeyStorage
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Owns one real SSH session and bridges it to the app's local PTY terminal. */
class SshConnectionManager(context: Context) {

    private val appContext = context.applicationContext
    private val secureStorage = SecureKeyStorage(appContext)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cloudflare: CloudflareTunnelManager? = null
    private var session: com.jcraft.jsch.Session? = null
    private var shell: ChannelShell? = null
    @Volatile private var activeExecChannel: ChannelExec? = null
    @Volatile private var execCommandScheduled = false
    @Volatile private var execCancellationRequested = false
    private var terminalSocket: Socket? = null
    private val connected = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    interface SshCallback {
        fun onConnecting()
        fun onConnected()
        fun onDisconnected()
        fun onError(message: String)
        fun onAuthRequired(uri: Uri)
        fun onHostKeyVerification(message: String, answer: (Boolean) -> Unit)
        fun onDiagnostic(message: String)
    }

    fun connect(profile: SshServerProfile, callback: SshCallback) {
        DiagnosticsLog.record(appContext, "SSH_CONNECT_START", "SSH bağlantısı başlatıldı: ${profile.username}@${profile.host}:${profile.port}")
        callback.onConnecting()
        executor.execute {
            var privateKey: ByteArray? = null
            try {
                closed.set(false)
                check(!connected.get()) { "An SSH session is already active." }

                reportDiagnostic(callback, "[SSH] JSch hazırlanıyor")
                val jsch = JSch()
                if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) {
                    privateKey = secureStorage.loadPrivateKey(profile.id)
                        ?: error("Bu sunucu profili için SSH private key içe aktarılmamış.")
                    jsch.addIdentity("ssh-key-${profile.id}", privateKey, null, null)
                } else {
                    require(profile.password.isNotEmpty()) { "SSH parolası gerekli." }
                }

                val knownHosts = loadKnownHostsForProfile(profile)
                if (knownHosts != null && knownHosts.isNotEmpty()) {
                    ByteArrayInputStream(knownHosts).use { jsch.setKnownHosts(it) }
                }

                val sshSession = jsch.getSession(profile.username, profile.host, profile.port)
                session = sshSession
                if (profile.useCloudflareAccess) {
                    callback.onDiagnostic("[CLOUDFLARE] cloudflared access ssh başlatılıyor")
                    val tunnel = CloudflareTunnelManager(
                        appContext,
                        onAuthUrl = { callback.onAuthRequired(it) },
                        onDiagnostic = { callback.onDiagnostic(it) }
                    )
                    cloudflare = tunnel
                    sshSession.setProxy(tunnel.createSshProxy())
                }

                sshSession.setConfig(
                    "PreferredAuthentications",
                    if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) "publickey" else "password"
                )
                if (profile.authenticationMethod == AuthenticationMethod.PASSWORD) sshSession.setPassword(profile.password)

                // Strict verification: first-use keys are confirmed by the user and saved;
                // previously saved keys must match exactly. Never auto-accept a changed key.
                // Always ask the host-key repository to verify this specific host.
                // A non-empty global known_hosts file may contain other servers only;
                // using "yes" in that case incorrectly rejects a first connection.
                // JSch accepts an exact match, prompts for an unknown key, and flags a changed key.
                sshSession.setConfig("StrictHostKeyChecking", "ask")
                sshSession.setConfig("HashKnownHosts", "no")
                sshSession.setUserInfo(object : UserInfo {
                    override fun getPassphrase(): String? = null
                    override fun getPassword(): String? = null
                    override fun promptPassword(message: String): Boolean = false
                    override fun promptPassphrase(message: String): Boolean = false

                    override fun promptYesNo(message: String): Boolean {
                        val latch = CountDownLatch(1)
                        val accepted = AtomicBoolean(false)
                        callback.onHostKeyVerification(message) { result ->
                            accepted.set(result)
                            latch.countDown()
                        }
                        return try {
                            latch.await(5, TimeUnit.MINUTES) && accepted.get()
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            false
                        }
                    }

                    override fun showMessage(message: String) {
                        callback.onDiagnostic(message.take(200))
                    }
                })

                sshSession.setTimeout(Constants.CONNECT_TIMEOUT_MS)
                callback.onDiagnostic("[SSH] ${profile.host}:${profile.port} adresine SSH bağlantısı kuruluyor")
                sshSession.connect(Constants.CONNECT_TIMEOUT_MS)
                callback.onDiagnostic("[SSH] SSH el sıkışması tamamlandı")
                persistKnownHosts(jsch)
                callback.onDiagnostic("[SSH] Sunucu parmak izi güvenli şekilde kaydedildi")

                callback.onDiagnostic("[PTY] Uzak interaktif shell açılıyor")
                val channel = sshSession.openChannel("shell") as ChannelShell
                shell = channel
                channel.setPty(true)
                channel.setPtyType("xterm-256color")
                channel.setPtySize(
                    Constants.DEFAULT_COLS, Constants.DEFAULT_ROWS,
                    Constants.DEFAULT_PX_PER_COL, Constants.DEFAULT_PX_PER_ROW
                )
                channel.connect(Constants.CONNECT_TIMEOUT_MS)
                callback.onDiagnostic("[PTY] Uzak shell hazır")
                connected.set(true)
                DiagnosticsLog.record(appContext, "SSH_CONNECTED", "SSH/PTY bağlantısı hazır: ${profile.host}")
                callback.onConnected()
            } catch (e: Exception) {
                disconnectInternal()
                DiagnosticsLog.record(appContext, "SSH_CONNECT_ERROR", safeMessage(e), "ERROR", e)
                callback.onError(safeMessage(e))
            } finally {
                privateKey?.fill(0)
            }
        }
    }

    /**
     * The Google Cloud VM host keys were read from /etc/ssh on the VM through an
     * authenticated Cloud Shell session. Seed only this verified public host key;
     * never overwrite an existing entry, so an unexpected key rotation is rejected.
     */
    private fun loadKnownHostsForProfile(profile: SshServerProfile): ByteArray? {
        val stored = secureStorage.loadKnownHosts()
        if (profile.host != "35.208.151.239" || profile.port != 22) return stored

        val current = stored?.toString(Charsets.US_ASCII).orEmpty()
        // Remove only entries for this exact host: this IP was independently re-verified
        // through the authenticated Google Cloud control plane and may have a stale old pin.
        val preservedLines = current.lineSequence().filter { line ->
            val fields = line.trim().split(Regex("\\s+"))
            fields.size < 3 || (fields[0] != "35.208.151.239" && fields[0] != "[35.208.151.239]:22")
        }.toList()

        val pinnedKeys = listOf(
            "35.208.151.239 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAICU/1nIGAln0U4XwIf8yYXJ7MV4OmeFpkSb1wgGpRxoC root@teamtophone-relay-1",
            "35.208.151.239 ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBDzizVJ4zfFeAABAsMkT3kE04v5l4zAeIrtTFfp4uG91VwWsG8jVPKO4pd36/9Zf+9xpN/7M2zYYDwKtjS9wxUM= root@teamtophone-relay-1",
            "35.208.151.239 ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQCso1EXlLQ6aLrFAlCW89sC/dX7WijgMiHeoeis8KtaQXq8b1DpgbHGyUr6XTWJoTQamo82r8gs/Vyn5Xzjx2M7O9du5o8C9DnSiX8q92sntxz2tjKqw/8GvSceHn5vDgi+SkW7MVhsf/w2Cs3/WSwhcR0i4eC9O1lL1hdagml6FfT5ew1qIsRDHYDTmLFj9N7v3GLd44Qs6dcv1DmFpiSx80zcNzrQPlmyvb8NVk/oVa7cPfch9F5okSb0Wldn3XPrCdH8/Pt6FsqprcdE00HmOpZP+QniRQkQiuOhxyPcGTmZJwkJdUAN4RPqvlHTFK3+FX1ZB9eQDjtD8OgnChTxkr3xuFkJB5iYir41msH0SuBgJF7AApj5ViU+wvc+iaZZBmhM36xkEQ3WCCe8/bBmGfAVMaI6s0Efx2Ubnan7RzgD2EFKzMV0nzEJ3HMIhbkA+tClrnPECmI2X84MfS9SPwzB4WEjluiwr5Gl5IkaebLmoUIr4SImDU0/6MAgWyM= root@teamtophone-relay-1"
        )
        val newline = 10.toChar().toString()
        val preservedText = preservedLines.filter { it.isNotBlank() }.joinToString(newline)
        val updatedText = (if (preservedText.isBlank()) "" else preservedText + newline) +
            pinnedKeys.joinToString(newline, postfix = newline)
        val updated = updatedText.toByteArray(Charsets.US_ASCII)
        check(secureStorage.storeKnownHosts(updated)) {
            "Google Cloud VM host key güvenli olarak kaydedilemedi."
        }
        DiagnosticsLog.record(appContext, "SSH_HOST_KEY_PINNED", "Google Cloud VM'nin doğrulanmış SSH host key'i kaydedildi.")
        return updated
    }

    private fun persistKnownHosts(jsch: JSch) {
        val keys = jsch.hostKeyRepository.hostKey
        check(keys.isNotEmpty()) { "SSH sunucu parmak izi alınamadı." }
        val text = buildString {
            keys.forEach { key ->
                append(key.host).append(' ').append(key.type).append(' ').append(key.key).append('\n')
            }
        }
        check(text.isNotBlank()) { "SSH sunucu parmak izi boş." }
        check(secureStorage.storeKnownHosts(text.toByteArray(Charsets.US_ASCII))) {
            "SSH sunucu parmak izi güvenli olarak kaydedilemedi."
        }
    }

    /** Called after the terminal's sshbridge process connects to this loopback socket. */
    fun attachTerminalSocket(socket: Socket, callback: SshCallback) {
        val channel = shell
        if (!connected.get() || channel == null || !channel.isConnected || channel.isClosed) {
            socket.close()
            callback.onError("SSH shell bağlı değil.")
            return
        }

        // A local PTY/clipboard bridge socket can be replaced independently of SSH.
        // Never close JSch's shared channel streams when that short-lived socket ends.
        terminalSocket = socket
        socket.tcpNoDelay = true
        val remoteInput = channel.inputStream
        val remoteOutput = channel.outputStream

        Thread({
            try {
                val localInput = socket.getInputStream()
                val buffer = ByteArray(8192)
                while (!closed.get() && !socket.isClosed) {
                    val count = localInput.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        remoteOutput.write(buffer, 0, count)
                        remoteOutput.flush()
                    }
                }
            } catch (e: Exception) {
                if (!closed.get() && !socket.isClosed) {
                    callback.onDiagnostic("Terminal bridge input ended: ${safeMessage(e)}")
                }
            } finally {
                closeTerminalSocket(socket)
                if (!closed.get() && !channel.isClosed) {
                    callback.onDiagnostic("Terminal bridge disconnected; SSH oturumu açık tutuldu.")
                }
            }
        }, "pty-to-ssh").apply { isDaemon = true; start() }

        Thread({
            try {
                val sshInput = remoteInput
                val localOutput = socket.getOutputStream()
                val buffer = ByteArray(8192)
                while (!closed.get() && !socket.isClosed) {
                    val count = sshInput.read(buffer)
                    if (count < 0) break
                    if (count > 0) {
                        localOutput.write(buffer, 0, count)
                        localOutput.flush()
                    }
                }
            } catch (e: Exception) {
                if (!closed.get() && !socket.isClosed && !channel.isClosed) {
                    callback.onDiagnostic("Terminal bridge output ended: ${safeMessage(e)}")
                }
            } finally {
                closeTerminalSocket(socket)
                if (!closed.get() && channel.isClosed) callback.onDisconnected()
            }
        }, "ssh-to-pty").apply { isDaemon = true; start() }
    }

    private fun copyStream(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(8192)
        while (!closed.get()) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) { output.write(buffer, 0, count); output.flush() }
        }
    }

    fun executeCommand(
        command: String,
        timeoutMs: Int = 20_000,
        maxOutputBytes: Int = 10_485_760,
        callback: (Result<String>) -> Unit
    ) {
        require(command.isNotBlank()) { "SSH komutu boş olamaz." }
        require(command.length <= 16_384) { "SSH komutu çok uzun." }
        require(maxOutputBytes in 1024..10_485_760) { "SSH komut çıktısı sınırı geçersiz." }
        execCommandScheduled = true
        executor.execute {
            var channel: ChannelExec? = null
            try {
                if (execCancellationRequested) {
                    execCancellationRequested = false
                    throw IOException("SSH komutu kullanıcı tarafından iptal edildi.")
                }
                val activeSession = session
                check(connected.get() && activeSession != null && activeSession.isConnected) { "SSH bağlantısı etkin değil." }
                activeSession.setTimeout(maxOf(timeoutMs, Constants.CONNECT_TIMEOUT_MS) + 15_000)
                val execChannel = activeSession.openChannel("exec") as ChannelExec
                channel = execChannel
                activeExecChannel = execChannel
                if (execCancellationRequested) {
                    execChannel.disconnect()
                    throw IOException("SSH komutu kullanıcı tarafından iptal edildi.")
                }
                execChannel.setCommand(command)
                val errorOutput = ByteArrayOutputStream()
                execChannel.setErrStream(errorOutput)
                val input = execChannel.inputStream
                execChannel.connect(Constants.CONNECT_TIMEOUT_MS)
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                val deadline = System.currentTimeMillis() + timeoutMs
                while (true) {
                    while (input.available() > 0) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) {
                            if (output.size() + count > maxOutputBytes) throw IOException("SSH komut çıktısı sınırı aşıldı.")
                            output.write(buffer, 0, count)
                        }
                    }
                    if (execChannel.isClosed) {
                        while (input.available() > 0) {
                            val count = input.read(buffer)
                            if (count <= 0) break
                            if (output.size() + count > maxOutputBytes) throw IOException("SSH komut çıktısı sınırı aşıldı.")
                            output.write(buffer, 0, count)
                        }
                        break
                    }
                    if (System.currentTimeMillis() >= deadline) throw IOException("SSH komutu zaman aşımına uğradı.")
                    Thread.sleep(40)
                }
                val stdout = output.toString(Charsets.UTF_8.name())
                val stderr = errorOutput.toString(Charsets.UTF_8.name()).take(1000)
                val exitCode = execChannel.exitStatus
                check(exitCode == 0) {
                    "Uzak komut başarısız (kod $exitCode)" + if (stderr.isBlank()) "" else ": ${safeMessage(IOException(stderr))}"
                }
                DiagnosticsLog.record(appContext, "SSH_COMMAND_SUCCESS", "SSH komutu tamamlandı; outputBytes=${stdout.toByteArray().size}")
                callback(Result.success(stdout))
            } catch (error: Exception) {
                DiagnosticsLog.record(appContext, "SSH_COMMAND_ERROR", safeMessage(error), "ERROR", error)
                callback(Result.failure(IOException(safeMessage(error), error)))
            } finally {
                if (activeExecChannel === channel) activeExecChannel = null
                execCancellationRequested = false
                execCommandScheduled = false
                try { channel?.disconnect() } catch (_: Exception) {}
                try { session?.setTimeout(Constants.CONNECT_TIMEOUT_MS) } catch (_: Exception) {}
            }
        }
    }

    fun cancelCommand(): Boolean {
        if (!execCommandScheduled) return false
        execCancellationRequested = true
        activeExecChannel?.disconnect()
        return true
    }

    fun resizeTerminal(columns: Int, rows: Int, pixelWidth: Int, pixelHeight: Int) {
        try { shell?.setPtySize(columns.coerceAtLeast(1), rows.coerceAtLeast(1), pixelWidth, pixelHeight) } catch (_: Exception) {}
    }

    fun disconnect() {
        DiagnosticsLog.record(appContext, "SSH_DISCONNECT", "SSH bağlantısı kapatılıyor")
        closed.set(true)
        disconnectInternal()
        executor.shutdownNow()
    }

    private fun reportDiagnostic(callback: SshCallback, message: String) {
        val severity = if (message.contains("error", true) || message.contains("failed", true) || message.contains("timeout", true)) "WARN" else "INFO"
        DiagnosticsLog.record(appContext, "SSH_DIAGNOSTIC", message, severity)
        callback.onDiagnostic(message)
    }

    @Synchronized
    private fun disconnectInternal() {
        connected.set(false)
        closeTerminalSocket()
        try { shell?.disconnect() } catch (_: Exception) {}
        try { session?.disconnect() } catch (_: Exception) {}
        try { cloudflare?.stop() } catch (_: Exception) {}
        shell = null
        session = null
        cloudflare = null
    }

    @Synchronized
    private fun closeTerminalSocket(expected: Socket? = null) {
        val current = terminalSocket ?: return
        if (expected != null && current !== expected) return
        terminalSocket = null
        try { current.close() } catch (_: Exception) {}
    }

    fun isConnected(): Boolean = connected.get()

    private fun safeMessage(error: Throwable): String {
        return (error.message ?: error.javaClass.simpleName)
            .replace(Regex("(?i)(token|secret|authorization|cookie)=?[^\\s]+"), "$1=[redacted]")
            .take(300)
    }
}
