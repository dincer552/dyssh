package com.dincer552.dyssh

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import android.speech.RecognizerIntent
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
import androidx.compose.foundation.background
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
                    Text("DYSSH", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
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
                onLoadOlder = { aiController.loadOlderMessages() },
                onSelectTask = { aiController.selectTask(it) },
                onCancelTask = { aiController.cancelTask(it) },
                onResumeTask = { aiController.resumeTask(it) },
                onRefreshAgentStatus = { aiController.refreshAgentStatus() },
                onRestartAgent = { aiController.restartAgent() }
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
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(profile.name, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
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
    onLoadOlder: () -> Unit,
    onSelectTask: (String) -> Unit,
    onCancelTask: (String) -> Unit,
    onResumeTask: (String) -> Unit,
    onRefreshAgentStatus: () -> Unit,
    onRestartAgent: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var prompt by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf(false) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    var addMenuExpanded by remember { mutableStateOf(false) }
    var taskDetailsExpanded by remember { mutableStateOf(false) }
    var taskListExpanded by remember { mutableStateOf(true) }
    var showRestartAgentDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteChatDialog by remember { mutableStateOf(false) }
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
    val messageListState = androidx.compose.foundation.lazy.rememberLazyListState()

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) prompt = listOf(prompt, spoken).filter { it.isNotBlank() }.joinToString(" ")
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = AppPanel),
        shape = RoundedCornerShape(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("DYSSH AI", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                val runningCount = snapshot.tasks.count { it.status in setOf("running", "resuming") }
                val queuedCount = snapshot.tasks.count { it.status in setOf("queued", "waiting") }
                Text(
                    snapshot.agentRuntimeStatus?.let {
                        "DYSSH AI Agent v${it.dysshAgentVersion} · ${if (it.dysshAgentServiceActive) "Çalışıyor" else it.dysshAgentServiceState}"
                    } ?: snapshot.agentControlMessage ?: "Agent sürümü yükleniyor…",
                    color = if (snapshot.agentRuntimeStatus?.dysshAgentServiceActive == true) AppGreen else AppMuted,
                    fontSize = 10.sp,
                    maxLines = 1
                )
                Text(
                    "$runningCount çalışıyor · $queuedCount sırada · ${snapshot.tasks.size} görev",
                    color = AppMuted,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = { expanded = true },
                enabled = profile != null,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 7.dp)
            ) { Text("SOHBETİ AÇ", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
        }
    }

    if (expanded) {
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier.fillMaxSize().systemBarsPadding(),
                color = Color(0xFFFDFDFD)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text("DYSSH AI", color = Color(0xFF15191F), fontSize = 21.sp, fontWeight = FontWeight.Bold)
                            Text("Sohbetler", color = Color(0xFF737B86), fontSize = 12.sp)
                        }
                        TextButton(onClick = {
                            onCreateChat()
                            taskDetailsExpanded = false
                        }) { Text("+ YENİ", color = Color(0xFF168A5A), fontWeight = FontWeight.SemiBold) }
                        Box {
                            TextButton(onClick = { moreMenuExpanded = true }) {
                                Text("⋮", color = Color(0xFF20252B), fontSize = 22.sp)
                            }
                            DropdownMenu(
                                expanded = moreMenuExpanded,
                                onDismissRequest = { moreMenuExpanded = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Sohbeti yeniden adlandır") },
                                    enabled = selectedChat != null,
                                    onClick = {
                                        renameText = selectedChat?.title.orEmpty()
                                        showRenameDialog = true
                                        moreMenuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Son AI yanıtını kopyala") },
                                    enabled = !latestAnswer.isNullOrBlank(),
                                    onClick = {
                                        clipboard.setText(AnnotatedString(latestAnswer.orEmpty()))
                                        Toast.makeText(context, "Son yanıt kopyalandı.", Toast.LENGTH_SHORT).show()
                                        moreMenuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Tüm sohbeti kopyala") },
                                    enabled = snapshot.messages.isNotEmpty(),
                                    onClick = {
                                        clipboard.setText(AnnotatedString(fullHistory))
                                        Toast.makeText(context, "Sohbet kopyalandı.", Toast.LENGTH_SHORT).show()
                                        moreMenuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Sohbeti sil", color = Color(0xFFCC5555)) },
                                    enabled = selectedChat != null,
                                    onClick = {
                                        showDeleteChatDialog = true
                                        moreMenuExpanded = false
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Yenile") },
                                    onClick = {
                                        onRefresh()
                                        moreMenuExpanded = false
                                    }
                                )
                            }
                        }
                        TextButton(onClick = { expanded = false }) { Text("KAPAT", color = Color(0xFF168A5A)) }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F1F1)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                val agent = snapshot.agentRuntimeStatus
                                Text(
                                    "DYSSH AI Agent · v${agent?.dysshAgentVersion ?: "?"}",
                                    color = Color(0xFF20252B),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1
                                )
                                Text(
                                    if (agent != null) {
                                        "Servis: ${agent.dysshAgentServiceState} · commit ${agent.dysshAgentSourceCommit.take(7)} · SHA ${agent.dysshAgentFingerprint.take(8)}"
                                    } else snapshot.agentControlMessage ?: "DYSSH agent durumu bekleniyor",
                                    color = Color(0xFF68727D),
                                    fontSize = 9.sp,
                                    maxLines = 2
                                )
                                Text(
                                    if (agent != null) {
                                        "ZeroClaw: ${agent.zeroClawVersion} · ${agent.zeroClawServiceState} · ${agent.zeroClawServiceEnabled}"
                                    } else "ZeroClaw sürümü bekleniyor",
                                    color = Color(0xFF68727D),
                                    fontSize = 9.sp,
                                    maxLines = 1
                                )
                                Text(
                                    "DYSSH sohbetleri DYSSH AI Agent servisini kullanır; ZeroClaw ayrı servistir.",
                                    color = Color(0xFF7B838C),
                                    fontSize = 8.sp,
                                    maxLines = 2
                                )
                            }
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(
                                    onClick = onRefreshAgentStatus,
                                    enabled = !snapshot.agentControlBusy,
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 5.dp, vertical = 3.dp)
                                ) { Text("YENİLE", fontSize = 9.sp) }
                                OutlinedButton(
                                    onClick = { showRestartAgentDialog = true },
                                    enabled = !snapshot.agentControlBusy && snapshot.agentRuntimeStatus?.dysshAgentServiceLoaded == true,
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 7.dp, vertical = 4.dp)
                                ) { Text("AGENT'I YENİDEN BAŞLAT", fontSize = 8.sp, maxLines = 1) }
                            }
                        }
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F1F1)),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text("Sohbetler", color = Color(0xFF20252B), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            if (snapshot.chats.isEmpty()) {
                                Text("Henüz sohbet yok. Yeni sohbet oluşturabilirsin.", color = Color(0xFF707984), fontSize = 11.sp)
                            } else {
                                snapshot.chats.take(4).forEachIndexed { index, chat ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth()
                                            .clickable {
                                                onSelectChat(chat.id)
                                                taskDetailsExpanded = false
                                            }
                                            .padding(vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            Text(
                                                chat.title,
                                                color = Color(0xFF20252B),
                                                fontSize = 12.sp,
                                                fontWeight = if (chat.id == snapshot.selectedChatId) FontWeight.Bold else FontWeight.Medium,
                                                maxLines = 1
                                            )
                                            Text(
                                                chat.lastMessage.orEmpty().ifBlank { "Henüz mesaj yok" },
                                                color = Color(0xFF77808A),
                                                fontSize = 9.sp,
                                                maxLines = 1
                                            )
                                        }
                                        val chatStatus = chat.latestTaskStatus
                                            ?: if (chat.activeTaskCount > 0) "running" else null
                                        when (chatStatus) {
                                            "queued", "running", "resuming" -> Surface(
                                                color = Color(0xFFD1E5F3),
                                                shape = RoundedCornerShape(20.dp)
                                            ) {
                                                Text("Çalışıyor", modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = Color(0xFF2366A5), fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                            "completed" -> Surface(
                                                color = Color(0xFFCEEAD7),
                                                shape = RoundedCornerShape(20.dp)
                                            ) {
                                                Text("Tamamlandı", modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = Color(0xFF168255), fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                            "failed" -> Surface(
                                                color = Color(0xFFFBE1E1),
                                                shape = RoundedCornerShape(20.dp)
                                            ) {
                                                Text("Hata", modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = Color(0xFFB43C3C), fontSize = 9.sp, fontWeight = FontWeight.SemiBold)
                                            }
                                            "cancelled" -> Surface(
                                                color = Color(0xFFE7E9EC),
                                                shape = RoundedCornerShape(20.dp)
                                            ) {
                                                Text("Durduruldu", modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = Color(0xFF626B75), fontSize = 9.sp)
                                            }
                                            null -> if (chat.id == snapshot.selectedChatId) Surface(
                                                color = Color(0xFFE7E9EC),
                                                shape = RoundedCornerShape(20.dp)
                                            ) {
                                                Text("Seçili", modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp), color = Color(0xFF626B75), fontSize = 9.sp)
                                            }
                                        }
                                    }
                                    if (index < snapshot.chats.take(4).lastIndex) {
                                        androidx.compose.material3.HorizontalDivider(color = Color(0xFFDDE1E5), thickness = 0.7.dp)
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable(onClick = onCreateChat).padding(vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Yeni sohbet", modifier = Modifier.weight(1f), color = Color(0xFF20252B), fontSize = 12.sp)
                                Text("+", color = Color(0xFF168A5A), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    Card(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        shape = RoundedCornerShape(16.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFE0E0E0))
                    ) {
                        LazyColumn(
                            state = messageListState,
                            modifier = Modifier.fillMaxSize().padding(horizontal = 13.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            if (snapshot.hasOlderMessages) {
                                item(key = "load_older") {
                                    TextButton(onClick = onLoadOlder, modifier = Modifier.fillMaxWidth()) {
                                        Text("DAHA ESKİ MESAJLARI YÜKLE", color = Color(0xFF168A5A), fontSize = 10.sp)
                                    }
                                }
                            }
                            if (snapshot.messages.isEmpty()) {
                                item(key = "empty_chat") {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(7.dp)
                                    ) {
                                        Text("Sohbete başlayalım", color = Color(0xFF20252B), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                                        Text("VM'ye bir komut yaz veya soru sor.", color = Color(0xFF737B86), fontSize = 12.sp)
                                    }
                                }
                            }
                            items(snapshot.messages, key = { it.id }) { message ->
                                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    val messageTask = message.taskId?.let { taskId ->
                                        snapshot.tasks.firstOrNull { it.id == taskId }
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            if (message.role == "user") "Sen" else "AI",
                                            color = Color(0xFF20252B),
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Spacer(Modifier.weight(1f))
                                        if (message.role == "assistant" && messageTask != null) {
                                            val badgeBackground = when (messageTask.status) {
                                                "completed" -> Color(0xFFCEEAD7)
                                                "failed" -> Color(0xFFFBE1E1)
                                                "cancelled" -> Color(0xFFE7E9EC)
                                                else -> Color(0xFFD1E5F3)
                                            }
                                            val badgeText = when (messageTask.status) {
                                                "completed" -> Color(0xFF168255)
                                                "failed" -> Color(0xFFB43C3C)
                                                "cancelled" -> Color(0xFF626B75)
                                                else -> Color(0xFF2366A5)
                                            }
                                            Surface(color = badgeBackground, shape = RoundedCornerShape(20.dp)) {
                                                Text(
                                                    taskBadgeLabel(messageTask),
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                                    color = badgeText,
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.SemiBold
                                                )
                                            }
                                        }
                                        if (message.role == "assistant") {
                                            TextButton(
                                                onClick = { clipboard.setText(AnnotatedString(message.content)) },
                                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp, vertical = 0.dp)
                                            ) { Text("KOPYALA", color = Color(0xFF168A5A), fontSize = 9.sp) }
                                        }
                                    }
                                    Text(
                                        message.content,
                                        color = Color(0xFF20252B),
                                        fontSize = answerFontSize.sp,
                                        lineHeight = (answerFontSize * 1.4f).sp
                                    )
                                    if (message.truncated) {
                                        Text("Mesajın devamı için eski mesajları yükle.", color = Color(0xFF77808A), fontSize = 9.sp)
                                    }
                                    androidx.compose.material3.HorizontalDivider(color = Color(0xFFE9ECEF), thickness = 0.7.dp)
                                }
                            }
                            if (snapshot.busy) {
                                item(key = "working") {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = Color(0xFF168A5A))
                                        Text(snapshot.status, color = Color(0xFF737B86), fontSize = 11.sp)
                                    }
                                }
                            }
                        }
                    }

                    if (snapshot.tasks.isNotEmpty()) {
                        val runningTasks = snapshot.tasks
                            .filter { it.status in setOf("running", "resuming") }
                            .sortedBy { it.createdAt }
                        val queuedTasks = snapshot.tasks
                            .filter { it.status in setOf("queued", "waiting") }
                            .sortedBy { it.createdAt }
                        val historyTasks = snapshot.tasks
                            .filterNot { it.status in setOf("running", "resuming", "queued") }
                            .sortedByDescending { it.createdAt }
                            .take(5)

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFF1F1F1)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { taskListExpanded = !taskListExpanded },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Görevler · ${snapshot.tasks.size}", modifier = Modifier.weight(1f), color = Color(0xFF20252B), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                    Text(
                                        "${runningTasks.size} aktif · ${queuedTasks.size} sırada · ${historyTasks.size} geçmiş",
                                        color = Color(0xFF68727D),
                                        fontSize = 9.sp
                                    )
                                    Text(if (taskListExpanded) " ▴" else " ▾", color = Color(0xFF626B75), fontSize = 11.sp)
                                }
                                if (taskListExpanded) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().heightIn(max = 138.dp).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        if (runningTasks.isNotEmpty()) {
                                            Text("ÇALIŞAN", color = Color(0xFF2366A5), fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                            runningTasks.forEach { task ->
                                                TaskListRow(task, selected = task.id == snapshot.selectedTaskId, onClick = { onSelectTask(task.id) })
                                            }
                                        }
                                        if (queuedTasks.isNotEmpty()) {
                                            Text("SIRADAKİLER", color = Color(0xFF9A6A1C), fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                            queuedTasks.forEachIndexed { index, task ->
                                                TaskListRow(task, selected = task.id == snapshot.selectedTaskId, queuePosition = index + 1, onClick = { onSelectTask(task.id) })
                                            }
                                        }
                                        if (historyTasks.isNotEmpty()) {
                                            Text("SON GEÇMİŞ", color = Color(0xFF68727D), fontSize = 8.sp, fontWeight = FontWeight.Bold)
                                            historyTasks.forEach { task ->
                                                TaskListRow(task, selected = task.id == snapshot.selectedTaskId, onClick = { onSelectTask(task.id) })
                                            }
                                        }
                                    }
                                }
                                if (selectedTask != null) {
                                    androidx.compose.material3.HorizontalDivider(color = Color(0xFFDDE1E5), thickness = 0.7.dp)
                                    Row(
                                        modifier = Modifier.fillMaxWidth().clickable { taskDetailsExpanded = !taskDetailsExpanded },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Seçili görev: ${taskStatusLabel(selectedTask)}", modifier = Modifier.weight(1f), color = Color(0xFF20252B), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                                        Text(if (taskDetailsExpanded) "Ayrıntıyı gizle ▴" else "Ayrıntı ▾", color = Color(0xFF626B75), fontSize = 9.sp)
                                    }
                                    Text(
                                        selectedTask.progress.ifBlank { selectedTask.prompt },
                                        color = Color(0xFF48515B),
                                        fontSize = 9.sp,
                                        maxLines = if (taskDetailsExpanded) 3 else 1
                                    )
                                    if (taskDetailsExpanded) {
                                        snapshot.taskEvents.takeLast(8).forEach { event ->
                                            Text("• ${event.message}", color = Color(0xFF48515B), fontSize = 9.sp)
                                        }
                                        snapshot.checkpoints.takeLast(4).forEach { checkpoint ->
                                            Text("✓ ${checkpoint.summary}", color = Color(0xFF48515B), fontSize = 9.sp)
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            if (selectedTask.status in setOf("queued", "running", "resuming")) {
                                                OutlinedButton(
                                                    onClick = { onCancelTask(selectedTask.id) },
                                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                                ) { Text("DURDUR", fontSize = 9.sp) }
                                            } else if (selectedTask.status in setOf("failed", "cancelled")) {
                                                OutlinedButton(
                                                    onClick = { onResumeTask(selectedTask.id) },
                                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                                ) { Text("CHECKPOINT'TEN DEVAM", fontSize = 9.sp) }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Surface(color = Color.White, shape = RoundedCornerShape(28.dp), shadowElevation = 1.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 7.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Box {
                                TextButton(
                                    onClick = { addMenuExpanded = true },
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 7.dp, vertical = 5.dp)
                                ) { Text("+", color = Color(0xFF20252B), fontSize = 23.sp) }
                                DropdownMenu(expanded = addMenuExpanded, onDismissRequest = { addMenuExpanded = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Yeni sohbet") },
                                        onClick = {
                                            onCreateChat()
                                            addMenuExpanded = false
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Son yanıtı kopyala") },
                                        enabled = !latestAnswer.isNullOrBlank(),
                                        onClick = {
                                            clipboard.setText(AnnotatedString(latestAnswer.orEmpty()))
                                            addMenuExpanded = false
                                        }
                                    )
                                }
                            }
                            Box(modifier = Modifier.weight(1f).heightIn(min = 42.dp, max = 104.dp), contentAlignment = Alignment.CenterStart) {
                                if (prompt.isEmpty()) Text("Mesaj yaz…", color = Color(0xFF8A929B), fontSize = 14.sp)
                                androidx.compose.foundation.text.BasicTextField(
                                    value = prompt,
                                    onValueChange = { prompt = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    textStyle = androidx.compose.ui.text.TextStyle(color = Color(0xFF20252B), fontSize = 14.sp),
                                    maxLines = 4
                                )
                            }
                            TextButton(
                                onClick = {
                                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                                    runCatching { speechLauncher.launch(intent) }.onFailure {
                                        Toast.makeText(context, "Sesli yazma bu cihazda kullanılamıyor.", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 5.dp, vertical = 5.dp)
                            ) { Text("🎙", fontSize = 18.sp) }
                            Button(
                                onClick = {
                                    onSend(profile, prompt)
                                    prompt = ""
                                },
                                enabled = profile != null && prompt.isNotBlank(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF356AE6),
                                    disabledContainerColor = Color(0xFFD5DAE1)
                                ),
                                shape = RoundedCornerShape(50),
                                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 13.dp, vertical = 10.dp)
                            ) { Text("➤", color = Color.White, fontSize = 17.sp) }
                        }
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
                TextButton(onClick = {
                    if (renameText.isNotBlank()) onRenameChat(renameText.trim())
                    showRenameDialog = false
                }) { Text("KAYDET") }
            },
            dismissButton = { TextButton(onClick = { showRenameDialog = false }) { Text("İPTAL") } },
            containerColor = Color.White
        )
    }
    if (showRestartAgentDialog) {
        AlertDialog(
            onDismissRequest = { showRestartAgentDialog = false },
            title = { Text("DYSSH AI Agent yeniden başlatılsın mı?") },
            text = {
                Text("DYSSH sohbet ve görev servisi yeniden başlatılacak. Görevler SQLite veritabanında checkpoint ile saklanır; servis açılınca yarım kalan görevler devam ettirilmek üzere kuyruğa alınır. Tamamlanmamış araç çağrılarının sonucu belirsiz olabilir; otomatik tekrar çalıştırılmaz, önce mevcut durum kontrol edilir.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestartAgentDialog = false
                        onRestartAgent()
                    },
                    enabled = !snapshot.agentControlBusy
                ) { Text("YENİDEN BAŞLAT", color = Color(0xFFCC5555)) }
            },
            dismissButton = { TextButton(onClick = { showRestartAgentDialog = false }) { Text("İPTAL") } },
            containerColor = Color.White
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
                }) { Text("SİL", color = Color(0xFFCC5555)) }
            },
            dismissButton = { TextButton(onClick = { showDeleteChatDialog = false }) { Text("VAZGEÇ") } },
            containerColor = Color.White
        )
    }
}

private fun taskBadgeLabel(task: AiTask): String = when (task.status) {
    "queued", "waiting" -> "Sırada"
    "running" -> "Çalışıyor"
    "resuming" -> "Devam ediyor"
    "completed" -> "Tamamlandı"
    "failed" -> "Hata"
    "cancelled" -> "Durduruldu"
    "lost" -> "Kesildi"
    else -> "Durum bilinmiyor"
}

private fun taskStatusLabel(task: AiTask): String = when (task.status) {
    "queued", "waiting" -> "SIRADA"
    "running" -> "ÇALIŞIYOR · ${task.step}"
    "resuming" -> "DEVAM EDİYOR"
    "completed" -> "TAMAMLANDI"
    "failed" -> "HATA"
    "cancelled" -> "İPTAL"
    "lost" -> "KESİLDİ"
    else -> task.status.uppercase()
}

private fun taskStatusColor(status: String): Color = when (status) {
    "completed" -> AppGreen
    "failed", "lost" -> Color(0xFFFF8A80)
    "cancelled" -> AppMuted
    "running", "resuming" -> Color(0xFF6BA8E8)
    else -> Color(0xFFFFC56D)
}

@Composable
private fun TaskListRow(
    task: AiTask,
    selected: Boolean,
    queuePosition: Int? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(
                if (selected) Color(0xFFE3F0E8) else Color.Transparent,
                RoundedCornerShape(7.dp)
            )
            .padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (queuePosition != null) {
            Text("$queuePosition.", color = Color(0xFF9A6A1C), fontSize = 9.sp, fontWeight = FontWeight.Bold)
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                task.prompt.ifBlank { task.id }.take(90),
                color = Color(0xFF20252B),
                fontSize = 9.sp,
                maxLines = 1
            )
            Text(
                task.progress.ifBlank { task.phase.ifBlank { task.createdAt } }.take(100),
                color = Color(0xFF68727D),
                fontSize = 8.sp,
                maxLines = 1
            )
        }
        Text(
            taskBadgeLabel(task),
            color = when (task.status) {
                "completed" -> Color(0xFF168255)
                "failed", "lost" -> Color(0xFFB43C3C)
                "cancelled" -> Color(0xFF626B75)
                "queued", "waiting" -> Color(0xFF9A6A1C)
                else -> Color(0xFF2366A5)
            },
            fontSize = 8.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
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
