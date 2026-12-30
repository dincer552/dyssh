package com.dincer552.dyssh

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.dincer552.dyssh.cost.AzureCostActivity
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dincer552.dyssh.security.SecureKeyStorage
import com.dincer552.dyssh.security.SshKeyImportManager
import com.dincer552.dyssh.ssh.AuthenticationMethod
import com.dincer552.dyssh.ssh.SshServerProfile
import com.dincer552.dyssh.ssh.SshServerProfileStore
import com.google.android.play.core.appupdate.AppUpdateManager as PlayAppUpdateManager
import com.google.android.play.core.appupdate.AppUpdateManagerFactory
import com.google.android.play.core.appupdate.AppUpdateOptions
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.launch

private val AppBackground = Color(0xFFF5F7F5)
private val AppPanel = Color.White
private val AppGreen = Color(0xFF168A5A)
private val AppMuted = Color(0xFF69756E)
private val Ink = Color(0xFF20252B)
private val Line = Color(0xFFE4EAE6)

class MainActivity : ComponentActivity() {
    private lateinit var playUpdateManager: PlayAppUpdateManager
    private lateinit var updateLauncher: ActivityResultLauncher<IntentSenderRequest>
    private var playUpdateAvailable by mutableStateOf(false)
    private var playUpdateStatus by mutableStateOf("Play Store güncellemeleri yönetir")

    @SuppressLint("InvalidFragmentVersionForActivityResult")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PLAY_DISTRIBUTION) {
            playUpdateManager = AppUpdateManagerFactory.create(this)
            updateLauncher = registerForActivityResult(
                ActivityResultContracts.StartIntentSenderForResult()
            ) { result ->
                if (result.resultCode != Activity.RESULT_OK) checkForPlayUpdate()
            }
        }
        DiagnosticsLog.record(this, "APP_START", "DYSSH başlatıldı.")
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = AppGreen,
                    onPrimary = Color(0xFF06130C),
                    background = AppBackground,
                    surface = AppPanel,
                    onSurface = Ink
                )
            ) {
                MainScreen(
                    onConnect = { profile ->
                        startActivity(
                            Intent(this, TerminalActivity::class.java)
                                .putExtra(TerminalActivity.EXTRA_PROFILE_ID, profile.id)
                        )
                    },
                    playUpdateAvailable = playUpdateAvailable,
                    playUpdateStatus = playUpdateStatus,
                    onPlayUpdate = ::startPlayUpdate,
                    onSendLogs = ::sendLogsToVm
                )
            }
        }
        if (BuildConfig.PLAY_DISTRIBUTION) checkForPlayUpdate()
    }

    override fun onResume() {
        super.onResume()
        if (!BuildConfig.PLAY_DISTRIBUTION || !::playUpdateManager.isInitialized) return
        playUpdateManager.appUpdateInfo.addOnSuccessListener { info ->
            if (info.updateAvailability() == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS) {
                launchImmediateUpdate(info)
            }
        }
    }

    private fun sendLogsToVm() {
        DiagnosticsLog.record(this, "VM_LOG_SEND_START", "Kullanıcı DYSSH loglarını VM'ye göndermeyi başlattı.")
        VmLogSender.send(this, DiagnosticsLog.exportJson(this)) { result ->
            result.onSuccess { count ->
                DiagnosticsLog.record(this, "VM_LOG_SEND_SUCCESS", "VM'ye $count olay gönderildi.")
                Toast.makeText(this, "Loglar VM'ye gönderildi ($count olay).", Toast.LENGTH_LONG).show()
            }.onFailure { error ->
                DiagnosticsLog.record(this, "VM_LOG_SEND_ERROR", error.message ?: "VM'ye log gönderilemedi.", "ERROR", error)
                Toast.makeText(this, "Log gönderilemedi: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun checkForPlayUpdate() {
        playUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                playUpdateAvailable = info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                playUpdateStatus = if (playUpdateAvailable) "Google Play'de güncelleme var" else "Google Play sürümü güncel"
            }
            .addOnFailureListener { playUpdateStatus = "Güncelleme durumu şu an alınamıyor" }
    }

    private fun startPlayUpdate() {
        playUpdateManager.appUpdateInfo
            .addOnSuccessListener { info ->
                if (info.updateAvailability() == UpdateAvailability.UPDATE_AVAILABLE &&
                    info.isUpdateTypeAllowed(AppUpdateType.IMMEDIATE)
                ) launchImmediateUpdate(info) else checkForPlayUpdate()
            }
            .addOnFailureListener { playUpdateStatus = "Google Play güncellemesi başlatılamadı" }
    }

    private fun launchImmediateUpdate(info: com.google.android.play.core.appupdate.AppUpdateInfo) {
        playUpdateManager.startUpdateFlowForResult(
            info,
            updateLauncher,
            AppUpdateOptions.newBuilder(AppUpdateType.IMMEDIATE).build()
        )
    }
}

@Composable
private fun MainScreen(
    onConnect: (SshServerProfile) -> Unit,
    playUpdateAvailable: Boolean,
    playUpdateStatus: String,
    onPlayUpdate: () -> Unit,
    onSendLogs: () -> Unit
) {
    val context = LocalContext.current
    val store = remember { SshServerProfileStore(context) }
    val keyManager = remember { SshKeyImportManager(context.applicationContext) }
    var profiles by remember { mutableStateOf(store.all()) }
    var editingProfile by remember { mutableStateOf<SshServerProfile?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var deleteCandidate by remember { mutableStateOf<SshServerProfile?>(null) }
    var keyProfileId by remember { mutableStateOf<String?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    val displayPreferences = remember {
        context.getSharedPreferences("terminal_display", android.content.Context.MODE_PRIVATE)
    }
    var selectedTerminalFontSize by remember {
        mutableFloatStateOf(displayPreferences.getFloat("font_size", 24f).coerceIn(12f, 40f))
    }
    LaunchedEffect(Unit) {
        val migrationPreferences = context.getSharedPreferences("dyssh_migrations", android.content.Context.MODE_PRIVATE)
        if (!migrationPreferences.getBoolean("remove_zeroclaw_data_v1", false)) {
            val cleanupSucceeded = runCatching {
                val preferencesRemoved = context.getSharedPreferences(
                    "dyssh_ai", android.content.Context.MODE_PRIVATE
                ).edit().clear().commit()
                val gatewayTokensRemoved =
                    SecureKeyStorage(context.applicationContext).deleteAllGatewayTokens()
                preferencesRemoved && gatewayTokensRemoved
            }.getOrDefault(false)
            if (cleanupSucceeded) {
                migrationPreferences.edit().putBoolean("remove_zeroclaw_data_v1", true).apply()
            }
        }
        store.migrateLegacyInstallIfNeeded()
        if (!store.ensureGoogleCloudProfile()) {
            DiagnosticsLog.record(context, "GCP_PROFILE_SEED_ERROR", "Google Cloud sunucu profili güvenli şekilde eklenemedi.", "ERROR")
        }
        profiles = store.all()
    }

    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val profileId = keyProfileId
        if (uri != null && profileId != null) {
            keyManager.importFromUri(uri, profileId).onSuccess {
                Toast.makeText(context, "SSH anahtarı güvenli şekilde kaydedildi.", Toast.LENGTH_SHORT).show()
            }.onFailure { error ->
                Toast.makeText(context, error.message ?: "SSH anahtarı içe aktarılamadı.", Toast.LENGTH_LONG).show()
            }
        }
        keyProfileId = null
    }

    Surface(Modifier.fillMaxSize(), color = AppBackground) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 18.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            VmMiniStatusBar(profile = profiles.firstOrNull())
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("DYSSH", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text("Sunucularınız", color = AppMuted, fontSize = 15.sp)
                }
                OutlinedButton(
                    onClick = { editingProfile = null; showEditor = true },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("+ SUNUCU", fontSize = 12.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onSendLogs, modifier = Modifier.weight(1f)) {
                    Text("VM LOG", fontSize = 12.sp, maxLines = 1, color = AppGreen, fontWeight = FontWeight.SemiBold)
                }
                TextButton(
                    onClick = { context.startActivity(Intent(context, AzureCostActivity::class.java)) },
                    modifier = Modifier.weight(1f)
                ) { Text("MALİYET", fontSize = 12.sp, maxLines = 1, fontWeight = FontWeight.SemiBold) }
                androidx.compose.material3.IconButton(
                    onClick = { showSettings = true },
                    modifier = Modifier.size(38.dp)
                ) {
                    Text("⚙", color = AppGreen, fontSize = 20.sp)
                }
            }

            OutlinedButton(
                onClick = {
                    val profile = profiles.firstOrNull()
                    if (profile == null) {
                        Toast.makeText(context, "Önce bir SSH sunucusu eklemelisin.", Toast.LENGTH_LONG).show()
                    } else {
                        context.startActivity(
                            Intent(context, VmStatusActivity::class.java)
                                .putExtra(VmStatusActivity.EXTRA_PROFILE_ID, profile.id)
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("VM DURUMU  •  CPU / RAM / DİSK", color = AppGreen, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (profiles.isEmpty()) {
                    Text(
                        "Henüz sunucu eklenmedi. Host, kullanıcı ve kimlik doğrulama bilgilerinizi ekleyerek başlayın.",
                        color = AppMuted,
                        fontSize = 13.sp
                    )
                }
                profiles.forEach { profile ->
                    Card(colors = CardDefaults.cardColors(containerColor = AppPanel), shape = RoundedCornerShape(10.dp)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(profile.name, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("${profile.username}@${profile.host}:${profile.port}", color = AppMuted, fontSize = 14.sp)
                            if (profile.description.isNotBlank()) Text(profile.description, color = AppMuted, fontSize = 13.sp)
                            Text(
                                "${if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) "Private key" else "Parola"} • ${if (profile.useCloudflareAccess) "Cloudflare Access" else "Doğrudan SSH"}",
                                color = AppGreen,
                                fontSize = 13.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Button(
                                    onClick = {
                                        if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY && !keyManager.hasPrivateKey(profile.id)) {
                                            Toast.makeText(context, "Bu profil için önce private key seçin.", Toast.LENGTH_LONG).show()
                                        } else onConnect(profile)
                                    },
                                    modifier = Modifier.weight(1f).height(40.dp),
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)
                                ) { Text("BAĞLAN", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                                if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) {
                                    OutlinedButton(
                                        onClick = { keyProfileId = profile.id; keyPicker.launch(arrayOf("*/*")) },
                                        modifier = Modifier.weight(1f).height(40.dp),
                                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp)
                                    ) { Text("ANAHTAR", fontSize = 11.sp, fontWeight = FontWeight.SemiBold) }
                                }
                                TextButton(onClick = { editingProfile = profile; showEditor = true }) { Text("DÜZENLE", fontSize = 11.sp) }
                                TextButton(onClick = { deleteCandidate = profile }) { Text("SİL", color = Color(0xFFFF8A80), fontSize = 11.sp) }
                            }
                        }
                    }
                }
            }
            val updateStatus = when {
                BuildConfig.PLAY_DISTRIBUTION -> playUpdateStatus
                BuildConfig.DEBUG -> "Geliştirici sürümü"
                else -> "My Store üzerinden güncellenir"
            }
            Text("${BuildConfig.VERSION_NAME} • $updateStatus", color = AppMuted, fontSize = 12.sp)
            if (BuildConfig.PLAY_DISTRIBUTION && playUpdateAvailable) {
                OutlinedButton(onClick = onPlayUpdate, modifier = Modifier.fillMaxWidth()) {
                    Text("PLAY STORE'DAN GÜNCELLE")
                }
            }
            Text("Parolalar ve profiller cihazda şifreli saklanır. Private key GitHub'a gönderilmez.", color = AppMuted, fontSize = 12.sp, lineHeight = 18.sp)
            }
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Görüntü ayarları") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Terminal yazı boyutu", color = Ink, fontWeight = FontWeight.SemiBold)
                    Text("${selectedTerminalFontSize.toInt()} sp", color = AppGreen, fontSize = 18.sp)
                    Slider(
                        value = selectedTerminalFontSize,
                        onValueChange = { selectedTerminalFontSize = it },
                        valueRange = 12f..40f,
                        steps = 27
                    )
                    Text("Önizleme: azureuser@hattrick-vm:~$", color = Ink, fontSize = selectedTerminalFontSize.sp)
                    Text("Değişiklik yeni terminal bağlantılarında uygulanır. Terminaldeki A− / A+ tuşlarıyla da anlık ayarlayabilirsin.", color = AppMuted, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    displayPreferences.edit().putFloat("font_size", selectedTerminalFontSize).apply()
                    showSettings = false
                    Toast.makeText(context, "Görüntü ayarları kaydedildi.", Toast.LENGTH_SHORT).show()
                }) { Text("KAYDET") }
            },
            dismissButton = {
                TextButton(onClick = {
                    selectedTerminalFontSize = displayPreferences.getFloat("font_size", 24f).coerceIn(12f, 40f)
                    showSettings = false
                }) { Text("İPTAL") }
            },
            containerColor = AppPanel
        )
    }

    if (showEditor) {
        ProfileEditor(
            initial = editingProfile,
            keyManager = keyManager,
            onDismiss = { showEditor = false },
            onSave = { profile ->
                if (store.save(profile)) {
                    profiles = store.all()
                    showEditor = false
                } else Toast.makeText(context, "Profil güvenli şekilde kaydedilemedi.", Toast.LENGTH_LONG).show()
            }
        )
    }

    deleteCandidate?.let { profile ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("Sunucu silinsin mi?") },
            text = { Text("${profile.name} profili ve bu profile ait şifrelenmiş anahtar cihazdan silinecek.") },
            confirmButton = {
                TextButton(onClick = {
                    if (store.delete(profile.id)) profiles = store.all()
                    else Toast.makeText(context, "Profil silinemedi.", Toast.LENGTH_LONG).show()
                    deleteCandidate = null
                }) { Text("Sil") }
            },
            dismissButton = { TextButton(onClick = { deleteCandidate = null }) { Text("İptal") } }
        )
    }
}

@Composable
private fun ProfileEditor(
    initial: SshServerProfile?,
    keyManager: SshKeyImportManager,
    onDismiss: () -> Unit,
    onSave: (SshServerProfile) -> Unit
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var host by remember(initial?.id) { mutableStateOf(initial?.host.orEmpty()) }
    var port by remember(initial?.id) { mutableStateOf(initial?.port?.toString() ?: "22") }
    var username by remember(initial?.id) { mutableStateOf(initial?.username.orEmpty()) }
    var description by remember(initial?.id) { mutableStateOf(initial?.description.orEmpty()) }
    var password by remember(initial?.id) { mutableStateOf(initial?.password.orEmpty()) }
    var method by remember(initial?.id) { mutableStateOf(initial?.authenticationMethod ?: AuthenticationMethod.PRIVATE_KEY) }
    var cloudflare by remember(initial?.id) { mutableStateOf(initial?.useCloudflareAccess ?: false) }
    var error by remember(initial?.id) { mutableStateOf<String?>(null) }
    val profileId = remember(initial?.id) { initial?.id ?: java.util.UUID.randomUUID().toString() }
    var keyReady by remember(initial?.id) {
        mutableStateOf(initial?.let { keyManager.hasPrivateKey(it.id) } ?: false)
    }
    val context = LocalContext.current
    val privateKeyPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            keyManager.importFromUri(uri, profileId)
                .onSuccess {
                    keyReady = true
                    error = null
                    Toast.makeText(context, "Private key güvenli şekilde kaydedildi.", Toast.LENGTH_SHORT).show()
                }
                .onFailure {
                    keyReady = false
                    error = it.message ?: "Private key içe aktarılamadı."
                }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "SSH sunucusu ekle" else "Sunucuyu düzenle") },
        text = {
            Column(
                Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(name, { name = it }, label = { Text("Sunucu adı") }, singleLine = true)
                OutlinedTextField(host, { host = it }, label = { Text("Host / IP") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(port, { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port") }, modifier = Modifier.weight(0.7f), singleLine = true)
                    OutlinedTextField(username, { username = it }, label = { Text("Kullanıcı adı") }, modifier = Modifier.weight(1.3f), singleLine = true)
                }
                OutlinedTextField(description, { description = it }, label = { Text("Açıklama (isteğe bağlı)") }, singleLine = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { method = AuthenticationMethod.PRIVATE_KEY }) { Text("Private key") }
                    TextButton(onClick = { method = AuthenticationMethod.PASSWORD }) { Text("Parola") }
                }
                if (method == AuthenticationMethod.PASSWORD) {
                    OutlinedTextField(password, { password = it }, label = { Text("SSH parolası") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { privateKeyPicker.launch(arrayOf("*/*")) }) {
                            Text(if (keyReady) "Private key değiştir" else "Private key dosyası seç")
                        }
                        Text(
                            if (keyReady) "Anahtar hazır" else "Anahtar seçilmedi",
                            color = if (keyReady) AppGreen else AppMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = cloudflare, onCheckedChange = { cloudflare = it })
                    Text("Cloudflare Access proxy kullan", color = AppMuted, fontSize = 12.sp)
                }
                error?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 11.sp) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedPort = port.toIntOrNull()
                error = when {
                    name.isBlank() -> "Sunucu adı gerekli."
                    host.isBlank() || host.any(Char::isWhitespace) -> "Geçerli bir host/IP girin."
                    parsedPort == null || parsedPort !in 1..65535 -> "Port 1–65535 arasında olmalı."
                    username.isBlank() -> "Kullanıcı adı gerekli."
                    method == AuthenticationMethod.PASSWORD && password.isBlank() -> "SSH parolası gerekli."
                    method == AuthenticationMethod.PRIVATE_KEY && !keyReady -> "Devam etmek için private key dosyası seçin."
                    else -> null
                }
                if (error == null) onSave(
                    SshServerProfile(
                        id = profileId,
                        name = name.trim(),
                        host = host.trim(),
                        port = parsedPort!!,
                        username = username.trim(),
                        authenticationMethod = method,
                        password = password,
                        description = description.trim(),
                        useCloudflareAccess = cloudflare
                    )
                )
            }) { Text("Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("İptal") } },
        containerColor = AppPanel
    )
}
