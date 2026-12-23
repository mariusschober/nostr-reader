package com.reader.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.reader.app.data.ChannelEntity
import com.reader.app.prefs.ReaderSettings
import com.reader.app.ui.DestinationHeader
import com.reader.app.ui.theme.appColors

data class LibraryStats(val total: Int = 0, val weekMinutes: Int = 0, val weekFinished: Int = 0, val runDays: Int = 0)

@OptIn(ExperimentalLayoutApi::class)
@Composable fun SettingsScreen(settings: ReaderSettings, channels: List<ChannelEntity>, signerLabel: String,
  relaySummary: String, onBack: () -> Unit, onRevokeChannel: (String) -> Unit, onExport: () -> Unit,
  onSignerInfo: () -> Unit, onSettingsChange: (ReaderSettings) -> Unit,
  syncHealth: com.reader.app.data.SyncHealthEntity?, syncing: Boolean, onSync: () -> Unit,
  libraryStats: LibraryStats? = null, onLabels: () -> Unit = {}, onConnect: () -> Unit = {},
  onInvite: () -> Unit = {}, onSendLibrary: (String) -> Unit = {},
  onEncryptedBackup: (String) -> Unit = {}, onEncryptedRestore: (String) -> Unit = {}, onObsidianExport: () -> Unit = {},
) {
  BackHandler(onBack = onBack)
  val c = appColors()
  val context = androidx.compose.ui.platform.LocalContext.current
  val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "debug" }
  var advanced by remember { mutableStateOf(false) }
  var appearance by remember { mutableStateOf(false) }
  var disconnect by remember { mutableStateOf<String?>(null) }
  var passphraseMode by remember { mutableStateOf<String?>(null) }
  var passphraseInput by remember { mutableStateOf("") }
  Surface(color = c.background, contentColor = c.text, modifier = Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
      DestinationHeader(title = "Settings")
      Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      TextButton(onClick = { appearance = true }) { Text("Reading appearance", style = MaterialTheme.typography.titleMedium) }
      Text("App theme", style = MaterialTheme.typography.labelMedium, color = c.secondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(
          com.reader.app.prefs.ThemeMode.SYSTEM,
          com.reader.app.prefs.ThemeMode.LIGHT,
          com.reader.app.prefs.ThemeMode.DARK,
        ).forEach { mode -> FilterChip(settings.themeMode == mode,
          { onSettingsChange(settings.copy(themeMode = mode)) }, { Text(when (mode) {
            com.reader.app.prefs.ThemeMode.SYSTEM -> "Follow system"
            else -> mode.name.lowercase().replaceFirstChar { it.uppercase() }
          }) }) }
      }
      Text("Display", style = MaterialTheme.typography.labelMedium, color = c.secondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        com.reader.app.prefs.DisplayMode.entries.forEach { mode -> FilterChip(settings.display == mode,
          { onSettingsChange(settings.copy(display = mode)) }, { Text(when (mode) {
            com.reader.app.prefs.DisplayMode.STANDARD -> "Standard"
            com.reader.app.prefs.DisplayMode.MONOCHROME -> "E-ink & NXTPAPER"
          }) }) }
      }
      Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Turn pages with the volume keys and by tapping the left or right edge", modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(settings.turnsPages(), { onSettingsChange(settings.copy(pageTurning = it)) },
          modifier = Modifier.semantics { contentDescription = "Turn pages with volume keys and edges" })
      }
      Text("Pictures in articles", style = MaterialTheme.typography.labelMedium, color = c.secondary)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        com.reader.app.prefs.PictureLoading.entries.forEach { choice -> FilterChip(settings.pictures == choice,
          { onSettingsChange(settings.copy(pictures = choice)) }, { Text(when (choice) {
            com.reader.app.prefs.PictureLoading.WIFI -> "Load on Wi-Fi"
            com.reader.app.prefs.PictureLoading.ALWAYS -> "Always load"
            com.reader.app.prefs.PictureLoading.NEVER -> "Text only"
          }) }) }
      }
      HorizontalDivider(color = c.divider)
      TextButton(onClick = onLabels) { Text("Labels", style = MaterialTheme.typography.titleMedium) }
      HorizontalDivider(color = c.divider)
      Text("Connected devices", style = MaterialTheme.typography.titleMedium)
      if (channels.isEmpty()) Text("Connect Chrome to send articles from your computer, or another phone to read on where you stopped.", color = c.secondary)
      val links = remember { com.reader.app.data.ReaderDb.get(context).links() }
      val peers by remember { links.observePeers() }.collectAsState(emptyList())
      channels.forEachIndexed { i, channel ->
        val peer = peers.firstOrNull { it.channelId == channel.channelId }
        val name = peer?.name?.takeIf { it.isNotBlank() } ?: if (peer?.app == true) "Phone" else "Chrome${if (channels.size > 1) " ${i+1}" else ""}"
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(name, modifier = Modifier.weight(1f))
          TextButton(onClick = { disconnect = channel.channelId }) { Text("Disconnect") }
        }
        if (peer?.app == true) {
          val waiting by remember(channel.channelId) { links.observeWaitingArticles(channel.channelId) }.collectAsState(0)
          val refused by remember(channel.channelId) { links.observeRefusedArticles(channel.channelId) }.collectAsState(0)
          if (refused > 0) Text(if (refused == 1) "One article could not be sent there." else "$refused articles could not be sent there.", color = c.secondary)
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (waiting > 0) "$waiting articles still to send" else "New articles go there by themselves.", color = c.secondary, modifier = Modifier.weight(1f))
            TextButton(onClick = { onSendLibrary(channel.channelId) }) { Text("Send my library") }
          }
        }
      }
      FlowRow {
        TextButton(onClick = onConnect) { Text("Scan a code") }
        TextButton(onClick = onInvite) { Text("Connect another phone") }
        TextButton(enabled = !syncing, onClick = onSync) { Text(if (syncing) "Checking…" else "Check for articles") }
      }
      HorizontalDivider(color = c.divider)
      Text("Export & Backup", style = MaterialTheme.typography.titleMedium)
      Text("Export saved articles and highlights as plain files, Obsidian Markdown notes, or a passphrase-encrypted .readerbackup. Device keys are never exported.", color = c.secondary)
      TextButton(onClick = onExport) { Text("Export articles & highlights (ZIP)") }
      TextButton(onClick = onObsidianExport) { Text("Export Obsidian highlights (.md ZIP)") }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { passphraseInput = ""; passphraseMode = "backup" }) { Text("Encrypted backup") }
        TextButton(onClick = { passphraseInput = ""; passphraseMode = "restore" }) { Text("Restore backup") }
      }
      HorizontalDivider(color = c.divider)
      Text("About Reader", style = MaterialTheme.typography.titleMedium)
      Text("A quiet place for things worth reading. Your saved text and highlights are available on this device.", color = c.secondary)
      Text("Version $version", style = MaterialTheme.typography.bodySmall, color = c.secondary)
      libraryStats?.let { stats -> Text("${stats.total} saved articles · ${stats.weekFinished} finished this week\nEstimated reading time: ${stats.weekMinutes} min this week", style = MaterialTheme.typography.bodySmall, color = c.secondary) }
      TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide Advanced ▴" else "Advanced ▾") }
      if (advanced) {
        Text("Connection diagnostics", style = MaterialTheme.typography.titleMedium)
        Text(syncHealth?.checkedAt?.let { "Last checked: " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it)) } ?: "Not checked yet", color = c.secondary)
        syncHealth?.let { Text("${it.pendingTransfers} incoming transfers · ${it.pendingReceipts} receipts pending", color = c.secondary); it.error?.let { e -> Text(e, color = c.error) } }
        Text(relaySummary, color = c.secondary)
        Text("Signing & keys", style = MaterialTheme.typography.titleMedium)
        Text(signerLabel, color = c.secondary)
        channels.forEach { Text("Device ${it.trustedSenderPubkey.take(12)}…", style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = onSignerInfo) { Text("About device keys") }
      }
      }
    }
  }
  if (appearance) AppearanceSheet(settings, onSettingsChange) { appearance = false }
  disconnect?.let { id -> AlertDialog(onDismissRequest = { disconnect = null }, title = { Text("Disconnect this device?") },
    text = { Text("Nothing more is sent or received through this connection. Saved articles and highlights stay on this device. Reconnect with a new code to resume.") },
    confirmButton = { TextButton(onClick = { disconnect = null; onRevokeChannel(id) }) { Text("Disconnect") } },
    dismissButton = { TextButton(onClick = { disconnect = null }) { Text("Keep connected") } }) }
  passphraseMode?.let { mode ->
    val isBackup = mode == "backup"
    AlertDialog(
      onDismissRequest = { passphraseMode = null; passphraseInput = "" },
      title = { Text(if (isBackup) "Encrypted backup passphrase" else "Restore encrypted backup") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(if (isBackup) "Choose a passphrase (at least 8 characters) to encrypt your library with AES-256-GCM." else "Enter the passphrase used when creating this .readerbackup file.")
          OutlinedTextField(
            value = passphraseInput,
            onValueChange = { passphraseInput = it },
            label = { Text("Passphrase") },
            singleLine = true,
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
          )
        }
      },
      confirmButton = {
        TextButton(
          enabled = passphraseInput.length >= 8,
          onClick = {
            val pass = passphraseInput
            passphraseMode = null
            passphraseInput = ""
            if (isBackup) onEncryptedBackup(pass) else onEncryptedRestore(pass)
          },
        ) { Text(if (isBackup) "Choose file…" else "Pick backup…") }
      },
      dismissButton = {
        TextButton(onClick = { passphraseMode = null; passphraseInput = "" }) { Text("Cancel") }
      },
    )
  }
}
