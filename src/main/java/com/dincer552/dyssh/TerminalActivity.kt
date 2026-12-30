package com.dincer552.dyssh

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.content.Context
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.platform.ComposeView
import com.dincer552.dyssh.ssh.SshConnectionManager
import com.dincer552.dyssh.ssh.SshServerProfile
import com.dincer552.dyssh.ssh.SshServerProfileStore
import com.dincer552.dyssh.ssh.AuthenticationMethod
import com.dincer552.dyssh.security.SshKeyImportManager
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class TerminalActivity : ComponentActivity(), SshConnectionManager.SshCallback {

    private lateinit var sshManager: SshConnectionManager
    private lateinit var terminalView: TerminalView
    private lateinit var statusView: TextView
    private lateinit var diagnosticView: TextView
    private lateinit var diagnosticScroll: android.widget.ScrollView
    private lateinit var diagnosticToggle: Button
    private val diagnosticLines = ArrayDeque<String>()
    private var diagnosticsVisible = true
    private var terminalFontSize = 24f
    private var controlModifierEnabled = false
    private var altModifierEnabled = false
    private var controlModifierButton: Button? = null
    private var altModifierButton: Button? = null
    private var terminalSession: TerminalSession? = null
    private var localServer: ServerSocket? = null
    private var tearingDown = false
    private lateinit var profile: SshServerProfile

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(5, 8, 11)
        window.navigationBarColor = android.graphics.Color.rgb(5, 8, 11)
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility and
            android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and
            android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
        window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
        profile = profileId?.let { SshServerProfileStore(applicationContext).find(it) } ?: run {
            Toast.makeText(this, "Sunucu profili bulunamadı.", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        sshManager = SshConnectionManager(applicationContext)
        buildTerminalLayout()

        if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY &&
            !SshKeyImportManager(applicationContext).hasPrivateKey(profile.id)
        ) {
            statusView.text = "SSH anahtarı bulunamadı"
            Toast.makeText(this, "Önce bu sunucu profili için private key seçin.", Toast.LENGTH_LONG).show()
        } else {
            sshManager.connect(profile, callback = this)
        }
    }

    private fun buildTerminalLayout() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.rgb(5, 8, 11))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        val liveMetricsBar = ComposeView(this).apply {
            setContent { VmMiniStatusBar(profile = profile, dark = true) }
        }
        root.addView(liveMetricsBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(28)))

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val titleColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleColumn.addView(TextView(this).apply {
            text = "SSH CLIENT"
            textSize = 14f
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        statusView = TextView(this).apply {
            text = "Cloudflare ile bağlanıyor…"
            textSize = 10f
            setTextColor(android.graphics.Color.rgb(145, 161, 178))
        }
        titleColumn.addView(statusView)
        header.addView(titleColumn, LinearLayout.LayoutParams(0, dp(48), 1f))

        val fontDownButton = Button(this).apply {
            text = "A−"
            textSize = 11f
            minWidth = dp(42)
            setPadding(dp(2), 0, dp(2), 0)
            setOnClickListener { changeTerminalFontSize(-1f) }
        }
        header.addView(fontDownButton, LinearLayout.LayoutParams(dp(42), dp(42)))

        val fontUpButton = Button(this).apply {
            text = "A+"
            textSize = 11f
            minWidth = dp(42)
            setPadding(dp(2), 0, dp(2), 0)
            setOnClickListener { changeTerminalFontSize(1f) }
        }
        header.addView(fontUpButton, LinearLayout.LayoutParams(dp(42), dp(42)))

        val retryButton = Button(this).apply {
            text = "TEKRAR"
            textSize = 9f
            setOnClickListener { retryConnection() }
        }
        header.addView(retryButton, LinearLayout.LayoutParams(dp(76), dp(42)))

        val disconnectButton = Button(this).apply {
            text = "KES"
            textSize = 10f
            setOnClickListener {
                tearingDown = true
                sshManager.disconnect()
                closeLocalResources()
                statusView.text = "Bağlantı kesildi"
                finish()
            }
        }
        header.addView(disconnectButton, LinearLayout.LayoutParams(dp(58), dp(42)))
        root.addView(header)

        val terminalArea = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        val displayPreferences = getSharedPreferences("terminal_display", MODE_PRIVATE)
        terminalFontSize = displayPreferences.getFloat("font_size", 24f).coerceIn(12f, 40f)

        diagnosticsVisible = displayPreferences.getBoolean("diagnostics_visible", true)

        val diagnosticHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            setBackgroundColor(android.graphics.Color.rgb(18, 25, 23))
        }
        diagnosticHeader.addView(TextView(this).apply {
            text = "Bağlantı Günlüğü"
            textSize = 11f
            setTextColor(android.graphics.Color.WHITE)
        }, LinearLayout.LayoutParams(0, dp(34), 1f))
        diagnosticToggle = Button(this).apply {
            textSize = 9f
            minWidth = dp(62)
            setPadding(dp(4), 0, dp(4), 0)
            setOnClickListener { setDiagnosticsVisible(!diagnosticsVisible) }
        }
        diagnosticHeader.addView(diagnosticToggle, LinearLayout.LayoutParams(dp(62), dp(32)))
        terminalArea.addView(diagnosticHeader)

        diagnosticView = TextView(this).apply {
            text = "SSH Client tanı günlüğü\nBağlantı başlatılıyor…"
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(android.graphics.Color.rgb(190, 230, 205))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setLineSpacing(dp(2).toFloat(), 1.0f)
            setTextIsSelectable(true)
        }
        diagnosticScroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(8, 12, 10))
            addView(diagnosticView)
        }
        terminalArea.addView(
            diagnosticScroll,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(116))
        )
        updateDiagnosticsVisibility()
        terminalView = TerminalView(this, null).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            setTextSize(terminalFontSize.toInt())
            setTerminalViewClient(createTerminalViewClient())
            isFocusable = true
            isFocusableInTouchMode = true
            addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
                val emulator = (view as TerminalView).mEmulator
                    ?: return@addOnLayoutChangeListener
                sshManager.resizeTerminal(
                    emulator.mColumns,
                    emulator.mRows,
                    (right - left).coerceAtLeast(1),
                    (bottom - top).coerceAtLeast(1)
                )
            }
        }
        terminalArea.addView(
            terminalView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        root.addView(
            terminalArea,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Termux-style extra-key rows stay directly above the Android keyboard.
        val shortcutPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(2))
            setBackgroundColor(android.graphics.Color.rgb(18, 20, 22))
        }
        val shortcutScrollTop = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
        }
        val shortcutTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        addKeyButton(shortcutTop, "ESC", byteArrayOf(0x1B))
        addKeyButton(shortcutTop, "/", "/".toByteArray())
        addKeyButton(shortcutTop, "−", "-".toByteArray())
        addKeyButton(shortcutTop, "HOME", "\u001b[H".toByteArray())
        addKeyButton(shortcutTop, "↑", "\u001b[A".toByteArray())
        addKeyButton(shortcutTop, "END", "\u001b[F".toByteArray())
        addKeyButton(shortcutTop, "PGUP", "\u001b[5~".toByteArray())
        shortcutScrollTop.addView(shortcutTop)
        shortcutPanel.addView(shortcutScrollTop, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
        ))

        val shortcutScrollBottom = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
        }
        val shortcutBottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        addKeyButton(shortcutBottom, "TAB", byteArrayOf(0x09))
        addPasteButton(shortcutBottom)
        addKeyButton(shortcutBottom, "TEMİZLE", byteArrayOf(0x0C))
        addModifierButton(shortcutBottom, "CTRL", true)
        addModifierButton(shortcutBottom, "ALT", false)
        // Direct Ctrl combinations for editors such as nano; these work without
        // toggling the CTRL modifier and send the exact control byte immediately.
        addKeyButton(shortcutBottom, "CTRL+X", byteArrayOf(0x18))
        addKeyButton(shortcutBottom, "CTRL+O", byteArrayOf(0x0F))
        addKeyButton(shortcutBottom, "CTRL+W", byteArrayOf(0x17))
        addKeyButton(shortcutBottom, "CTRL+K", byteArrayOf(0x0B))
        addKeyButton(shortcutBottom, "CTRL+U", byteArrayOf(0x15))
        addKeyButton(shortcutBottom, "CTRL+C", byteArrayOf(0x03))
        addKeyButton(shortcutBottom, "←", "\u001b[D".toByteArray())
        addKeyButton(shortcutBottom, "↓", "\u001b[B".toByteArray())
        addKeyButton(shortcutBottom, "→", "\u001b[C".toByteArray())
        addKeyButton(shortcutBottom, "PGDN", "\u001b[6~".toByteArray())
        shortcutScrollBottom.addView(shortcutBottom)
        shortcutPanel.addView(shortcutScrollBottom, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(36)
        ))
        root.addView(shortcutPanel, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(76)
        ))

        setContentView(root)
    }

    private fun addKeyButton(parent: LinearLayout, label: String, bytes: ByteArray) {
        val button = Button(this).apply {
            text = label
            textSize = 9f
            minWidth = dp(44)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            setOnClickListener { terminalSession?.write(bytes, 0, bytes.size) }
        }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(42)
        )
        params.marginEnd = dp(3)
        parent.addView(button, params)
    }


    private fun addPasteButton(parent: LinearLayout) {
        val button = Button(this).apply {
            text = "YAPIŞTIR"
            textSize = 9f
            minWidth = dp(68)
            setTextColor(android.graphics.Color.rgb(56, 217, 138))
            setPadding(dp(5), dp(4), dp(5), dp(4))
            contentDescription = "Panodaki metni terminale yapıştır"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = clipboard.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(this@TerminalActivity)?.toString()
                } else null
                if (text.isNullOrEmpty()) {
                    Toast.makeText(this@TerminalActivity, "Panoda yapıştırılacak metin yok.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val session = terminalSession
                if (session == null) {
                    Toast.makeText(this@TerminalActivity, "Terminal henüz hazır değil.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (!session.isRunning) {
                    Toast.makeText(this@TerminalActivity, "Terminal işlemi durmuş. Önce TEKRAR ile yeniden bağlan.", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }

                // TerminalSession's PTY queue is only 4 KiB. Large clipboard writes
                // can block the UI while the queue drains; stream bounded chunks
                // from a worker and stop cleanly if the PTY process exits.
                val bytes = text.replace("\\r\\n", "\\n").toByteArray(Charsets.UTF_8)
                appendDiagnostic("[PTY] Pano metni aktarılıyor (${bytes.size} bayt)")
                Thread({
                    try {
                        var offset = 0
                        val chunkSize = 512
                        while (offset < bytes.size && session.isRunning && !tearingDown) {
                            val count = minOf(chunkSize, bytes.size - offset)
                            session.write(bytes, offset, count)
                            offset += count
                            if (offset < bytes.size) Thread.sleep(8)
                        }
                        runOnUiThread {
                            if (session.isRunning && offset == bytes.size) {
                                appendDiagnostic("[PTY] Pano aktarımı tamamlandı")
                                terminalView.requestFocus()
                                Toast.makeText(this@TerminalActivity, "Panodaki metin terminale yapıştırıldı.", Toast.LENGTH_SHORT).show()
                            } else {
                                appendDiagnostic("[PTY] Pano aktarımı durdu: terminal işlemi sona erdi")
                                Toast.makeText(this@TerminalActivity, "Terminal işlemi durdu; TEKRAR ile yeniden bağlan.", Toast.LENGTH_LONG).show()
                            }
                        }
                    } catch (e: Exception) {
                        runOnUiThread {
                            appendDiagnostic("[PTY] Pano aktarım hatası: ${e.message ?: e.javaClass.simpleName}")
                        }
                    }
                }, "clipboard-paste").apply { isDaemon = true; start() }
            }
        }
        val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(34))
        params.marginEnd = dp(3)
        parent.addView(button, params)
    }

    private fun addModifierButton(parent: LinearLayout, label: String, control: Boolean) {
        val button = Button(this).apply {
            text = label
            textSize = 9f
            minWidth = dp(44)
            setPadding(dp(5), dp(4), dp(5), dp(4))
            setOnClickListener {
                if (control) {
                    controlModifierEnabled = !controlModifierEnabled
                    text = if (controlModifierEnabled) "CTRL●" else "CTRL"
                } else {
                    altModifierEnabled = !altModifierEnabled
                    text = if (altModifierEnabled) "ALT●" else "ALT"
                }
            }
        }
        if (control) controlModifierButton = button else altModifierButton = button
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            dp(34)
        )
        params.marginEnd = dp(3)
        parent.addView(button, params)
    }

    private fun setDiagnosticsVisible(visible: Boolean) {
        diagnosticsVisible = visible
        getSharedPreferences("terminal_display", MODE_PRIVATE)
            .edit().putBoolean("diagnostics_visible", visible).apply()
        updateDiagnosticsVisibility()
    }

    private fun updateDiagnosticsVisibility() {
        diagnosticScroll.visibility = if (diagnosticsVisible) android.view.View.VISIBLE else android.view.View.GONE
        diagnosticToggle.text = if (diagnosticsVisible) "◉  LOG" else "◎  LOG"
        diagnosticToggle.contentDescription = if (diagnosticsVisible) {
            "Bağlantı günlüğünü gizle"
        } else {
            "Bağlantı günlüğünü göster"
        }
    }

    private fun changeTerminalFontSize(delta: Float) {
        terminalFontSize = (terminalFontSize + delta).coerceIn(12f, 40f)
        terminalView.setTextSize(terminalFontSize.toInt())
        getSharedPreferences("terminal_display", MODE_PRIVATE)
            .edit().putFloat("font_size", terminalFontSize).apply()
        appendDiagnostic("[EKRAN] Terminal yazı boyutu: ${terminalFontSize.toInt()}")
    }

    private fun appendDiagnostic(message: String) {
        val line = message.replace(Regex("[\\r\n]+"), " ").take(240)
        diagnosticLines.addLast(line)
        while (diagnosticLines.size > 80) diagnosticLines.removeFirst()
        diagnosticView.text = diagnosticLines.joinToString("\n")
    }

    private fun retryConnection() {
        appendDiagnostic("[SSH] Yeniden bağlantı deneniyor")
        if (tearingDown) return
        closeLocalResources()
        sshManager.disconnect()
        sshManager = SshConnectionManager(applicationContext)
        statusView.text = "Yeniden bağlanıyor…"
        sshManager.connect(profile, callback = this)
    }

    private fun startTerminalBridge() {
        try {
            val bridge = packagedBridge()

            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
            localServer = server

            Thread({
                try {
                    val socket = server.accept()
                    if (tearingDown) {
                        socket.close()
                    } else {
                        sshManager.attachTerminalSocket(socket, this)
                    }
                } catch (e: Exception) {
                    if (!tearingDown) onError("PTY bağlantısı kurulamadı: ${e.message ?: "socket error"}")
                }
            }, "sshbridge-accept").apply { isDaemon = true; start() }

            val home = File(filesDir, "terminal-home").apply { mkdirs() }
            val args = arrayOf(bridge.absolutePath, "127.0.0.1", server.localPort.toString())
            val env = arrayOf(
                "HOME=${home.absolutePath}",
                "TERM=xterm-256color",
                "PATH=/system/bin:/system/xbin",
                "LANG=C.UTF-8"
            )
            val session = TerminalSession(
                bridge.absolutePath,
                home.absolutePath,
                args,
                env,
                3000,
                createTerminalSessionClient()
            )
            terminalSession = session
            terminalView.attachSession(session)
            terminalView.mEmulator?.let { emulator ->
                sshManager.resizeTerminal(
                    emulator.mColumns,
                    emulator.mRows,
                    terminalView.width.coerceAtLeast(1),
                    terminalView.height.coerceAtLeast(1)
                )
            }
            terminalView.requestFocus()
            terminalView.post {
                terminalView.requestFocus()
                val keyboard = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                keyboard.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
            }
        } catch (e: Exception) {
            onError("Terminal başlatılamadı: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun packagedBridge(): File {
        val nativeDirectory = File(applicationInfo.nativeLibraryDir)
        val bridge = File(nativeDirectory, Constants.SSHBRIDGE_LIB_NAME)
        check(bridge.isFile && bridge.canExecute()) {
            "Android native PTY bridge is unavailable or not executable in nativeLibraryDir."
        }
        return bridge
    }
    private fun createTerminalSessionClient() = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            runOnUiThread { terminalView.onScreenUpdated() }
        }
        override fun onTitleChanged(changedSession: TerminalSession) {
            runOnUiThread { statusView.text = changedSession.title ?: "SSH • ${profile.host}" }
        }
        override fun onSessionFinished(finishedSession: TerminalSession) {
            runOnUiThread {
                if (!tearingDown) statusView.text = "Terminal işlemi sona erdi"
            }
        }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Terminal", text))
        }
        override fun onPasteTextFromClipboard(session: TerminalSession) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this@TerminalActivity)?.toString() ?: return
            val bytes = text.toByteArray(Charsets.UTF_8)
            session.write(bytes, 0, bytes.size)
        }
        override fun onBell(session: TerminalSession) {
            runOnUiThread { terminalView.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP) }
        }
        override fun onColorsChanged(session: TerminalSession) {
            runOnUiThread { terminalView.invalidate() }
        }
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String, message: String) {}
        override fun logWarn(tag: String, message: String) {}
        override fun logInfo(tag: String, message: String) {}
        override fun logDebug(tag: String, message: String) {}
        override fun logVerbose(tag: String, message: String) {}
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
        override fun logStackTrace(tag: String, e: Exception) {}
    }

    private fun createTerminalViewClient() = object : TerminalViewClient {
        override fun onScale(scale: Float): Float = scale
        override fun onSingleTapUp(e: MotionEvent) {
            terminalView.requestFocus()
        }
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}
        override fun onKeyDown(keyCode: Int, e: KeyEvent, session: TerminalSession): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent): Boolean = false
        override fun onLongPress(event: MotionEvent): Boolean = false
        override fun readControlKey(): Boolean = controlModifierEnabled
        override fun readAltKey(): Boolean = altModifierEnabled
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession): Boolean {
            // Modifiers are one-shot, like the Termux extra-key bar.
            if (controlModifierEnabled || altModifierEnabled) {
                controlModifierEnabled = false
                altModifierEnabled = false
                runOnUiThread {
                    controlModifierButton?.text = "CTRL"
                    altModifierButton?.text = "ALT"
                }
            }
            return false
        }
        override fun onEmulatorSet() {}
        override fun logError(tag: String, message: String) {}
        override fun logWarn(tag: String, message: String) {}
        override fun logInfo(tag: String, message: String) {}
        override fun logDebug(tag: String, message: String) {}
        override fun logVerbose(tag: String, message: String) {}
        override fun logStackTraceWithMessage(tag: String, message: String, e: Exception) {}
        override fun logStackTrace(tag: String, e: Exception) {}
    }

    override fun onConnecting() {
        runOnUiThread {
            statusView.text = "Cloudflare Access / SSH bağlanıyor…"
            appendDiagnostic("[BAŞLANGIÇ] Sunucu: ${profile.host}:${profile.port}")
            appendDiagnostic("[SSH] Kimlik doğrulama hazırlanıyor")
            if (profile.useCloudflareAccess) appendDiagnostic("[CLOUDFLARE] Access proxy kullanılacak")
        }
    }

    override fun onConnected() {
        runOnUiThread {
            statusView.text = "Bağlı • ${profile.username}@${profile.host}"
            appendDiagnostic("[SSH] Uzak shell açıldı")
            appendDiagnostic("[PTY] Android terminal köprüsü başlatılıyor")
            startTerminalBridge()
        }
    }

    override fun onDisconnected() {
        runOnUiThread {
            statusView.text = "SSH bağlantısı kesildi • TEKRAR ile yeniden bağlan"
            if (!tearingDown) Toast.makeText(this, "SSH bağlantısı kesildi.", Toast.LENGTH_SHORT).show()
            sshManager.disconnect()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            statusView.text = "Bağlantı hatası"
            appendDiagnostic("[HATA] $message")
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onAuthRequired(uri: Uri) {
        runOnUiThread {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
                statusView.text = "Cloudflare girişini tarayıcıda tamamla"
            } catch (_: Exception) {
                Toast.makeText(this, "Cloudflare giriş URL'si açılamadı.", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onHostKeyVerification(message: String, answer: (Boolean) -> Unit) {
        runOnUiThread {
            val changed = message.contains("REMOTE HOST IDENTIFICATION HAS CHANGED", ignoreCase = true) ||
                message.contains("host key has been changed", ignoreCase = true)
            val dialog = AlertDialog.Builder(this)
                .setTitle(if (changed) "SSH sunucu anahtarı değişti" else "İlk SSH sunucu doğrulaması")
                .setMessage(
                    "$message\n\n" +
                        if (changed) {
                            "Güvenlik nedeniyle değişmiş sunucu anahtarı reddedildi. Sunucu kimliğini ayrıca doğrulamadan devam etme."
                        } else {
                            "İlk bağlantı: yalnızca Google Cloud VM için aldığımız fingerprint ile eşleştiğini doğruladıktan sonra kabul et."
                        }
                )
                .setNegativeButton(if (changed) "Kapat" else "Reddet") { _, _ -> answer(false) }
                .setOnCancelListener { answer(false) }
            if (!changed) {
                dialog.setPositiveButton("Parmak izini kaydet") { _, _ -> answer(true) }
            }
            dialog.show()
        }
    }

    override fun onDiagnostic(message: String) {
        // Sanitized diagnostics are displayed locally, never sent to the remote shell.
        runOnUiThread {
            appendDiagnostic(message)
            if (message.contains("error", ignoreCase = true) ||
                message.contains("failed", ignoreCase = true) ||
                message.contains("denied", ignoreCase = true)
            ) statusView.text = message.take(90)
        }
    }

    private fun closeLocalResources() {
        try { terminalSession?.finishIfRunning() } catch (_: Exception) {}
        terminalSession = null
        try { localServer?.close() } catch (_: Exception) {}
        localServer = null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        tearingDown = true
        closeLocalResources()
        sshManager.disconnect()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROFILE_ID = "com.dincer552.dyssh.EXTRA_PROFILE_ID"
    }

}
