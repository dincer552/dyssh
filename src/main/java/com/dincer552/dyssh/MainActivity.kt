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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.clickable
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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

private val AppBackground = Color(0xFF080D12)
private val AppPanel = Color(0xFF121B24)
private val AppGreen = Color(0xFF38D98A)
private val AppMuted = Color(0xFF91A1B2)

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
                colorScheme = darkColorScheme(
                    primary = AppGreen,
                    onPrimary = Color(0xFF06130C),
                    background = AppBackground,
                    surface = AppPanel,
                    onSurface = Color.White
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
    var aiSnapshot by remember { mutableStateOf(AiAgentController.Snapshot()) }
    val aiController = remember {
        AiAgentController(context) { next -> aiSnapshot = next }
    }
    LaunchedEffect(profiles.firstOrNull()?.id) {
        aiController.resume(profiles.firstOrNull())
        aiSnapshot = aiController.snapshot()
    }
    DisposableEffect(aiController) {
        onDispose { aiController.close() }
    }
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
    val aiPreferences = remember {
        context.getSharedPreferences("dyssh_ai", android.content.Context.MODE_PRIVATE)
    }
    var selectedAiFontSize by remember {
        mutableFloatStateOf(aiPreferences.getFloat("answer_font_size", 15f).coerceIn(12f, 28f))
    }
    LaunchedEffect(Unit) {
        store.migrateLegacyInstallIfNeeded()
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
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("DYSSH", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("Sunucularınız", color = AppMuted, fontSize = 12.sp)
                }
                OutlinedButton(
                    onClick = { editingProfile = null; showEditor = true },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text("+ SUNUCU", fontSize = 10.sp, maxLines = 1)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onSendLogs, modifier = Modifier.weight(1f)) {
                    Text("VM LOG", fontSize = 10.sp, maxLines = 1, color = AppGreen)
                }
                TextButton(
                    onClick = { context.startActivity(Intent(context, AzureCostActivity::class.java)) },
                    modifier = Modifier.weight(1f)
                ) { Text("MALİYET", fontSize = 10.sp, maxLines = 1) }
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
                Text("VM DURUMU  •  CPU / RAM / DİSK", color = AppGreen)
            }

            AiCommandPanel(
                profile = profiles.firstOrNull(),
                snapshot = aiSnapshot,
                answerFontSize = selectedAiFontSize,
                onAnswerFontSizeChange = { selectedAiFontSize = it },
                onSend = { server, prompt -> aiController.send(server, prompt) },
                onCreateChat = { aiController.createChat() },
                onSelectChat = { aiController.selectChat(it) },
                onRenameChat = { aiController.renameChat(it) },
                onDeleteChat = { aiController.deleteChat() },
                onRefresh = { aiController.refreshChats() },
                onSelectTask = { aiController.selectTask(it) },
                onCancelTask = { aiController.cancelTask(it) },
                onResumeTask = { aiController.resumeTask(it) },
                onDeleteTask = { aiController.deleteTask(it) },
                onLoadOlder = { aiController.loadOlderMessages() }
            )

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
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(profile.name, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Text("${profile.username}@${profile.host}:${profile.port}", color = AppMuted, fontSize = 11.sp)
                            if (profile.description.isNotBlank()) Text(profile.description, color = AppMuted, fontSize = 10.sp)
                            Text(
                                "${if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) "Private key" else "Parola"} • ${if (profile.useCloudflareAccess) "Cloudflare Access" else "Doğrudan SSH"}",
                                color = AppGreen,
                                fontSize = 10.sp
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
                                ) { Text("BAĞLAN", fontSize = 10.sp) }
                                if (profile.authenticationMethod == AuthenticationMethod.PRIVATE_KEY) {
                                    OutlinedButton(
                                        onClick = { keyProfileId = profile.id; keyPicker.launch(arrayOf("*/*")) },
                                        modifier = Modifier.weight(1f).height(40.dp),
                                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp)
                                    ) { Text("ANAHTAR", fontSize = 9.sp) }
                                }
                                TextButton(onClick = { editingProfile = profile; showEditor = true }) { Text("DÜZENLE", fontSize = 9.sp) }
                                TextButton(onClick = { deleteCandidate = profile }) { Text("SİL", color = Color(0xFFFF8A80), fontSize = 9.sp) }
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
            Text("${BuildConfig.VERSION_NAME} • $updateStatus", color = AppMuted, fontSize = 10.sp)
            if (BuildConfig.PLAY_DISTRIBUTION && playUpdateAvailable) {
                OutlinedButton(onClick = onPlayUpdate, modifier = Modifier.fillMaxWidth()) {
                    Text("PLAY STORE'DAN GÜNCELLE")
                }
            }
            Text("Parolalar ve profiller cihazda şifreli saklanır. Private key GitHub'a gönderilmez.", color = AppMuted, fontSize = 10.sp)
            }
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Görüntü ayarları") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Terminal yazı boyutu", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("${selectedTerminalFontSize.toInt()} sp", color = AppGreen, fontSize = 18.sp)
                    Slider(
                        value = selectedTerminalFontSize,
                        onValueChange = { selectedTerminalFontSize = it },
                        valueRange = 12f..40f,
                        steps = 27
                    )
                    Text("Önizleme: azureuser@hattrick-vm:~$", color = Color.White, fontSize = selectedTerminalFontSize.sp)
                    Text("Değişiklik yeni terminal bağlantılarında uygulanır. Terminaldeki A− / A+ tuşlarıyla da anlık ayarlayabilirsin.", color = AppMuted, fontSize = 11.sp)
                    Spacer(Modifier.height(6.dp))
                    Text("AI sohbet yazı boyutu", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("${selectedAiFontSize.toInt()} sp", color = AppGreen, fontSize = 16.sp)
                    Slider(
                        value = selectedAiFontSize,
                        onValueChange = { selectedAiFontSize = it },
                        valueRange = 12f..28f
                    )
                    Text("AI mesajlarının yazı boyutu burada ayarlanır.", color = AppMuted, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    displayPreferences.edit().putFloat("font_size", selectedTerminalFontSize).apply()
                    aiPreferences.edit().putFloat("answer_font_size", selectedAiFontSize).apply()
                    showSettings = false
                    Toast.makeText(context, "Görüntü ayarları kaydedildi.", Toast.LENGTH_SHORT).show()
                }) { Text("KAYDET") }
            },
            dismissButton = {
                TextButton(onClick = {
                    selectedTerminalFontSize = displayPreferences.getFloat("font_size", 24f).coerceIn(12f, 40f)
                    selectedAiFontSize = aiPreferences.getFloat("answer_font_size", 15f).coerceIn(12f, 28f)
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
private fun AiCommandPanel(
    profile: SshServerProfile?,
    snapshot: AiAgentController.Snapshot,
    answerFontSize: Float,
    onAnswerFontSizeChange: (Float) -> Unit,
    onSend: (SshServerProfile?, String) -> Unit,
    onCreateChat: () -> Unit,
    onSelectChat: (String) -> Unit,
    onRenameChat: (String) -> Unit,
    onDeleteChat: () -> Unit,
    onRefresh: () -> Unit,
    onSelectTask: (String) -> Unit,
    onCancelTask: (String) -> Unit,
    onResumeTask: (String) -> Unit,
    onDeleteTask: (String) -> Unit,
    onLoadOlder: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var prompt by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var tasksExpanded by remember(snapshot.selectedChatId) { mutableStateOf(false) }
    var chatMenuExpanded by remember { mutableStateOf(false) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteChatDialog by remember { mutableStateOf(false) }
    var deleteTaskCandidate by remember { mutableStateOf<AiTask?>(null) }
    var renameText by remember(snapshot.selectedChatId) {
        mutableStateOf(snapshot.chats.firstOrNull { it.id == snapshot.selectedChatId }?.title.orEmpty())
    }
    val selectedChat = snapshot.chats.firstOrNull { it.id == snapshot.selectedChatId }
    val selectedTask = snapshot.tasks.firstOrNull { it.id == snapshot.selectedTaskId }
    val latestAnswer = snapshot.messages.lastOrNull { it.role == "assistant" }?.content
    val fullHistory = snapshot.messages.joinToString("\n\n") {
        "${if (it.role == "user") "SEN" else "AI"}:\n${it.content}"
    }
    val activeTasks = snapshot.tasks.filter { it.status in setOf("queued", "running", "resuming") }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppPanel),
        shape = RoundedCornerShape(12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text("AI VM YÖNETİCİSİ", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    Text("NVIDIA NIM · kalıcı görevler · SSH", color = AppMuted, fontSize = 9.sp)
                }
                Text(
                    if (activeTasks.isNotEmpty()) "● ${activeTasks.size} AKTİF" else "● HAZIR",
                    color = if (snapshot.busy) Color(0xFFFFC56D) else AppGreen,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = { chatMenuExpanded = true },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        "☰  ${selectedChat?.title ?: "Sohbet seç"}",
                        maxLines = 1,
                        color = Color.White,
                        fontSize = 11.sp
                    )
                }
                DropdownMenu(
                    expanded = chatMenuExpanded,
                    onDismissRequest = { chatMenuExpanded = false }
                ) {
                    snapshot.chats.forEach { chat ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(chat.title, maxLines = 1)
                                    Text(
                                        "${chat.taskCount} görev · ${chat.lastMessage.orEmpty().take(52)}",
                                        maxLines = 1,
                                        color = AppMuted,
                                        fontSize = 10.sp
                                    )
                                }
                            },
                            onClick = {
                                chatMenuExpanded = false
                                onSelectChat(chat.id)
                            }
                        )
                    }
                }
                TextButton(onClick = onCreateChat) { Text("+ YENİ", fontSize = 9.sp) }
                Box {
                    TextButton(onClick = { moreMenuExpanded = true }) { Text("⋮") }
                    DropdownMenu(
                        expanded = moreMenuExpanded,
                        onDismissRequest = { moreMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Yeniden adlandır") },
                            enabled = selectedChat != null,
                            onClick = {
                                renameText = selectedChat?.title.orEmpty()
                                showRenameDialog = true
                                moreMenuExpanded = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Sohbeti ve görevleri sil", color = Color(0xFFFF8A80)) },
                            enabled = selectedChat != null,
                            onClick = {
                                showDeleteChatDialog = true
                                moreMenuExpanded = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Yenile") },
                            onClick = {
                                moreMenuExpanded = false
                                onRefresh()
                            }
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                Text(
                    "${selectedChat?.taskCount ?: 0} görev · ${activeTasks.size} aktif",
                    color = AppGreen,
                    fontSize = 9.sp
                )
                Text("•", color = AppMuted, fontSize = 9.sp)
                Text(
                    snapshot.status,
                    modifier = Modifier.weight(1f),
                    color = if (snapshot.busy) Color(0xFFFFC56D) else AppMuted,
                    fontSize = 9.sp,
                    maxLines = 2
                )
                if (snapshot.busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.width(13.dp).height(13.dp),
                        strokeWidth = 2.dp,
                        color = Color(0xFFFFC56D)
                    )
                }
            }
            snapshot.tasks.take(2).forEach { task ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelectTask(task.id) }
                        .padding(vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        taskStatusLabel(task),
                        color = taskStatusColor(task.status),
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        task.progress.ifBlank { task.prompt },
                        modifier = Modifier.weight(1f),
                        color = AppMuted,
                        fontSize = 9.sp,
                        maxLines = 1
                    )
                }
            }
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = {
                    Text("Örn. VM'yi kontrol et, servis hatalarını bul ve düzelt…", fontSize = 11.sp)
                },
                minLines = 2,
                maxLines = 3,
                textStyle = androidx.compose.ui.text.TextStyle(fontSize = 12.sp),
                shape = RoundedCornerShape(10.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (selectedTask != null && selectedTask.status in setOf("queued", "running", "resuming")) {
                    OutlinedButton(
                        onClick = { onCancelTask(selectedTask.id) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 9.dp, vertical = 5.dp)
                    ) { Text("DURDUR", fontSize = 9.sp) }
                }
                Button(
                    onClick = {
                        onSend(profile, prompt)
                        prompt = ""
                    },
                    enabled = profile != null && prompt.isNotBlank(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 7.dp)
                ) { Text("GÖNDER  ➜", fontSize = 10.sp) }
            }
            if (snapshot.messages.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 132.dp)
                        .clickable { expanded = true }
                        .padding(vertical = 3.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("SOHBET GEÇMİŞİ · Büyütmek için dokun", color = AppGreen, fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                        Text("⛶", color = AppGreen, fontSize = 16.sp)
                    }
                    snapshot.messages.takeLast(3).forEach { message ->
                        Text(
                            "${if (message.role == "user") "SEN" else "AI"}: ${message.content}",
                            color = if (message.role == "user") AppGreen else Color.White,
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            maxLines = 2
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val text = latestAnswer.orEmpty()
                            clipboard.setText(AnnotatedString(text))
                            Toast.makeText(context, "Son yanıt kopyalandı.", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 5.dp)
                    ) { Text("SON YANITI KOPYALA", fontSize = 9.sp) }
                    OutlinedButton(
                        onClick = { expanded = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 5.dp)
                    ) { Text("TAM EKRAN", fontSize = 9.sp) }
                }
            }
            if (profile == null) {
                Text("Emir göndermek için önce bir SSH sunucusu ekle.", color = AppMuted, fontSize = 9.sp)
            }
        }
    }

    if (expanded) {
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize().systemBarsPadding(),
                color = AppBackground
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    VmMiniStatusBar(profile = profile)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                selectedChat?.title ?: "AI SOHBETİ",
                                color = Color.White,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1
                            )
                            Text(snapshot.status, color = AppMuted, fontSize = 11.sp, maxLines = 2)
                        }
                        TextButton(
                            onClick = onCreateChat,
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text("+ YENİ", fontSize = 10.sp, maxLines = 1, softWrap = false)
                        }
                        TextButton(
                            onClick = { expanded = false },
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) {
                            Text("KAPAT", fontSize = 10.sp, maxLines = 1, softWrap = false)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                renameText = selectedChat?.title.orEmpty()
                                showRenameDialog = true
                            },
                            enabled = selectedChat != null,
                            modifier = Modifier.weight(1f).height(36.dp).defaultMinSize(minWidth = 0.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                        ) { Text("ADLANDIR", fontSize = 7.sp, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = { showDeleteChatDialog = true },
                            enabled = selectedChat != null,
                            modifier = Modifier.weight(1f).height(36.dp).defaultMinSize(minWidth = 0.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                        ) { Text("SOHBETİ SİL", color = Color(0xFFFF8A80), fontSize = 7.sp, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = onRefresh,
                            modifier = Modifier.weight(1f).height(36.dp).defaultMinSize(minWidth = 0.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                        ) { Text("YENİLE", fontSize = 7.sp, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(latestAnswer.orEmpty()))
                                Toast.makeText(context, "Son yanıt kopyalandı.", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f).height(36.dp).defaultMinSize(minWidth = 0.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                        ) { Text("SON KOPYA", fontSize = 7.sp, maxLines = 1, softWrap = false) }
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(fullHistory))
                                Toast.makeText(context, "Yüklü mesajlar kopyalandı.", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f).height(36.dp).defaultMinSize(minWidth = 0.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                        ) { Text("TÜM KOPYA", fontSize = 7.sp, maxLines = 1, softWrap = false) }
                    }
                    if (snapshot.hasOlderMessages) {
                        TextButton(onClick = onLoadOlder, modifier = Modifier.fillMaxWidth()) {
                            Text("DAHA ESKİ MESAJLARI YÜKLE", fontSize = 10.sp)
                        }
                    }
                    Card(
                        modifier = Modifier.weight(1.35f).fillMaxWidth().heightIn(min = 260.dp),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(11.dp)
                        ) {
                            items(snapshot.messages, key = { it.id }) { message ->
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        if (message.role == "user") "SEN" else "NEMOTRON",
                                        color = if (message.role == "user") Color(0xFF168255) else Color(0xFF1769AA),
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        message.content,
                                        color = Color(0xFF18212B),
                                        fontSize = answerFontSize.sp,
                                        lineHeight = (answerFontSize * 1.35f).sp
                                    )
                                    if (message.truncated) {
                                        Text("Bu ileti ekranda kısaltıldı.", color = Color(0xFF687381), fontSize = 9.sp)
                                    }
                                }
                            }
                        }
                    }
                    if (snapshot.tasks.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { tasksExpanded = !tasksExpanded }
                                .padding(vertical = 5.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("GÖREVLER · ${snapshot.tasks.size}", color = AppGreen, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            Text(
                                if (tasksExpanded) "KÜÇÜLT  ⌄" else "BÜYÜT  ⌃",
                                color = AppGreen,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .heightIn(max = if (tasksExpanded) 260.dp else 88.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            snapshot.tasks.forEach { task ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSelectTask(task.id) }
                                        .padding(vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        taskStatusLabel(task),
                                        color = taskStatusColor(task.status),
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.width(105.dp)
                                    )
                                    Text(
                                        task.prompt,
                                        modifier = Modifier.weight(1f),
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        maxLines = 1
                                    )
                                    TextButton(onClick = { deleteTaskCandidate = task }) {
                                        Text("SİL", color = Color(0xFFFF8A80), fontSize = 8.sp)
                                    }
                                }
                                if (task.id == snapshot.selectedTaskId) {
                                    Card(
                                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFF343A40)),
                                        shape = RoundedCornerShape(9.dp)
                                    ) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(5.dp)
                                        ) {
                                            Text(
                                                task.progress.ifBlank { task.reply },
                                                color = Color(0xFFF1F3F5),
                                                fontSize = 10.sp
                                            )
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                if (task.status in setOf("queued", "running", "resuming")) {
                                                    TextButton(onClick = { onCancelTask(task.id) }) { Text("DURDUR") }
                                                } else if (task.status in setOf("failed", "cancelled")) {
                                                    TextButton(onClick = { onResumeTask(task.id) }) { Text("CHECKPOINT'TEN DEVAM") }
                                                }
                                                Spacer(Modifier.weight(1f))
                                                Text("${snapshot.checkpoints.size} checkpoint", color = Color(0xFFCFD5DC), fontSize = 9.sp)
                                            }
                                            snapshot.taskEvents.takeLast(3).forEach { event ->
                                                Text(
                                                    "• ${event.message}",
                                                    color = Color(0xFFCFD5DC),
                                                    fontSize = 9.sp,
                                                    maxLines = 2
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("VM'ye yeni komut yaz…") },
                        minLines = 2,
                        maxLines = 4,
                        textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp)
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                onSend(profile, prompt)
                                prompt = ""
                            },
                            enabled = profile != null && prompt.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) { Text("GÖREVİ GÖNDER") }
                        OutlinedButton(onClick = { expanded = false }) { Text("KAPAT") }
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Sohbeti yeniden adlandır") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it.take(80) },
                    label = { Text("Sohbet adı") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (renameText.isNotBlank()) onRenameChat(renameText.trim())
                        showRenameDialog = false
                    }
                ) { Text("KAYDET") }
            },
            dismissButton = { TextButton(onClick = { showRenameDialog = false }) { Text("İPTAL") } },
            containerColor = AppPanel
        )
    }
    if (showDeleteChatDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteChatDialog = false },
            title = { Text("Sohbet silinsin mi?") },
            text = { Text("Bu sohbetin mesajları, görevleri, işlem geçmişi ve checkpoint'leri VM veritabanından silinir. Çalışan görevler sonlandırılır.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteChat()
                    showDeleteChatDialog = false
                }) { Text("SİL", color = Color(0xFFFF8A80)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteChatDialog = false }) { Text("VAZGEÇ") }
            },
            containerColor = AppPanel
        )
    }
    deleteTaskCandidate?.let { task ->
        AlertDialog(
            onDismissRequest = { deleteTaskCandidate = null },
            title = { Text("Görev silinsin mi?") },
            text = { Text("Görevin mesajı, olayları ve checkpoint'leri silinir.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteTask(task.id)
                    deleteTaskCandidate = null
                }) { Text("SİL", color = Color(0xFFFF8A80)) }
            },
            dismissButton = { TextButton(onClick = { deleteTaskCandidate = null }) { Text("İPTAL") } },
            containerColor = AppPanel
        )
    }
}

private fun taskStatusLabel(task: AiTask): String = when (task.status) {
    "queued" -> "BEKLİYOR"
    "running" -> "ÇALIŞIYOR · ${task.step}"
    "resuming" -> "DEVAM EDİYOR"
    "completed" -> "TAMAMLANDI"
    "failed" -> "HATA"
    "cancelled" -> "DURDURULDU"
    else -> task.status.uppercase()
}

private fun taskStatusColor(status: String): Color = when (status) {
    "completed" -> AppGreen
    "failed" -> Color(0xFFFF8A80)
    "cancelled" -> AppMuted
    else -> Color(0xFFFFC56D)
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
