package com.reader.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.room.withTransaction
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.core.view.WindowCompat
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.reader.app.core.ArticleBlock
import com.reader.app.core.ArticleParser
import com.reader.app.cursor.SemanticCursor
import com.reader.app.data.ReaderDb
import com.reader.app.data.ArticleMoves
import com.reader.app.data.ArticleMove
import com.reader.app.nostr.READER_DEFAULT_RELAYS
import com.reader.app.nostr.READER_RELAY_WRITE_QUORUM
import com.reader.app.prefs.Prefs
import com.reader.app.prefs.ArticleBackground
import com.reader.app.prefs.ReaderSettings
import com.reader.app.rsvp.RsvpModel
import com.reader.app.security.KeystoreWrap
import com.reader.app.signer.AmberSigner
import com.reader.app.sync.Ingest
import com.reader.app.sync.PairingCoordinator
import com.reader.app.sync.ReaderSyncSession
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.Lifecycle
import com.reader.app.sync.SyncWorker
import com.reader.app.sync.TransferManager
import com.reader.app.tts.TtsPlaybackBus
import com.reader.app.tts.TtsPlaybackClient
import com.reader.app.ui.Route
import com.reader.app.ui.RouteStack
import com.reader.app.ui.Triage
import com.reader.app.ui.screens.*
import com.reader.app.ui.theme.colorsFor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.mapLatest
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : ComponentActivity() {
  private val notices = NoticeCoordinator()
  private fun feedback(message: String) {
    if (hasWindowFocus()) notices.show(message) else Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
  }
  private lateinit var db: ReaderDb
  private lateinit var prefs: Prefs
  private lateinit var keys: KeystoreWrap
  private var ttsClient: TtsPlaybackClient? = null
  private var refreshTick = androidx.compose.runtime.mutableStateOf(0)
  private var postponedShares by mutableStateOf(emptySet<Long>())
  private val app get() = application as com.reader.app.ReaderApp
  private val reviewMutex = kotlinx.coroutines.sync.Mutex()
  private val exportMutex = kotlinx.coroutines.sync.Mutex()

  private var pendingBackupPassphrase: CharArray? = null
  private var pendingRestorePassphrase: CharArray? = null

  private val exportDestination = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
    if (uri != null) lifecycleScope.launch { exportArchive(uri) }
  }

  private val obsidianDestination = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
    if (uri != null) lifecycleScope.launch { exportObsidian(uri) }
  }

  private val backupDestination = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    val pass = pendingBackupPassphrase
    pendingBackupPassphrase = null
    if (uri != null && pass != null) {
      lifecycleScope.launch { exportEncryptedBackup(uri, pass) }
    } else {
      pass?.fill('\u0000')
    }
  }

  private val backupSource = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    val pass = pendingRestorePassphrase
    pendingRestorePassphrase = null
    if (uri != null && pass != null) {
      lifecycleScope.launch { restoreEncryptedBackup(uri, pass) }
    } else {
      pass?.fill('\u0000')
    }
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    db = ReaderDb.get(this)
    prefs = Prefs(this)
    keys = KeystoreWrap(this)
    ttsClient = TtsPlaybackClient(this)
    lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
      repeatOnLifecycle(Lifecycle.State.STARTED) {
        val receiving = ReaderSyncSession(applicationContext)
        db.channels().observeSyncable().distinctUntilChanged().collectLatest { syncable ->
          if (!syncable) return@collectLatest
          receiving.streamForeground()
        }
      }
    }
    // Closing the app is the moment the other devices hear what was read.
    lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
      override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
        if (isChangingConfigurations) return
        (application as com.reader.app.ReaderApp).persistenceScope.launch(Dispatchers.IO) {
          if (runCatching { db.links().peers().any { it.can("state-1") } }.getOrDefault(false)) com.reader.app.sync.TellDevicesWorker.schedule(applicationContext)
        }
      }
    })
    if (savedInstanceState == null) handleIncomingIntent(intent)
    getSharedPreferences("launch", MODE_PRIVATE).getInt("surface", 0).takeIf { it != 0 }?.let { color ->
      window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(color))
      window.statusBarColor = color
      window.navigationBarColor = color
    }
    setContent {
      val loadedSettings by remember { prefs.flow }.collectAsState(initial = null)
      val settings = loadedSettings ?: return@setContent
      com.reader.app.ui.theme.ReaderTheme(settings.themeMode, settings.display) {
      // One question at a time. "Not now" (a tap outside) keeps the share for the next visit.
      val waitingShares by remember { app.shares.waiting() }.collectAsState(initial = emptyList())
      waitingShares.firstOrNull { it.shareId !in postponedShares }?.let { share ->
        androidx.compose.material3.AlertDialog(
          onDismissRequest = { postponedShares = postponedShares + share.shareId },
          title = { androidx.compose.material3.Text("Add to Reader?") },
          text = { androidx.compose.material3.Text(listOfNotNull(
            share.subject?.take(120),
            if (share.isHtml) "Shared HTML article" else share.preview,
          ).distinct().joinToString("\n"),
            maxLines = 5, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
          confirmButton = { androidx.compose.material3.TextButton(onClick = { importShared(share.shareId) }) { androidx.compose.material3.Text("Add to Inbox") } },
          dismissButton = { androidx.compose.material3.TextButton(onClick = {
            app.persistenceScope.launch { app.shares.discard(share.shareId) }
          }) { androidx.compose.material3.Text("Don’t add") } },
        )
      }
      var savedRoutes by rememberSaveable { mutableStateOf("[]") }
      val stack = remember { RouteStack(runCatching { Json.decodeFromString<List<Route>>(savedRoutes) }.getOrDefault(emptyList())) }
      var tick by remember { mutableIntStateOf(0) }
      fun go(r: Route) { stack.push(r); tick++ }
      // Pop returns to the exact prior destination (Inbox tab, Archive,
      // Review, Reader) with its preserved scroll state. Settings, Pairing,
      // Review and Reader all use this so round trips never reset
      // indiscriminately to Inbox.
      fun pop() { stack.pop(); tick++ }
      // NB: tick MUST be read here (via remember key). RouteStack is a plain
      // mutable list, not observable state: pushing without reading tick
      // schedules no recomposition, so navigation silently never renders
      // (row taps, settings, back all "did nothing" — bug #1, 2026-09-04).
      val route = remember(tick) { stack.current() }
      SideEffect { savedRoutes = kotlinx.serialization.json.Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(Route.serializer()), stack.snapshot()) }
      var lists by remember { mutableStateOf(mapOf<String, List<com.reader.app.data.DocumentSummary>>()) }
      var libraryLoaded by remember { mutableStateOf(false) }
      var selectedTab by rememberSaveable { mutableStateOf(Triage.INBOX) }
      var shelfTab by rememberSaveable { mutableStateOf(Triage.INBOX) }
      val searchScrollState = androidx.compose.foundation.lazy.rememberLazyListState()
      val mainScrollStates = mapOf(
        Triage.INBOX to androidx.compose.foundation.lazy.rememberLazyListState(),
        Triage.PRIORITY to androidx.compose.foundation.lazy.rememberLazyListState(),
        Triage.LATER to androidx.compose.foundation.lazy.rememberLazyListState(),
      )
      val archiveScrollState = androidx.compose.foundation.lazy.rememberLazyListState()
      val highlightsScrollState = androidx.compose.foundation.lazy.rememberLazyListState()
      val reviewScrollState = androidx.compose.foundation.rememberScrollState()
      var reviewScrollId by rememberSaveable { mutableStateOf<String?>(null) }
      var highlightSeed by rememberSaveable { mutableLongStateOf(java.security.SecureRandom().nextLong()) }
      var highlightsNewest by rememberSaveable { mutableStateOf(true) }
      var highlightQuery by rememberSaveable { mutableStateOf("") }
      var importantOnly by rememberSaveable { mutableStateOf(false) }
      val matchedHighlights by remember(highlightQuery, importantOnly) { db.highlights().matchingIds(highlightQuery.trim(), importantOnly) }.collectAsState(initial = emptyList())
      val highlightSummaries by remember { db.highlights().observeSummaries() }.collectAsState(initial = emptyList())
      // Read-only review cycle state for the Highlights entry; never writes.
      val reviewSummary by remember { com.reader.app.data.ReviewRepository(db).observeSummary() }
        .collectAsState(initial = com.reader.app.data.ReviewSummary())
      // While an Undo notice is up, the floating Review entry yields.
      val undoNoticeActive by remember { notices.undoActive }.collectAsState(initial = false)
      var channels by remember { mutableStateOf(listOf<com.reader.app.data.ChannelEntity>()) }
      var minutesByList by remember { mutableStateOf(mapOf<String, Int>()) }
      var pairingError by remember { mutableStateOf<String?>(null) }
      var pairingStatus by remember { mutableStateOf<String?>(null) }
      var pairingChannelId by remember { mutableStateOf<String?>(null) }
      // Playback truth comes from the service through one process-wide bus: the
      // Activity only observes it and sends commands.
      // Without the spoken position: a word must not redraw the whole interface.
      val ttsPlayback by remember { TtsPlaybackBus.transport }.collectAsState(initial = remember { TtsPlaybackBus.state.value.copy(cursor = null, index = 0, total = 0) })
      var readerMove by remember { mutableStateOf<MoveNotice?>(null) }
      val articleMoves = remember { ArticleMoves(db) }
      var readerMoving by remember { mutableStateOf(false) }
      // Library search: the text survives rotation; results re-query.
      // Blank query always means "no search" (never MATCH '').
      var searchActive by rememberSaveable { mutableStateOf(false) }
      var searchText by rememberSaveable { mutableStateOf("") }
      var recentsTick by remember { mutableIntStateOf(0) }
      val recentsStore = remember { com.reader.app.data.RecentsStore(this@MainActivity) }
      // Labels: counts stream live; the doc→norms map reloads on library or
      // assignment change. Selection is session state (a persisted label that
      // later empties out simply shows an empty state, never an error).
      val labelCounts by remember { db.labels().observeLabels() }.collectAsState(initial = emptyList())
      // Label badge palette (labelId → key) and a normalized-name view for the
      // assignment sheet, both joined in memory — no per-row DB query.
      val labelPalette by remember { prefs.labelColors() }
        .collectAsState(initial = emptyMap<String, com.reader.app.prefs.LabelColorKey>())
      val labelColorsByName = remember(labelPalette, labelCounts) {
        labelCounts.associate { it.normalized to (labelPalette[it.labelId] ?: com.reader.app.prefs.LabelColorKey.NEUTRAL) }
      }
      var selectedLabelNorm by rememberSaveable { mutableStateOf<String?>(null) }
      var labelsTick by remember { mutableIntStateOf(0) }
      val labelPairs by remember { db.labels().observePairs() }.collectAsState(initial = emptyList())
      val labelIdsByDoc = remember(labelPairs) { labelPairs.groupBy({ it.documentId }, { it.labelId }).mapValues { it.value.toSet() } }
      val labelsByDoc = remember(labelPairs, labelCounts) {
        val normById = labelCounts.associate { it.labelId to it.normalized }
        labelIdsByDoc.mapValues { (_, ids) -> ids.mapNotNull { normById[it] }.toSet() }
      }
      fun toggleLabel(ids: Set<String>, raw: String) {
        val norm = com.reader.app.data.LabelNorm.normalize(raw) ?: return
        val have = ids.associateWith { id -> labelsByDoc[id]?.contains(norm) == true }
        lifecycleScope.launch {
          try { withContext(Dispatchers.IO) {
            if (have.values.all { it }) {
              val labelId = db.labels().idForNormalized(norm) ?: return@withContext
              ids.forEach { id -> db.labels().unassign(id, labelId) }
            } else {
              val now = System.currentTimeMillis()
              val failed = ids.count { id -> !db.labels().assignNorm(id, raw, now) }
              if (failed > 0) withContext(Dispatchers.Main) { notices.show("Some articles already have 20 labels. Remove a label and try again.") }
            }
          }
          labelsTick++
          } catch (e: kotlinx.coroutines.CancellationException) { throw e }
          catch (_: Exception) { notices.show("Couldn’t update labels. Try again.") }
        }
      }
      val searchRepo = remember { com.reader.app.data.SearchRepository(db, (application as com.reader.app.ReaderApp).articles) }
      var searchPages by rememberSaveable { mutableIntStateOf(1) }
      var librarySearch by remember { mutableStateOf(com.reader.app.data.LibrarySearchResult()) }
      val searchRequest = com.reader.app.data.LibrarySearchRequest(searchText,
        if (settings.searchCurrentShelf) (if (route == Route.Archive) Triage.ARCHIVED else if (selectedTab == "highlights") shelfTab else selectedTab) else null,
        settings.searchTitlesOnly, settings.labelIds, settings.unlabeled, settings.age, searchPages)
      LaunchedEffect(searchRequest.copy(pages = 1)) { searchPages = 1 }
      LaunchedEffect(searchActive, searchRequest) {
        if (!searchActive || (searchText.isBlank() && settings.labelIds.isEmpty() && !settings.unlabeled && settings.age == com.reader.app.prefs.AgeFilter.ANY)) { librarySearch = com.reader.app.data.LibrarySearchResult(); return@LaunchedEffect }
        librarySearch = librarySearch.copy(status = com.reader.app.data.SearchStatus.LOADING)
        delay(150)
        try { com.reader.app.data.LibrarySearch(db).observe(searchRequest).collect { librarySearch = it } }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: IllegalArgumentException) { librarySearch = com.reader.app.data.LibrarySearchResult(status = com.reader.app.data.SearchStatus.INVALID, message = e.message) }
        catch (_: Exception) { librarySearch = com.reader.app.data.LibrarySearchResult(status = com.reader.app.data.SearchStatus.FAILED) }
      }
      fun openSearchResult(documentId: String, query: String = searchText) {
        lifecycleScope.launch {
          recentsStore.record(query)
          recentsTick++
          val hit = withContext(Dispatchers.IO) {
            runCatching { searchRepo.matchOffset(documentId, query) }.getOrNull()
          }
          if (hit != null) go(Route.Reader(documentId, at = hit.cursor, atEnd = hit.endRendered))
          else go(Route.Reader(documentId))
        }
      }
      // Room invalidation keeps a visible inbox truthful when a background
      // relay sync commits a document after onResume's initial refresh.
      val captures by remember { db.captureRequests().observeUnfinished() }.collectAsState(initial = emptyList())
      val syncHealth by remember { db.syncHealth().observe() }.collectAsState(initial = null)
      var syncing by remember { mutableStateOf(false) }
      var libraryStats by remember { mutableStateOf<com.reader.app.ui.screens.LibraryStats?>(null) }
      val windowColors = if (route is Route.Reader || route is Route.Rsvp) com.reader.app.ui.theme.readerColors(settings.background) else com.reader.app.ui.theme.appColors()
      // One Activity-owned source of window appearance. The reader reports focus
      // and its painted surface; nothing restores captured bar colors, so theme
      // and route changes recompute the decor/bars from the current surface.
      val readerFocused = com.reader.app.ui.theme.ReaderWindow.readerFocused
      val readerSurface = com.reader.app.ui.theme.ReaderWindow.readerSurface
      val windowSurface = (if (readerFocused) readerSurface else null) ?: windowColors.background
      val launchSurface = com.reader.app.ui.theme.appColors().background.toArgb()
      DisposableEffect(windowSurface, readerFocused, launchSurface) {
        val bg = windowSurface
        rememberLaunchSurface(launchSurface)
        window.decorView.setBackgroundColor(bg.toArgb())
        window.statusBarColor = bg.toArgb()
        window.navigationBarColor = bg.toArgb()
        // Light system-bar icons are unreadable on the white e-ink ground and
        // on Paper/Soft; decide from the background's luminance, not the text token.
        val lightBars = bg.luminance() > 0.5f
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
        WindowCompat.setDecorFitsSystemWindows(window, !readerFocused)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
          window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (readerFocused)
              android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            else
              android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
          }
        }
        if (readerFocused) {
          controller.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
          controller.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else {
          controller.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        onDispose { }
      }

      suspend fun computeLibraryStats(summaries: List<com.reader.app.data.DocumentSummary>): com.reader.app.ui.screens.LibraryStats =
        withContext(Dispatchers.IO) {
          val weekStart = com.reader.app.data.ReadingRun.daysAgo(6)
          val byDay = db.readingStats().recentDayStats(400).associate { it.day to it }
          com.reader.app.ui.screens.LibraryStats(
            total = summaries.size,
            weekMinutes = db.readingStats().minutesSince(weekStart),
            weekFinished = db.readingStats().finishedSince(weekStart),
            runDays = com.reader.app.data.ReadingRun.computeRun(byDay, com.reader.app.data.ReadingRun.today()),
          )
        }

      suspend fun refresh() {
        val loaded = withContext(Dispatchers.IO) {
          db.documents().observeSummaries().first().groupBy { it.list }
        }
        lists = loaded
        libraryLoaded = true
        channels = withContext(Dispatchers.IO) { db.channels().active() }
        val mins = withContext(Dispatchers.IO) {
          Triage.TABS.associateWith { l ->
            maxOf(0, ((db.documents().wordsInList(l) + 224) / 225).toInt())
          }
        }
        minutesByList = mins
        libraryStats = computeLibraryStats(loaded.values.flatten())

      }
      LaunchedEffect(refreshTick.value, route) {
        if (route == Route.Inbox || route == Route.Archive) {
          db.documents().observeSummaries().collect { summaries ->
            lists = summaries.groupBy { it.list }
            minutesByList = lists.mapValues { (_, values) -> ((values.sumOf { it.wordCount.toLong() } + 224) / 225).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }
            libraryLoaded = true
            try { libraryStats = computeLibraryStats(summaries) } catch (_: Exception) { /* stats are decoration */ }
          }
        } else if (route == Route.Settings || route == Route.Pairing || route == Route.Invite) {
          channels = withContext(Dispatchers.IO) { db.channels().active() }
        }
      }

      val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        lifecycleScope.launch {
          try {
            val saved = Ingest.importFile(this@MainActivity, uri, uri.lastPathSegment ?: "file")
            feedback(saved.message)
            refresh()
            go(Route.Reader(saved.documentId))
          } catch (e: Exception) {
            feedback("Import failed: ${e.message?.take(120)}")
          }
        }
      }

      // Listening is owned by TtsPlaybackService; the Activity sends only the
      // document id, the semantic cursor and the speed.
      fun openTts(docId: String, from: SemanticCursor) {
        ttsClient?.start(docId, from, settings.ttsSpeed)
      }

      fun moveReader(id: String, target: String) {
        if (readerMoving) return
        readerMoving = true
        lifecycleScope.launch {
          try {
            (application as com.reader.app.ReaderApp).progress.flush()
            val previous = db.documents().observeMetadata(id).first()?.list ?: return@launch
            if (previous == target) return@launch
            val changes = articleMoves.move(setOf(id), target)
            if (changes.isNotEmpty()) readerMove = MoveNotice(changes)
            // Archiving or relabelling the narrated article keeps it playing.
            refresh(); stack.pop(); tick++
          } catch (_: Exception) {
            feedback("Couldn’t move that just now. Nothing was moved — try again.")
          } finally { readerMoving = false }
        }
      }

      val deleting = remember { mutableStateListOf<String>() }
      fun deleteArticle(id: String) {
        if (id in deleting) return
        deleting.add(id)
        lifecycleScope.launch {
          try {
            if (ttsPlayback.documentId == id) ttsClient?.stop()
            (application as com.reader.app.ReaderApp).deleteArticle(id)
            if ((stack.current() as? Route.Reader)?.id == id) { stack.pop(); tick++ }
          } catch (_: Exception) { feedback("Couldn’t delete article. Try again.") }
          finally { deleting.remove(id) }
        }
      }
      fun moveArticles(ids: Set<String>, target: String) {
        lifecycleScope.launch {
          try {
            val changes = articleMoves.move(ids, target)
            if (changes.isNotEmpty()) readerMove = MoveNotice(changes)
          } catch (error: kotlinx.coroutines.CancellationException) { throw error }
          catch (error: Exception) {
            android.util.Log.e("ReaderMove", "batch move failed", error)
            feedback("Couldn’t move articles. Nothing was moved. Try again.")
          }
        }
      }
      fun undoMoves(moves: List<ArticleMove>) {
        lifecycleScope.launch {
          try {
            if (articleMoves.undo(moves) < moves.size) {
              feedback("Restored available articles. Later changes were kept.")
            }
          } catch (error: kotlinx.coroutines.CancellationException) { throw error }
          catch (_: Exception) { feedback("Couldn’t undo the move. Try again.") }
        }
      }

      val rootVisible = route == Route.Inbox || route == Route.Archive || route == Route.Settings
      val destinationState = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
      Box(Modifier.fillMaxSize()) {
      // Narration continues away from its article; the compact row below is the
      // control surface there. Inside the narrated article the reader's own
      // player is used instead, so the two never appear together.
      val narratedId = ttsPlayback.documentId
      val showNowPlaying = ttsPlayback.active &&
        !((route is Route.Reader && route.id == narratedId) || (route is Route.Rsvp && route.id == narratedId))
      Column(Modifier.fillMaxSize()) {
      Box(Modifier.weight(1f)) {
      destinationState.SaveableStateProvider(route.toString()) {
      when (val r = route) {
          is Route.Inbox, is Route.Archive -> InboxScreen(
            highlightReviewSummary = reviewSummary,
            onStartHighlightReview = { restart -> lifecycleScope.launch {
              try { com.reader.app.data.ReviewRepository(db).resume(restart = restart); go(Route.Review) }
              catch (e: Exception) { feedback("Couldn’t open review: ${e.message?.take(100)}") }
            } },
            highlightFilterActive = highlightQuery.isNotBlank() || importantOnly,
            archiveMode = r == Route.Archive,
            onArchiveOpen = { go(Route.Archive) }, onArchiveBack = { stack.pop(); tick++ },
            listState = if (r == Route.Archive || selectedTab == Triage.ARCHIVED) archiveScrollState else mainScrollStates[selectedTab] ?: mainScrollStates.getValue(Triage.PRIORITY),
            lists = lists, minutes = minutesByList, settings = settings,
            readerMove = readerMove, onReaderMoveConsumed = { noticeId -> if (readerMove?.id == noticeId) readerMove = null },
            loaded = libraryLoaded, selectedTab = selectedTab, onSelectTab = {
              selectedTab = it; shelfTab = it
              if (route == Route.Archive) { stack.reset(); tick++ }
            },
            onLibrarySettings = { lifecycleScope.launch { prefs.save(it) } },
            labelIdsByDoc = labelIdsByDoc,
            labelPalette = labelPalette,
            onManageLabels = { go(Route.Labels) },
            onOpenArticleHighlights = { go(Route.ArticleHighlights(it)) },
            onSample = { lifecycleScope.launch {
              val existing = lists.values.flatten().find { it.title == "Welcome to Reader" }
              val id = existing?.documentId ?: Ingest.importPasted(this@MainActivity, WELCOME_MARKDOWN).documentId
              prefs.setWelcomeShown(); refresh(); go(Route.Reader(id))
            } },
            captures = captures,
            onRetryCapture = { request -> lifecycleScope.launch {
              try { com.reader.app.capture.CaptureRepository(db).retryWithSchedule(this@MainActivity, request.requestId) }
              catch (_: Exception) { notices.show("Couldn’t retry this article. Try again.") }
            } },
            librarySearch = librarySearch, onMoreResults = { searchPages++ },
            searchListState = searchScrollState,
            highlights = { HighlightsFeed(highlightSummaries, db, highlightSeed, highlightsNewest, {
            highlightsNewest = it
            if (!it) {
              val ids = highlightSummaries.map { quote -> quote.id }
              fun order(seed: Long) = ids.sortedWith(compareBy<String> { id -> com.reader.app.core.ReviewScheduler.feedKey(seed, id) }.thenBy { id -> id })
              val previous = order(highlightSeed)
              val random = java.security.SecureRandom()
              var candidate = random.nextLong()
              var attempts = 0
              while (ids.size > 1 && order(candidate) == previous && attempts++ < 128) candidate = random.nextLong()
              highlightSeed = candidate
            }
            lifecycleScope.launch { highlightsScrollState.scrollToItem(0) }
          },
            listState = highlightsScrollState,
            onOpenArticleHighlights = { go(Route.ArticleHighlights(it)) },
            // A quote tap enters Review at that quote without losing the round.
            onReviewFromQuote = { id -> lifecycleScope.launch {
              try { com.reader.app.data.ReviewRepository(db).focus(id); go(Route.Review) }
              catch (e: Exception) { feedback("Couldn’t open review: ${e.message?.take(100)}") }
            } },
            query = highlightQuery, onQuery = { highlightQuery = it },
            importantOnly = importantOnly, onImportantOnly = { importantOnly = it },
            matchingIds = if (highlightQuery.isNotBlank() || importantOnly) matchedHighlights.toSet() else null,
            quoteFont = settings.font, quoteBaseSp = settings.fontSizeSp,
            onOpenLatest = lists.values.flatten().filter { it.lastOpenedAt > 0 }.maxByOrNull { it.lastOpenedAt }?.let { d -> ({ go(Route.Reader(d.documentId)) }) },
            onOpenSource = { quoteId -> lifecycleScope.launch {
              // The quote is a door back to the essay. TOCTOU-guarded like
              // the Review path; deleted sources never strand the reader.
              val entity = try { db.highlights().byId(quoteId) } catch (_: Exception) { null }
              if (entity != null && db.documents().exists(entity.documentId)) go(Route.Reader(entity.documentId, entity.id))
              else feedback("Source article was deleted. Your quote is still saved.")
            } },
            onStartReview = { restart -> lifecycleScope.launch {
              try { com.reader.app.data.ReviewRepository(db).resume(restart = restart); go(Route.Review) }
              catch (e: Exception) { feedback("Couldn’t open review: ${e.message?.take(100)}") }
            } },
            reviewSummary = reviewSummary,
            suppressReviewEntry = undoNoticeActive,
            onToggleImportant = { id -> lifecycleScope.launch {
              try {
                val repo = com.reader.app.data.HighlightRepository(db)
                repo.toggleImportant(id)?.let { change -> notices.show("Importance updated") { repo.undo(change) } }
              } catch (_: Exception) { feedback("Couldn’t save importance. Try again.") }
            } },
            onRecolor = { id, color -> lifecycleScope.launch {
              try {
                val repo = com.reader.app.data.HighlightRepository(db)
                repo.recolor(id, color)?.let { change -> notices.show("Highlight color updated") { repo.undo(change) } }
              } catch (_: Exception) { feedback("Couldn’t update the highlight. Try again.") }
            } },
            onRemoveHighlights = { ids -> lifecycleScope.launch {
              try {
                val repo = com.reader.app.data.HighlightRepository(db)
                val changes = db.withTransaction { ids.mapNotNull { repo.remove(it) } }
                notices.show(if (changes.size == 1) "Highlight removed" else "${changes.size} highlights removed") {
                  db.withTransaction { changes.forEach { repo.undo(it) } }
                }
              } catch (_: Exception) { feedback("Couldn’t remove highlights. Try again.") }
            } },
          ) },
          onOpen = { go(Route.Reader(it)) },
          onMove = ::moveArticles,
          onUndoMove = ::undoMoves,
          onDelete = ::deleteArticle,
          onImportFile = { filePicker.launch(arrayOf("text/plain", "text/markdown", "*/*")) },
          onPasteText = { text ->
            lifecycleScope.launch {
              try {
                val saved = Ingest.save(this@MainActivity, Ingest.SharedContent(text, null, false, "paste"))
                if (saved is Ingest.Saved.Link) com.reader.app.capture.CaptureWorker.scheduleById(this@MainActivity, saved.requestId)
                feedback(saved.message)
                refresh()
                when (saved) {
                  is Ingest.Saved.Article -> go(Route.Reader(saved.documentId))
                  is Ingest.Saved.Link -> observeCaptureForTruthfulToast(saved.requestId)
                }
              } catch (e: Exception) {
                feedback("Paste failed: " + (e.message?.take(120) ?: "unknown"))
              }
            }
          },
          onPair = { go(Route.Pairing) },
          onSettings = { go(Route.Settings) },
          highlightCount = highlightSummaries.size,
          sort = settings.sort,
          onSort = { s -> lifecycleScope.launch { prefs.save(prefs.load().copy(sort = s)) } },
          age = settings.age,
          onAge = { a -> lifecycleScope.launch { prefs.save(prefs.load().copy(age = a)) } },
          labelCounts = labelCounts,
          selectedLabelNorm = selectedLabelNorm,
          onLabelSelect = { selectedLabelNorm = it },
          labelsByDoc = labelsByDoc,
          onToggleLabel = { ids, label -> toggleLabel(ids, label) },
          searchActive = searchActive,
          onToggleSearch = {
            // Exiting keeps the query/results for deliberate re-entry; an
            // inactive Shelf simply ignores it. Back never silently erases it.
            searchActive = !searchActive
          },
          searchText = searchText,
          onSearchText = { searchText = it },
          onSubmitSearch = {
            if (searchText.isNotBlank()) {
              recentsStore.record(searchText)
              recentsTick++
            }
          },
          searchRecents = remember(searchActive, recentsTick) { recentsStore.recents() },
          onRecentTap = { tapped -> searchText = tapped },
          onRecentRemove = { removed -> recentsStore.remove(removed); recentsTick++ },
          onRecentsClear = { recentsStore.clear(); recentsTick++ },
          onOpenResult = { id -> openSearchResult(id) },

        )
        is Route.Review -> {
          val review = remember { com.reader.app.data.ReviewRepository(db) }
          var reviewState by remember { mutableStateOf<com.reader.app.core.ReviewState?>(null) }
          var quote by remember { mutableStateOf<com.reader.app.data.HighlightEntity?>(null) }
          var busy by remember { mutableStateOf(true) }
          var reviewError by remember { mutableStateOf<String?>(null) }
          suspend fun loadReview(restart: Boolean = false) {
            busy = true
            try {
              reviewState = review.resume(restart = restart)
              quote = reviewState?.let { st -> com.reader.app.core.ReviewScheduler.presentedId(st)?.let { db.highlights().byId(it) } }
              reviewError = null
            } catch (e: Exception) { reviewError = "Couldn’t load review: ${e.message?.take(100)}" }
            finally { busy = false }
          }
          LaunchedEffect(Unit) { loadReview() }
          val sourceDocument by remember(quote?.documentId) { db.documents().observeMetadata(quote?.documentId ?: "") }.collectAsState(initial = null)
          LaunchedEffect(quote?.id) {
            val current = quote?.id ?: return@LaunchedEffect
            if (reviewScrollId != current) { reviewScrollState.scrollTo(0); reviewScrollId = current }
          }
          val rs = reviewState
          ReviewScreen(rs, quote, busy, reviewError, sourceAvailable = sourceDocument != null,
            scrollState = reviewScrollState,
            remaining = rs?.let { com.reader.app.core.ReviewScheduler.presentationCount(it) } ?: 0,
            inBonus = rs?.phase == "bonus" && (rs.currentId != null || rs.focusedId != null),
            quoteFont = settings.font,
            quoteBaseSp = settings.fontSizeSp,
            onBack = { stack.pop(); tick++ },
            onNext = {
              val id = quote?.id
              if (!busy && id != null) {
                busy = true
                lifecycleScope.launch {
                  // Serialize with Important/Source: delayed Next must not
                  // overwrite a quote the user already moved away from.
                  if (!reviewMutex.tryLock()) { busy = false; return@launch }
                  try {
                    val issued = id
                    val next = review.advance(issued)
                    // Apply only if the user is still on the issued quote;
                    // Next intends to move, so a stale response is discarded.
                    if (quote?.id == issued) {
                      reviewState = next
                      quote = next?.let { st -> com.reader.app.core.ReviewScheduler.presentedId(st)?.let { db.highlights().byId(it) } }
                    }
                  } catch (e: Exception) { reviewError = "Couldn’t save review: ${e.message?.take(100)}" }
                  finally { reviewMutex.unlock(); busy = false }
                }
              }
            },
            onImportant = {
              val id = quote?.id
              if (!busy && id != null) lifecycleScope.launch {
                if (!reviewMutex.tryLock()) { reviewError = "Saving… please wait."; return@launch }
                try { completeReviewCommand(id, review::toggleImportant, { quote?.id }) { quote = it } }
                catch (error: Exception) { reviewError = "Couldn’t save importance. Try again." }
                finally { reviewMutex.unlock() }
              }
            },
            onSource = {
              quote?.let { selected -> lifecycleScope.launch {
                if (!reviewMutex.tryLock()) return@launch
                try {
                  // Re-check existence inside the serialized section (TOCTOU).
                  if (db.documents().exists(selected.documentId)) {
                    review.openedSource(selected.id)
                    go(Route.Reader(selected.documentId, selected.id))
                  } else feedback("Source article was deleted. Your quote is still saved.")
                } finally { reviewMutex.unlock() }
              } }
            },
            onShare = {
              quote?.let { selected ->
                val source = selected.sourceUrl?.takeIf { it.isNotBlank() }?.let { " (${it.take(200)})" }.orEmpty()
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                  type = "text/plain"
                  putExtra(Intent.EXTRA_TEXT, "“${selected.quote}”\n— ${selected.sourceTitle}$source")
                }, "Share quote"))
              }
            },
            onRestart = { lifecycleScope.launch {
              if (!reviewMutex.tryLock()) return@launch
              try { loadReview(restart = true) } finally { reviewMutex.unlock() }
            } },
          )
        }
        is Route.Reader -> PreparedReaderScreen(
          id = r.id, highlightId = r.highlightId, settings = settings,
          at = r.at, atEnd = r.atEnd,
          docLabels = labelsByDoc[r.id]?.mapNotNull { norm ->
            labelCounts.firstOrNull { it.normalized == norm }?.name
          }.orEmpty(),
          labelSuggestions = labelCounts.map { it.name },
          labelPalette = labelColorsByName,
          onManageLabels = { go(Route.Labels) },
          onToggleLabel = { label -> toggleLabel(setOf(r.id), label) },
          onSettingsChange = { lifecycleScope.launch { prefs.save(it) } },
          onBack = {
            // Leaving the article never stops narration; the now-playing row
            // above the bottom navigation takes over as the control surface.
            stack.pop(); tick++
          },
          onReadAnother = { stack.pop(); tick++ },
          onListen = { _, cursor -> openTts(r.id, cursor) },
          onSpeedRead = { cursor -> ttsClient?.pause(); go(Route.Rsvp(r.id, cursor)) },
          onArticleAction = { action ->
            if (action == ArticleAction.Delete) deleteArticle(r.id) else action.target?.let { moveReader(r.id, it) }
          },
          onHighlightRemoved = { change -> notices.show("Highlight removed") {
            if (!com.reader.app.data.HighlightRepository(db).undo(change)) notices.show("Later highlight changes were kept.")
          } },
          onOpenArticleHighlights = { go(Route.ArticleHighlights(r.id)) },
          onPauseAudio = { ttsClient?.pause() },
          onResumeAudio = { ttsClient?.play() },
          speechPlaying = ttsPlayback.documentId == r.id && ttsPlayback.playing,
          speechPlayWhenReady = ttsPlayback.documentId == r.id && ttsPlayback.playWhenReady,
          playerVisible = ttsPlayback.documentId == r.id && !ttsPlayback.ended,
          player = {
            if (ttsPlayback.documentId == r.id && !ttsPlayback.ended) {
              val spoken by remember { TtsPlaybackBus.sentences }.collectAsState(initial = remember { TtsPlaybackBus.state.value })
              TtsBar(spoken, com.reader.app.ui.theme.readerColors(settings.background),
                onPrev = { ttsClient?.prev() },
                onToggle = { if (ttsPlayback.playWhenReady) ttsClient?.pause() else ttsClient?.play() },
                onNext = { ttsClient?.next() },
                onSpeed = { speed ->
                  ttsClient?.setSpeed(speed)
                  lifecycleScope.launch { prefs.save(prefs.load().copy(ttsSpeed = speed)) }
                },
                onClose = { ttsClient?.stop() },
              )
            }
          },
        )
        is Route.Rsvp -> {
          var section by remember(r.id, r.from) { mutableStateOf<com.reader.app.data.PreparedSection?>(null) }
          var tokens by remember(r.id, r.from) { mutableStateOf<List<com.reader.app.rsvp.RsvpToken>?>(null) }
          var error by remember { mutableStateOf<String?>(null) }
          LaunchedEffect(r.id, r.from) {
            try {
              val repo = (application as com.reader.app.ReaderApp).articles
              val index = repo.index(r.id)
              val ready = repo.section(r.id, index.sectionFor(r.from.blockId))
              section = ready
              tokens = withContext(Dispatchers.Default) { RsvpModel.tokens(ready.projection) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Couldn’t open speed reader" }
          }
          if (error != null || tokens == null) {
            androidx.activity.compose.BackHandler { stack.pop(); tick++ }
            val colors = com.reader.app.ui.theme.readerColors(settings.background)
            androidx.compose.material3.Surface(modifier = Modifier.fillMaxSize(), color = colors.background, contentColor = colors.text) {
              androidx.compose.foundation.layout.Column(Modifier.padding(androidx.compose.ui.unit.Dp(24f))) {
                if (error != null) androidx.compose.material3.Text(error!!, color = colors.error)
                else if (com.reader.app.ui.theme.LocalDisplayPolicy.current.monochrome) androidx.compose.material3.Text("Opening speed reader…", color = colors.text)
                else androidx.compose.material3.CircularProgressIndicator(color = colors.text)
                androidx.compose.material3.TextButton(onClick = { stack.pop(); tick++ }) {
                  androidx.compose.material3.Text("Back to article", color = colors.text)
                }
              }
            }
          } else tokens?.let { ready ->
            val candidates = ready.indices.filter { ready[it].blockId == r.from.blockId }
            val start = candidates.lastOrNull { ready[it].start <= r.from.charOffset } ?: candidates.firstOrNull() ?: 0
            RsvpScreen(tokens = ready, settings = settings, startIndex = start,
              onWpm = { w -> lifecycleScope.launch { prefs.save(prefs.load().copy(rsvpWpm = w)) } },
              onPosition = { cursor -> app.persistenceScope.launch { offerSpeedPosition(r.id, section, ready, cursor); app.progress.flush() } },
              onExit = { cursor -> lifecycleScope.launch {
                offerSpeedPosition(r.id, section, ready, cursor)
                app.progress.flush()
                // Resume actual Speed progress, consuming any old search/quote landing.
                stack.pop()
                (stack.current() as? Route.Reader)?.let { previous -> destinationState.removeState(previous.toString()); stack.pop() }
                val resumed = Route.Reader(r.id)
                destinationState.removeState(resumed.toString())
                stack.push(resumed); tick++
              } },
            )
          }
        }
        is Route.Pairing -> {
          LaunchedEffect(pairingChannelId) {
            val channelId = pairingChannelId ?: return@LaunchedEffect
            while (true) {
              val channel = withContext(Dispatchers.IO) { db.channels().byId(channelId) }
              when (channel?.state) {
                "active" -> {
                  // A later Connect action must start a fresh scanner session.
                  pairingChannelId = null
                  pairingStatus = null
                  pairingError = null
                  feedback("Connected")
                  refresh()
                  pop()
                  break
                }
                "revoked" -> {
                  pairingChannelId = null
                  pairingStatus = null
                  pairingError = "Pairing expired or was cancelled. Make a new code on the other device."
                  break
                }
                null -> {
                  // byId excludes revoked rows, so a missing pending channel is terminal.
                  pairingStatus = null
                  pairingError = "Pairing expired or was cancelled. Make a new code on the other device."
                  pairingChannelId = null
                  break
                }
              }
              delay(500)
            }
          }
          PairingScreen(
            settings = settings,
            error = pairingError,
            status = pairingStatus,
            onCancel = {
              val channelId = pairingChannelId
              if (channelId != null) lifecycleScope.launch { PairingCoordinator(this@MainActivity).cancel(channelId) }
              pairingChannelId = null
              pairingStatus = null
              pairingError = null
              pop()
            },
            onScanned = { qrText ->
              lifecycleScope.launch {
                try {
                  pairingError = null
                  pairingStatus = "Sending an encrypted response through the agreed relays…"
                  val result = completePairing(qrText)
                  pairingChannelId = result.channelId.takeUnless { result.connected }
                  if (result.connected) {
                    pairingStatus = null
                    feedback("Connected")
                    refresh()
                    pop()
                  } else {
                    pairingStatus = if (result.acceptedRelays == 0) {
                      "${result.retryReason ?: "No relay confirmed the encrypted response yet."} Reader will retry until this pairing code expires…"
                    } else {
                      "Reply accepted by ${result.acceptedRelays} relay${if (result.acceptedRelays == 1) "" else "s"}. Waiting for the other device's authenticated confirmation…"
                    }
                  }
                } catch (e: Exception) {
                  pairingStatus = null
                  pairingError = e.message?.take(200) ?: "Pairing failed"
                }
              }
            },
          )
        }
        is Route.Invite -> com.reader.app.ui.screens.InviteScreen(
          onConnected = { feedback("Connected"); lifecycleScope.launch { refresh() }; pop() }, onCancel = ::pop)
        is Route.Highlight -> HighlightDetailScreen(r.id, db, notices = notices, onBack = ::pop,
          onSource = { documentId, quoteId -> go(Route.Reader(documentId, quoteId)) },
          onArticleHighlights = { go(Route.ArticleHighlights(it)) })
        is Route.ArticleHighlights -> ArticleHighlightsScreen(
          documentId = r.documentId, onBack = ::pop, notices = notices,
          onReview = { startId -> go(Route.ArticleReview(r.documentId, startId)) },
          onOpenSource = { documentId, quoteId -> go(Route.Reader(documentId, quoteId)) },
        )
        is Route.ArticleReview -> ArticleReviewScreen(
          documentId = r.documentId, startHighlightId = r.startHighlightId,
          onBack = { pop() },
          onOpenSource = { documentId, quoteId -> go(Route.Reader(documentId, quoteId)) },
        )
        is Route.Labels -> ManageLabelsScreen(db, prefs, onBack = ::pop,
          onMerge = { from, to -> lifecycleScope.launch {
            val current = prefs.load()
            if (from in current.labelIds) prefs.save(current.copy(labelIds = current.labelIds - from + to))
          } },
          onDeleted = { id -> lifecycleScope.launch { val current = prefs.load(); prefs.save(current.copy(labelIds = current.labelIds - id)) } })
        is Route.Settings -> SettingsScreen(
          settings = settings, channels = channels,
          libraryStats = libraryStats,
          onLabels = { go(Route.Labels) }, onConnect = { go(Route.Pairing) }, onInvite = { go(Route.Invite) },
          onSendLibrary = { id -> lifecycleScope.launch {
            withContext(Dispatchers.IO) { db.links().offerLibrary(id) }
            com.reader.app.sync.SendLibraryWorker.schedule(applicationContext)
            feedback("Your library goes to the other phone over Wi-Fi")
          } },
          syncHealth = syncHealth, syncing = syncing, onSync = {
            if (!syncing) { syncing = true; lifecycleScope.launch {
              try { withContext(Dispatchers.IO) { ReaderSyncSession(applicationContext).runOnce() } }
              finally { syncing = false }
            } }
          },
          onSettingsChange = { lifecycleScope.launch { prefs.save(it) } },
          signerLabel = "Private device key (Recommended). " + AmberSigner(this@MainActivity).status(),
          relaySummary = (channels.firstOrNull()?.relaysJson
            ?: "${READER_DEFAULT_RELAYS.size} default public relays (${READER_RELAY_WRITE_QUORUM} required per payload).") +
            "\n\nAdd up to 2 custom relays in Chrome Settings, then re-pair so both devices authenticate the same relay set. Another phone gets the relays of this one.",
          onBack = { pop(); lifecycleScope.launch { refresh() } },
          onRevokeChannel = { id ->
            lifecycleScope.launch {
              withContext(Dispatchers.IO) { db.channels().revoke(id, System.currentTimeMillis()) }
              keys.deleteChannelKey(id)
              refresh()
            }
          },
          onExport = { exportDestination.launch("reader-archive.zip") },
          onObsidianExport = { obsidianDestination.launch("reader-obsidian-highlights.zip") },
          onEncryptedBackup = { pass ->
            pendingBackupPassphrase?.fill('\u0000')
            pendingBackupPassphrase = pass.toCharArray()
            backupDestination.launch("library.readerbackup")
          },
          onEncryptedRestore = { pass ->
            pendingRestorePassphrase?.fill('\u0000')
            pendingRestorePassphrase = pass.toCharArray()
            backupSource.launch(arrayOf("*/*"))
          },
          onSignerInfo = {
            feedback("Random local keys by default. External signers only add provenance, never transport.")
          },
        )
      }
      }
      }
      if (showNowPlaying) {
        NowPlayingBar(
          state = ttsPlayback,
          colors = com.reader.app.ui.theme.appColors(),
          onOpen = { ttsPlayback.documentId?.let { target ->
            go(Route.Reader(target, at = TtsPlaybackBus.state.value.cursor?.takeIf { it.documentId == target }))
          } },
          onToggle = { if (ttsPlayback.playWhenReady) ttsClient?.pause() else ttsClient?.play() },
          onStop = { ttsClient?.stop() },
        )
      }
      if (rootVisible) ReaderBottomNavigation(if (route == Route.Settings) "settings" else if (selectedTab == "highlights") "highlights" else "shelf") { destination ->
        if (selectedTab != "highlights") shelfTab = if (route == Route.Archive) Triage.ARCHIVED else selectedTab
        stack.reset()
        when (destination) {
          "settings" -> stack.push(Route.Settings)
          "highlights" -> selectedTab = "highlights"
          else -> selectedTab = shelfTab
        }
        tick++
      }
      }
      notices.Host(Modifier.align(Alignment.BottomCenter).padding(bottom = (if (rootVisible) 88.dp else 12.dp) + (if (showNowPlaying) 56.dp else 0.dp)))
      }
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)
    handleIncomingIntent(intent)
  }

  override fun onUserInteraction() {
    super.onUserInteraction()
    com.reader.app.ui.theme.ReaderWindow.interactions.value++
  }

  // A public method of Activity; only the library's own override of it is marked as restricted.
  @android.annotation.SuppressLint("RestrictedApi")
  override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
    val forward = when (event.keyCode) {
      android.view.KeyEvent.KEYCODE_VOLUME_DOWN -> true
      android.view.KeyEvent.KEYCODE_VOLUME_UP -> false
      else -> return super.dispatchKeyEvent(event)
    }
    val turn = com.reader.app.ui.theme.ReaderWindow.turnPage ?: return super.dispatchKeyEvent(event)
    // The release is swallowed as well, or Android would show the volume.
    if (event.action != android.view.KeyEvent.ACTION_DOWN) return true
    onUserInteraction()
    return turn(forward) || super.dispatchKeyEvent(event)
  }

  private fun offerSpeedPosition(id: String, section: com.reader.app.data.PreparedSection?, tokens: List<com.reader.app.rsvp.RsvpToken>, cursor: SemanticCursor) {
    if (section == null) return
    val last = tokens.lastOrNull()?.let { it.blockId == cursor.blockId && it.start == cursor.charOffset } == true &&
      section.section == section.index.sections.lastIndex
    app.progress.offer(cursor.copy(documentId = id), if (last) 1f else section.fraction(section.projection.offset(cursor.blockId, cursor.charOffset)))
  }

  /** The ground for the next cold start, before the settings are read. */
  private fun rememberLaunchSurface(color: Int) {
    val store = getSharedPreferences("launch", MODE_PRIVATE)
    if (store.getInt("surface", 0) != color) store.edit().putInt("surface", color).apply()
  }

  override fun onResume() {
    super.onResume()
    refreshTick.value++
  }


  private fun handleIncomingIntent(intent: Intent) {
    // Opened again from the list of recent apps, Android repeats the old share.
    if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
    val shared = try { Ingest.handleIntentText(intent) } catch (_: RuntimeException) { null } ?: return
    app.persistenceScope.launch {
      try { app.shares.add(shared) }
      catch (e: kotlinx.coroutines.CancellationException) { throw e }
      catch (e: IllegalArgumentException) { tell("Couldn’t take this share: ${e.message?.take(120)}") }
      catch (_: Exception) { tell("Couldn’t take this share. Only text files work.") }
    }
  }

  private fun tell(message: String) = Toast.makeText(applicationContext, message, Toast.LENGTH_LONG).show()

  /** Belongs to the app, not to this screen: turning the phone does not stop an import. */
  private fun importShared(id: Long) {
    app.persistenceScope.launch {
      try {
        val saved = app.shares.import(id) ?: return@launch
        if (saved is Ingest.Saved.Link) com.reader.app.capture.CaptureWorker.scheduleById(applicationContext, saved.requestId)
        tell(saved.message)
        refreshTick.value++
        if (saved is Ingest.Saved.Link) observeCaptureForTruthfulToast(saved.requestId)
      } catch (e: kotlinx.coroutines.CancellationException) { throw e }
      catch (e: Exception) {
        postponedShares = postponedShares + id
        tell("Couldn’t add this share: ${e.message?.take(120) ?: "unknown problem"}")
      }
    }
  }

  /** Foreground-only truthful completion toast. Never interrupts reading beyond a toast. */
  private fun observeCaptureForTruthfulToast(requestId: String) {
    lifecycleScope.launch {
      try {
        val row = kotlinx.coroutines.withTimeoutOrNull(120_000) {
          db.captureRequests().observeById(requestId).first { it == null || it.state !in setOf("pending", "fetching") }
        } ?: return@launch
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
        when (row.state) {
          "completed" -> {
            val before = row.documentId?.let { db.documents().metadataById(it) }?.let { it.capturedAt < row.createdAt } == true
            notices.show(if (before) "Already in Reader. You find it in your Inbox." else "Ready to read.")
          }
          "link_only" -> notices.show("Link saved — ${row.errorMessage?.take(120) ?: "article text unavailable"}")
          "failed" -> notices.show(row.errorMessage?.take(120) ?: "Couldn’t fetch this article.")
          else -> return@launch
        }
        refreshTick.value++
      } catch (_: Exception) { /* best-effort toast only */ }
    }
  }

  private suspend fun completePairing(qrText: String): PairingCoordinator.BeginResult =
    PairingCoordinator(this).begin(qrText)

  /** Manual archive export: ZIP of md + metadata JSON. Never keys. Single-flight. */
  private suspend fun exportArchive(destination: Uri) {
    if (!exportMutex.tryLock()) {
      Toast.makeText(this, "Export already running. Please wait.", Toast.LENGTH_SHORT).show()
      return
    }
    var temporary: java.io.File? = null
    try {
      val app = application as com.reader.app.ReaderApp
      try { app.reading.flush() } finally { app.progress.flush() }
      val startedAt = System.currentTimeMillis()
      val archive = com.reader.app.data.ArchiveExporter(db).prepare(cacheDir)
      temporary = archive
      android.util.Log.i("NostrReaderExport", "prepared bytes=${archive.length()} millis=${System.currentTimeMillis() - startedAt}")
      withContext(Dispatchers.IO) {
        checkNotNull(contentResolver.openOutputStream(destination, "wt")) { "Destination is unavailable" }.use { output ->
          archive.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
              kotlin.coroutines.coroutineContext.ensureActive()
              val n = input.read(buffer); if (n < 0) break
              output.write(buffer, 0, n)
            }
          }
        }
        // Read back the selected destination, including providers outside Reader.
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        fun hash(input: java.io.InputStream): ByteArray = input.use {
          digest.reset(); val buffer = ByteArray(64 * 1024)
          while (true) { val n = it.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
          digest.digest()
        }
        check(hash(archive.inputStream()).contentEquals(hash(checkNotNull(contentResolver.openInputStream(destination))))) { "Destination verification failed" }
      }
      Toast.makeText(this, "Export checked and complete. It holds plain text — keep it somewhere safe.", Toast.LENGTH_LONG).show()
    } catch (error: Exception) {
      if (error is kotlinx.coroutines.CancellationException) {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
          runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, destination) }
          runCatching { temporary?.delete() }
        }
        throw error
      }
      val removed = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        runCatching { android.provider.DocumentsContract.deleteDocument(contentResolver, destination) }.getOrDefault(false)
      }
      // MediaStore/Downloads providers reject DocumentsContract.deleteDocument;
      // the warning tells the user to remove the partial file manually.
      Toast.makeText(this, if (removed) "Export did not complete; destination removed." else "Export did not complete. Delete the incomplete destination file.", Toast.LENGTH_LONG).show()
    } finally {
      withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { runCatching { temporary?.delete() } }
      exportMutex.unlock()
    }
  }

  private suspend fun exportObsidian(destination: Uri) {
    if (!exportMutex.tryLock()) {
      feedback("Export already running. Please wait.")
      return
    }
    try {
      val (count, zipBytes) = com.reader.app.data.ObsidianExport.exportZip(db)
      withContext(Dispatchers.IO) {
        checkNotNull(contentResolver.openOutputStream(destination, "wt")) { "Destination is unavailable" }.use { it.write(zipBytes) }
      }
      feedback("Exported $count highlights as Obsidian Markdown.")
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (e: Exception) {
      feedback("Obsidian export failed: ${e.message?.take(120)}")
    } finally {
      exportMutex.unlock()
    }
  }

  private suspend fun exportEncryptedBackup(destination: Uri, passphrase: CharArray) {
    if (!exportMutex.tryLock()) {
      passphrase.fill('\u0000')
      feedback("Export already running. Please wait.")
      return
    }
    try {
      val app = application as com.reader.app.ReaderApp
      try { app.reading.flush() } finally { app.progress.flush() }
      val encrypted = com.reader.app.data.LibraryBackup.exportEncrypted(db, passphrase)
      withContext(Dispatchers.IO) {
        checkNotNull(contentResolver.openOutputStream(destination, "wt")) { "Destination is unavailable" }.use { it.write(encrypted) }
      }
      feedback("Encrypted backup saved.")
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (e: Exception) {
      feedback("Encrypted backup failed: ${e.message?.take(120)}")
    } finally {
      passphrase.fill('\u0000')
      exportMutex.unlock()
    }
  }

  private suspend fun restoreEncryptedBackup(source: Uri, passphrase: CharArray) {
    if (!exportMutex.tryLock()) {
      passphrase.fill('\u0000')
      feedback("Another export or restore is running. Please wait.")
      return
    }
    try {
      val bytes = withContext(Dispatchers.IO) {
        val out = java.io.ByteArrayOutputStream()
        val maxBytes = 128 * 1024 * 1024
        checkNotNull(contentResolver.openInputStream(source)) { "Backup file is unavailable" }.use { input ->
          val buf = ByteArray(32 * 1024)
          var total = 0
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= maxBytes) { "Backup file exceeds 128 MB limit" }
            out.write(buf, 0, n)
          }
        }
        out.toByteArray()
      }
      val summary = com.reader.app.data.LibraryBackup.importEncrypted(db, bytes, passphrase)
      refreshTick.value++
      val labelNote = if (summary.labelsRestored > 0) ", ${summary.labelsRestored} labels" else ""
      feedback("Restored ${summary.documentsRestored} articles, ${summary.highlightsRestored} highlights$labelNote.")
    } catch (e: kotlinx.coroutines.CancellationException) {
      throw e
    } catch (e: Exception) {
      feedback("Restore failed: ${e.message?.take(120)}")
    } finally {
      passphrase.fill('\u0000')
      exportMutex.unlock()
    }
  }

  override fun onStop() {
    // Backgrounding the Activity must not touch playback: the service owns it.
    val app = application as com.reader.app.ReaderApp
    app.persistenceScope.launch {
      try {
        try { app.reading.flush() } finally { app.progress.flush() }
      } catch (_: kotlinx.coroutines.CancellationException) { /* scope cancelled */ }
      catch (_: Exception) { /* failure.value surfaces Retry on next launch */ }
    }
    super.onStop()
  }

  override fun onDestroy() {
    // Detach only; a running session outlives this Activity.
    ttsClient?.release()
    ttsClient = null
    super.onDestroy()
  }
}

/** Optional introduction; existing welcome articles are never replaced. */
private const val WELCOME_MARKDOWN = """# Welcome to Reader

A quiet place for things worth reading. Your saved article text and highlights are available offline on this phone.

- **Inbox** collects new articles. In **Reader**, swipe right to prioritize or left to save for later. Article menus offer the same choices.
- **Continue reading** brings you back to your latest unfinished article. **Contents** and **Find in article** help you explore without losing your place.
- Press and hold a passage, adjust the handles, then choose **Highlight**. Find your saved passages in **Highlights**; mark favorites Important and choose Review when you want to revisit them.
- **Appearance** changes size, spacing, background and font. **Listen** reads aloud; **Speed** lets you try one word at a time.
- At the end, choose **Finish & archive** when you are ready. Ordinary Archive simply puts an article away.

To save something new, share a page to Reader from an Android app or use the + button to paste a link or text. Connect Chrome in Settings to send articles from your computer. A link becomes ready for offline reading when its article text has been fetched.
"""
