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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.FloatingActionButton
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

            AiCommandPanel(
                profile = profiles.firstOrNull(),
                snapshot = aiSnapshot,
                answerFontSize = selectedAiFontSize,
                onAnswerFontSizeChange = { selectedAiFontSize = it },
                onSend = { server, prompt, images -> aiController.send(server, prompt, images) },
                onCreateChat = { aiController.createChat() },
                onSelectChat = { aiController.selectChat(it) },
                onRenameChat = { aiController.renameChat(it) },
                onDeleteChat = { aiController.deleteChat(it) },
                onRefresh = { aiController.refreshChats() },
                onLoadOlder = { aiController.loadOlderMessages() },
                onSelectTask = { aiController.selectTask(it) },
                onCancelTask = { aiController.cancelTask(it) },
                onResumeTask = { aiController.resumeTask(it) },
                onRefreshAgentStatus = { aiController.refreshAgentStatus() },
                onRefreshGatewayStatus = { aiController.refreshGatewayStatus() },
                onTestGatewayConnection = { aiController.testGatewayConnection() },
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
                    Spacer(Modifier.height(6.dp))
                    Text("AI sohbet yazı boyutu", color = Ink, fontWeight = FontWeight.SemiBold)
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
 profile:SshServerProfile?, snapshot:AiAgentController.Snapshot, answerFontSize:Float, onAnswerFontSizeChange:(Float)->Unit,
 onSend:(SshServerProfile?,String,List<android.net.Uri>)->Unit, onCreateChat:()->Unit, onSelectChat:(String)->Unit, onRenameChat:(String)->Unit,
 onDeleteChat:(String)->Unit, onRefresh:()->Unit, onLoadOlder:()->Unit, onSelectTask:(String)->Unit,
 onCancelTask:(String)->Unit, onResumeTask:(String)->Unit, onRefreshAgentStatus:()->Unit, onRefreshGatewayStatus:()->Unit, onTestGatewayConnection:()->Unit, onRestartAgent:()->Unit
) {
 val context=LocalContext.current
 val wideLayout=context.resources.configuration.screenWidthDp>=840
 val clipboard=LocalClipboardManager.current
 var prompt by remember { mutableStateOf("") }
 var selectedImageUris by remember { mutableStateOf<List<android.net.Uri>>(emptyList()) }
 val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
  if (uris.isNotEmpty()) {
   val accepted = uris.take(4)
   accepted.forEach { uri -> runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
   selectedImageUris = (selectedImageUris + accepted).distinct().take(4)
  }
 }
 var historyQuery by remember(snapshot.selectedChatId) { mutableStateOf("") }
 var expanded by remember { mutableStateOf(false) }
 var chatListOpen by remember { mutableStateOf(false) }
 var historyOpen by remember { mutableStateOf(false) }
 var menuOpen by remember { mutableStateOf(false) }
 var renameOpen by remember { mutableStateOf(false) }
 var deleteCandidate by remember { mutableStateOf<AiConversation?>(null) }
 var restartOpen by remember { mutableStateOf(false) }
 var connectionSettingsOpen by remember { mutableStateOf(false) }
 var renameText by remember(snapshot.selectedChatId) { mutableStateOf(snapshot.chats.firstOrNull { it.id==snapshot.selectedChatId }?.title.orEmpty()) }
 val selectedChat=snapshot.chats.firstOrNull { it.id==snapshot.selectedChatId }
 val latestAnswer=snapshot.messages.lastOrNull { it.role=="assistant" }?.content
 val allText=snapshot.messages.joinToString("\n\n") { "${if(it.role=="user") "SEN" else "ZEROCLAW"}:\n${it.content}" }
 val messageState=androidx.compose.foundation.lazy.rememberLazyListState()
 val panelScope=rememberCoroutineScope()
 val lastMessageId=snapshot.messages.lastOrNull()?.id
 LaunchedEffect(lastMessageId,snapshot.busy) {
  val lastVisibleIndex = messageState.layoutInfo.totalItemsCount - 1
  if (lastVisibleIndex >= 0) messageState.animateScrollToItem(lastVisibleIndex)
 }
 val speech=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
  if(result.resultCode==Activity.RESULT_OK) result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { spoken -> if(spoken.isNotBlank()) prompt=listOf(prompt,spoken).filter { it.isNotBlank() }.joinToString(" ") }
 }
 Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=Color.White),shape=RoundedCornerShape(18.dp),border=androidx.compose.foundation.BorderStroke(1.dp,Line)) {
  Row(Modifier.fillMaxWidth().padding(15.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
   Surface(color=Color(0xFFE5F4EC),shape=RoundedCornerShape(13.dp)){Text("✦",Modifier.padding(horizontal=12.dp,vertical=8.dp),color=AppGreen,fontSize=20.sp)}
   Column(Modifier.weight(1f)) {
    Text("Zero AI",color=Ink,fontSize=18.sp,fontWeight=FontWeight.Bold)
    Text("Native ZeroClaw WebSocket · NVIDIA",color=AppMuted,fontSize=11.sp,maxLines=2)
   }
   Button(onClick={expanded=true},enabled=profile!=null,shape=RoundedCornerShape(12.dp)){Text("Tasklar")}
  }
 }
 if(expanded) Dialog(onDismissRequest={expanded=false},properties=DialogProperties(usePlatformDefaultWidth=false, decorFitsSystemWindows=false)) {
  Surface(Modifier.fillMaxSize().systemBarsPadding().imePadding(),color=Color(0xFFF5F7F5)) {
   Column(Modifier.fillMaxSize().padding(horizontal=15.dp,vertical=9.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
     Surface(color=Color(0xFFE5F4EC),shape=RoundedCornerShape(12.dp)){Text("✦",Modifier.padding(9.dp),color=AppGreen,fontSize=18.sp)}
     Column(Modifier.weight(1f).padding(start=9.dp)){Text("Zero AI",color=Ink,fontSize=18.sp,fontWeight=FontWeight.Bold);Text("ZeroClaw ops · NVIDIA",color=AppMuted,fontSize=10.sp)}
     Box {
      TextButton(onClick={menuOpen=true}){Text("⋮",color=Ink,fontSize=22.sp)}
      DropdownMenu(expanded=menuOpen,onDismissRequest={menuOpen=false}) {
       DropdownMenuItem(text={Text("Task adını değiştir")},enabled=selectedChat!=null,onClick={renameText=selectedChat?.title.orEmpty();renameOpen=true;menuOpen=false})
       DropdownMenuItem(text={Text("Son yanıtı kopyala")},enabled=!latestAnswer.isNullOrBlank(),onClick={clipboard.setText(AnnotatedString(latestAnswer.orEmpty()));menuOpen=false})
       DropdownMenuItem(text={Text("Yüklenen mesajları kopyala")},enabled=snapshot.messages.isNotEmpty(),onClick={clipboard.setText(AnnotatedString(allText));menuOpen=false})
       DropdownMenuItem(text={Text("Bağlantı ayarları")},onClick={connectionSettingsOpen=true;menuOpen=false})
       DropdownMenuItem(text={Text("Durumu yenile")},onClick={onRefreshAgentStatus();onRefreshGatewayStatus();onRefresh();menuOpen=false})
       DropdownMenuItem(text={Text("Task'ı sil",color=Color(0xFFB54747))},enabled=selectedChat!=null,onClick={deleteCandidate=selectedChat;menuOpen=false})
      }
     }
     TextButton(onClick={expanded=false}){Text("Kapat",color=AppGreen)}
    }
    Row(Modifier.fillMaxWidth().weight(1f),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
     if(wideLayout) ConversationSidebar(snapshot.chats,snapshot.selectedChatId,onSelectChat,onCreateChat,onDeleteChat,Modifier.width(250.dp).fillMaxHeight())
     Column(Modifier.weight(1f).fillMaxHeight(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
     if(!wideLayout) {
    Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=Color.White),shape=RoundedCornerShape(14.dp),border=androidx.compose.foundation.BorderStroke(1.dp,Line)) {
     Column(Modifier.fillMaxWidth().padding(horizontal=9.dp,vertical=8.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
      Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
       Button(
        onClick={chatListOpen=!chatListOpen},
        modifier=Modifier.weight(1f).heightIn(min=54.dp),
        shape=RoundedCornerShape(12.dp),
        colors=ButtonDefaults.buttonColors(containerColor=AppGreen,contentColor=Color.White),
        contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=12.dp,vertical=7.dp)
       ) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
         Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
          Text(selectedChat?.title?:"Task seç",color=Color.White,fontSize=14.sp,fontWeight=FontWeight.Bold,maxLines=1)
          Text("${snapshot.chats.size} task · ${snapshot.messages.size} mesaj",color=Color.White.copy(alpha=.9f),fontSize=10.sp,maxLines=1)
         }
         Text(if(chatListOpen)"▲" else "▼",color=Color.White,fontSize=23.sp,fontWeight=FontWeight.Black)
        }
       }
       Button(
        onClick=onCreateChat,
        modifier=Modifier.heightIn(min=54.dp),
        shape=RoundedCornerShape(12.dp),
        colors=ButtonDefaults.buttonColors(containerColor=AppGreen,contentColor=Color.White),
        contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=15.dp,vertical=8.dp)
       ) {
        Text("+ Task",color=Color.White,fontSize=14.sp,fontWeight=FontWeight.Bold)
       }
      }
      if(chatListOpen) {
       androidx.compose.material3.HorizontalDivider(color=Line)
       snapshot.chats.forEach { chat ->
        Row(Modifier.fillMaxWidth().padding(vertical=3.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
         Column(Modifier.weight(1f).clickable { onSelectChat(chat.id);chatListOpen=false }.padding(vertical=7.dp)) {
          Text(chat.title,color=if(chat.id==snapshot.selectedChatId) AppGreen else Ink,fontSize=12.sp,maxLines=1)
          Text(chat.lastMessage.orEmpty().ifBlank{"Henüz mesaj yok"},color=AppMuted,fontSize=10.sp,maxLines=2)
         }
         TextButton(onClick={deleteCandidate=chat},contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=7.dp,vertical=2.dp)) {
          Text("Sil",color=Color(0xFFB54747),fontSize=10.sp)
         }
         Text("›",color=AppMuted)
        }
       }
      }
     }
    }
     }
    Box(Modifier.weight(1f).fillMaxWidth()) {
     LazyColumn(state=messageState,modifier=Modifier.fillMaxSize(),verticalArrangement=Arrangement.spacedBy(11.dp),contentPadding=androidx.compose.foundation.layout.PaddingValues(vertical=7.dp,horizontal=2.dp)) {
      if(snapshot.hasOlderMessages)item{TextButton(onClick=onLoadOlder,enabled=!snapshot.historyLoading,modifier=Modifier.fillMaxWidth()){if(snapshot.historyLoading)CircularProgressIndicator(Modifier.size(14.dp),strokeWidth=2.dp,color=AppGreen) else Text("Daha eski mesajları yükle",color=AppGreen)}}
      if(snapshot.messages.isEmpty()&&!snapshot.busy)item {
       Column(Modifier.fillMaxWidth().padding(vertical=38.dp),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(7.dp)) {
        Surface(color=Color(0xFFE5F4EC),shape=RoundedCornerShape(30.dp)){Text("✦",Modifier.padding(horizontal=18.dp,vertical=12.dp),color=AppGreen,fontSize=28.sp)}
        Text("Nasıl yardımcı olayım?",color=Ink,fontSize=18.sp,fontWeight=FontWeight.SemiBold)
        Text("Mesajını gönder; ZeroClaw yanıtlasın.",color=AppMuted,fontSize=12.sp)
       }
      }
      items(snapshot.messages,key={it.id}) { message ->
       val mine=message.role=="user"
       Row(Modifier.fillMaxWidth(),horizontalArrangement=if(mine) Arrangement.End else Arrangement.Start) {
        Column(Modifier.fillMaxWidth(.9f),horizontalAlignment=if(mine) Alignment.End else Alignment.Start,verticalArrangement=Arrangement.spacedBy(3.dp)) {
         Text(if(mine)"SEN" else "ZEROCLAW",color=AppMuted,fontSize=9.sp,fontWeight=FontWeight.Bold)
         Card(colors=CardDefaults.cardColors(containerColor=if(mine) Color(0xFFE5F4EC) else Color.White),shape=RoundedCornerShape(15.dp),border=if(mine)null else androidx.compose.foundation.BorderStroke(1.dp,Line)) {
          Column(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=10.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
           Text(message.content,color=Ink,fontSize=answerFontSize.sp,lineHeight=(answerFontSize*1.4f).sp)
           if(message.truncated)Text("Mesaj kısaltıldı.",color=AppMuted,fontSize=10.sp)
          }
         }
         if(!mine)TextButton(onClick={clipboard.setText(AnnotatedString(message.content))},contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=2.dp,vertical=0.dp)){Text("Kopyala",color=AppGreen,fontSize=10.sp)}
        }
       }
      }
      if(snapshot.busy)item { Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){CircularProgressIndicator(Modifier.size(15.dp),strokeWidth=2.dp,color=AppGreen);Text(snapshot.status,color=AppMuted,fontSize=11.sp)} }
     }
     val lastContentIndex = (messageState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
     if (messageState.layoutInfo.totalItemsCount > 2 && messageState.firstVisibleItemIndex < lastContentIndex - 1) {
      androidx.compose.material3.FloatingActionButton(
       onClick={panelScope.launch { messageState.animateScrollToItem(lastContentIndex) }},
       modifier=Modifier.align(Alignment.BottomEnd).padding(10.dp).size(42.dp),
       containerColor=Color.White,
       contentColor=AppGreen,
       elevation=androidx.compose.material3.FloatingActionButtonDefaults.elevation(3.dp)
      ) { Text("⌄",fontSize=23.sp,fontWeight=FontWeight.Bold) }
     }
    }
    if(snapshot.tasks.isNotEmpty()) {
     val active=snapshot.tasks.count{it.status in setOf("queued","running","resuming")}
     Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=Color.White),shape=RoundedCornerShape(14.dp),border=androidx.compose.foundation.BorderStroke(1.dp,Line)) {
      Column(Modifier.fillMaxWidth().padding(horizontal=11.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
       Row(Modifier.fillMaxWidth().clickable{historyOpen=!historyOpen},verticalAlignment=Alignment.CenterVertically) {
        Column(Modifier.weight(1f)){Text("İstek geçmişi",color=Ink,fontSize=11.sp,fontWeight=FontWeight.SemiBold);Text("${snapshot.tasks.size} mesaj çifti · $active etkin",color=AppMuted,fontSize=9.sp)}
        Text(if(historyOpen)"Gizle ▴" else "Göster ▾",color=AppGreen,fontSize=10.sp)
       }
       if(historyOpen) {
        androidx.compose.material3.HorizontalDivider(color=Line)
        OutlinedTextField(value=historyQuery,onValueChange={historyQuery=it.take(120)},modifier=Modifier.fillMaxWidth(),label={Text("Yüklenen geçmişte ara")},singleLine=true)
        val matches=snapshot.tasks.asReversed().filter { task -> historyQuery.isBlank() || task.prompt.contains(historyQuery,true) || task.reply.contains(historyQuery,true) }.take(8)
        matches.forEachIndexed { i,task ->
         Row(Modifier.fillMaxWidth().clickable{onSelectTask(task.id)}.padding(vertical=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
          Surface(color=Color(0xFFE5F4EC),shape=RoundedCornerShape(8.dp)){Text("${snapshot.tasks.size-i}",Modifier.padding(horizontal=7.dp,vertical=4.dp),color=AppGreen,fontSize=9.sp,fontWeight=FontWeight.Bold)}
          Text(task.prompt,Modifier.weight(1f),color=Ink,fontSize=10.sp,maxLines=2)
          Text(taskBadgeLabel(task),color=if(task.status=="completed")AppGreen else Color(0xFF936A25),fontSize=9.sp)
         }
         if(task.id==snapshot.selectedTaskId) {
          Text("Durum: ${task.progress.ifBlank{taskBadgeLabel(task)}}",Modifier.padding(start=30.dp),color=AppMuted,fontSize=9.sp)
          if(task.reply.isNotBlank()) Text(task.reply,Modifier.padding(start=30.dp),color=Ink,fontSize=10.sp,maxLines=3)
         }
        }
       }
      }
     }
    }
    if(snapshot.taskEvents.isNotEmpty()) {
     Card(Modifier.fillMaxWidth(),colors=CardDefaults.cardColors(containerColor=Color.White),shape=RoundedCornerShape(13.dp),border=androidx.compose.foundation.BorderStroke(1.dp,Line)) {
      Column(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=7.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
       Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text("Canlı ZeroClaw işlemleri",Modifier.weight(1f),color=Ink,fontSize=11.sp,fontWeight=FontWeight.SemiBold)
        Text("WS · ${snapshot.taskEvents.size}",color=AppGreen,fontSize=9.sp)
       }
       androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max=150.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
        items(snapshot.taskEvents.takeLast(30),key={it.id}) { event ->
         Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
          Text(event.time,color=AppMuted,fontSize=9.sp)
          Text(event.type.uppercase(),color=if(event.type=="error")Color(0xFFB54747) else AppGreen,fontSize=9.sp,fontWeight=FontWeight.SemiBold)
          Text(event.message,color=Ink,fontSize=10.sp,modifier=Modifier.weight(1f))
         }
        }
       }
      }
     }
    }
    Surface(color=Color.White,shape=RoundedCornerShape(17.dp),shadowElevation=2.dp,border=androidx.compose.foundation.BorderStroke(1.dp,Line)) {
     Row(Modifier.fillMaxWidth().padding(horizontal=5.dp,vertical=4.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
      androidx.compose.material3.IconButton(
       onClick={ imagePicker.launch(arrayOf("image/*")) },
       enabled=!snapshot.busy,
       modifier=Modifier.size(42.dp)
      ) {
       Text("+",color=AppGreen,fontSize=25.sp,fontWeight=FontWeight.Medium)
      }
      Box(Modifier.weight(1f).heightIn(min=40.dp,max=100.dp),contentAlignment=Alignment.CenterStart) {
       if(prompt.isEmpty() && selectedImageUris.isEmpty())Text("Mesajını yaz…",color=AppMuted,fontSize=14.sp)
       if(selectedImageUris.isNotEmpty()) {
        Row(Modifier.align(Alignment.TopStart).padding(top=1.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
         selectedImageUris.forEachIndexed { index, uri ->
          Surface(color=Color(0xFFE5F4EC),shape=RoundedCornerShape(8.dp)) {
           Row(Modifier.padding(horizontal=6.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
            Text("Resim ${index+1}",color=AppGreen,fontSize=9.sp)
            Text(" ×",Modifier.clickable { selectedImageUris=selectedImageUris.filterNot { it==uri } },color=Color(0xFFB54747),fontSize=11.sp)
           }
          }
         }
        }
       }
       androidx.compose.foundation.text.BasicTextField(prompt,{prompt=it},Modifier.fillMaxWidth().padding(vertical=7.dp),textStyle=androidx.compose.ui.text.TextStyle(color=Ink,fontSize=14.sp),maxLines=5)
      }
      TextButton(onClick={
       val intent=Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE,"tr-TR")
       runCatching{speech.launch(intent)}.onFailure{Toast.makeText(context,"Sesli yazma bu cihazda kullanılamıyor.",Toast.LENGTH_SHORT).show()}
      },contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=4.dp)){Text("🎙",fontSize=16.sp)}
      Button(
       onClick={
        onSend(profile,prompt.trim(),selectedImageUris)
        prompt=""
        selectedImageUris=emptyList()
       },
       enabled=profile!=null&&(prompt.isNotBlank()||selectedImageUris.isNotEmpty())&&!snapshot.busy,
       shape=RoundedCornerShape(13.dp),
       contentPadding=androidx.compose.foundation.layout.PaddingValues(horizontal=13.dp,vertical=9.dp)
      ){Text("➤",color=Color.White)}
     }
    }
     }
    }
   }
  }
 }
 if(renameOpen) AlertDialog(onDismissRequest={renameOpen=false},title={Text("Task adını değiştir")},text={OutlinedTextField(renameText,{renameText=it.take(80)},label={Text("Task adı")},singleLine=true)},confirmButton={TextButton(onClick={if(renameText.isNotBlank())onRenameChat(renameText.trim());renameOpen=false}){Text("Kaydet")}},dismissButton={TextButton(onClick={renameOpen=false}){Text("İptal")}},containerColor=Color.White)
 deleteCandidate?.let { candidate ->
  AlertDialog(
   onDismissRequest={deleteCandidate=null},
   title={Text("Task silinsin mi?")},
   text={Text("\"${candidate.title}\" taskı ve ZeroClaw VM üzerindeki tüm oturum geçmişi kalıcı olarak silinecek.")},
   confirmButton={TextButton(onClick={onDeleteChat(candidate.id);deleteCandidate=null}){Text("VM'den sil",color=Color(0xFFB54747))}},
   dismissButton={TextButton(onClick={deleteCandidate=null}){Text("Vazgeç")}},
   containerColor=Color.White
  )
 }
 if(connectionSettingsOpen) AlertDialog(
  onDismissRequest={connectionSettingsOpen=false},
  title={Text("ZeroClaw bağlantı ayarları")},
  text={
   Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(7.dp)) {
     Box(Modifier.size(8.dp).background(if(snapshot.gatewayTestSuccess==false)Color(0xFFB54747) else AppGreen,RoundedCornerShape(50)))
     Text(snapshot.gatewayTestMessage ?: "Native WebSocket bağlantısı kullanılıyor",color=AppMuted,fontSize=11.sp)
    }
    Text("zeroclaw.dinceryuksek.com",color=Ink,fontSize=11.sp)
    Text("İlk eşleştirme SSH üzerinden yapılır; Gateway tokenı Android Keystore'da saklanır.",color=AppMuted,fontSize=10.sp)
    snapshot.agentControlMessage?.let { Text(it,color=AppMuted,fontSize=10.sp) }
    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
     TextButton(onClick=onTestGatewayConnection,enabled=profile!=null&&!snapshot.gatewayTestBusy) {
      if(snapshot.gatewayTestBusy) CircularProgressIndicator(Modifier.size(13.dp),strokeWidth=2.dp,color=AppGreen) else Text("Bağlantıyı test et",fontSize=10.sp)
     }
     TextButton(onClick={restartOpen=true;connectionSettingsOpen=false},enabled=!snapshot.agentControlBusy&&snapshot.agentRuntimeStatus?.zeroClawServiceLoaded==true) { Text("ZeroClaw yeniden başlat",fontSize=10.sp) }
    }
   }
  },
  confirmButton={TextButton(onClick={connectionSettingsOpen=false}){Text("Kapat")}},
  containerColor=Color.White
 )
 if(restartOpen) AlertDialog(onDismissRequest={restartOpen=false},title={Text("ZeroClaw yeniden başlatılsın mı?")},text={Text("Yeni yanıt üretimi kısa süreliğine durabilir.")},confirmButton={TextButton(onClick={onRestartAgent;restartOpen=false}){Text("Yeniden başlat",color=Color(0xFFB54747))}},dismissButton={TextButton(onClick={restartOpen=false}){Text("İptal")}},containerColor=Color.White)
}

@Composable
private fun ConversationSidebar(
    chats: List<AiConversation>,
    selectedChatId: String?,
    onSelectChat: (String) -> Unit,
    onCreateChat: () -> Unit,
    onDeleteChat: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = Color.White),
        shape = RoundedCornerShape(14.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, Line)
    ) {
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Tasklar", Modifier.weight(1f), color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                TextButton(onClick = onCreateChat) { Text("+ Yeni", color = AppGreen) }
            }
            androidx.compose.material3.HorizontalDivider(color = Line)
            if (chats.isEmpty()) {
                Text("Henüz task yok.", color = AppMuted, fontSize = 12.sp)
            } else {
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    items(chats, key = { it.id }) { chat ->
                        val selected = chat.id == selectedChatId
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (selected) Color(0xFFE5F4EC) else Color.Transparent, RoundedCornerShape(10.dp))
                                .padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Column(
                                Modifier.weight(1f).clickable { onSelectChat(chat.id) }
                                    .padding(horizontal = 3.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Text(chat.title, color = if (selected) AppGreen else Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                Text(chat.lastMessage.orEmpty().ifBlank { "Henüz mesaj yok" }, color = AppMuted, fontSize = 10.sp, maxLines = 2)
                            }
                            TextButton(onClick = { onDeleteChat(chat.id) }, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 5.dp, vertical = 2.dp)) {
                                Text("Sil", color = Color(0xFFB54747), fontSize = 10.sp)
                            }
                        }
                    }
                }
            }
        }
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
