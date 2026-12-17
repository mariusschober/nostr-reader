package com.reader.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoveToInbox
import androidx.compose.foundation.background
import com.reader.app.ui.ArticleAction
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reader.app.core.ReaderCore
import com.reader.app.data.DocumentSummary
import com.reader.app.prefs.ReaderSettings
import com.reader.app.ui.Triage
import com.reader.app.ui.theme.ReaderFonts
import com.reader.app.ui.theme.appColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun InboxScreen(
  lists: Map<String, List<DocumentSummary>>,
  minutes: Map<String, Int>,
  settings: ReaderSettings,
  onOpen: (String) -> Unit,
  onMove: (id: String, target: String) -> Unit,
  onUndoMove: (id: String, previous: String) -> Unit,
  onUnarchive: (String) -> Unit,
  onDelete: (String) -> Unit,
  onImportFile: () -> Unit,
  onPasteText: (String) -> Unit,
  onPair: () -> Unit,
  onSettings: () -> Unit,
  loaded: Boolean,
  selectedTab: String,
  onSelectTab: (String) -> Unit,
  highlights: @Composable () -> Unit,
  readerMove: Triple<String, String, String>? = null,
  onReaderMoveConsumed: () -> Unit = {},
  archiveMode: Boolean = false,
  onArchiveOpen: () -> Unit = {},
  onArchiveBack: () -> Unit = {},
  syncing: Boolean = false,
  onSyncNow: (() -> Unit)? = null,
  onSearch: (suspend (String) -> List<DocumentSummary>)? = null,
  listState: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),

) {
  val c = appColors()
  val tab = if (archiveMode) Triage.ARCHIVED else selectedTab
  BackHandler(enabled = archiveMode, onBack = onArchiveBack)
  LaunchedEffect(archiveMode, selectedTab) {
    if (!archiveMode && selectedTab == Triage.ARCHIVED) onSelectTab(Triage.INBOX)
  }
  var menuFor by remember { mutableStateOf<String?>(null) }
  var showAdd by remember { mutableStateOf(false) }
  var showPaste by remember { mutableStateOf(false) }
  var searching by remember { mutableStateOf(false) }
  var searchQuery by remember { mutableStateOf("") }
  var searchResults by remember { mutableStateOf<List<DocumentSummary>?>(null) }
  LaunchedEffect(searching, searchQuery) {
    val q = searchQuery.trim()
    if (!searching || q.isEmpty() || onSearch == null) {
      searchResults = null
      return@LaunchedEffect
    }
    kotlinx.coroutines.delay(180)
    searchResults = runCatching { onSearch(q) }.getOrNull()
  }
  val snackbar = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  LaunchedEffect(readerMove) {
    val move = readerMove ?: return@LaunchedEffect
    if (snackbar.showSnackbar(Triage.movedLabel(move.third), "Undo", withDismissAction = true,
        duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) onUndoMove(move.first, move.second)
    onReaderMoveConsumed()
  }
  Scaffold(
    containerColor = c.background,
    snackbarHost = {
      SnackbarHost(snackbar) { data ->
        Snackbar(
          snackbarData = data, containerColor = c.text, contentColor = c.background,
          actionColor = if (com.reader.app.ui.theme.LocalReaderDark.current) com.reader.app.ui.theme.Flexoki.Blue600 else com.reader.app.ui.theme.Flexoki.Blue400,
        )
      }
    },
    topBar = {
      Column {
        Row(Modifier.fillMaxWidth().padding(20.dp, 16.dp, 12.dp, 4.dp), verticalAlignment = Alignment.CenterVertically) {
          if (archiveMode) IconButton(onClick = onArchiveBack) { Icon(Icons.Default.ArrowBack, "Back") }
          Text(if (archiveMode) "Archive" else "Reader", fontFamily = ReaderFonts.Ui, fontWeight = FontWeight.Bold, fontSize = 22.sp, color = c.text)
          Spacer(Modifier.weight(1f))
          IconButton(onClick = { searching = !searching; if (!searching) searchQuery = "" }) {
            Icon(if (searching) Icons.Default.Close else Icons.Default.Search, contentDescription = "Search library", tint = c.text)
          }
          if (onSyncNow != null && !archiveMode) {
            IconButton(onClick = onSyncNow, enabled = !syncing) {
              Icon(Icons.Default.Refresh, contentDescription = "Sync now", tint = if (syncing) c.secondary else c.text)
            }
          }
          IconButton(onClick = { showAdd = true }) {
            Icon(Icons.Default.Add, contentDescription = "Import, paste, or pair", tint = c.text)
          }
          IconButton(onClick = onArchiveOpen, enabled = !archiveMode) {
            Icon(Icons.Default.Archive, contentDescription = "Open archive", tint = c.text)
          }
          IconButton(onClick = onSettings) {
            Icon(Icons.Default.MoreVert, contentDescription = "Settings", tint = c.text)
          }
        }
        if (searching) {
          OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            singleLine = true,
            placeholder = { Text("Search articles, body text & highlights…", fontFamily = ReaderFonts.Ui, color = c.secondary) },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
          )
        }
      }
    },
  ) { pad ->
    Column(Modifier.padding(pad)) {
      val trimmedQuery = searchQuery.trim()
      val isFiltering = searching && trimmedQuery.isNotEmpty()
      if (!archiveMode && !isFiltering) Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.Bottom,
      ) {
        listOf(Triage.INBOX, Triage.PRIORITY, Triage.LATER, "highlights").forEachIndexed { i, key ->
          if (i > 0) Spacer(Modifier.width(20.dp))
          TabText(Triage.tabLabel(key), selected = tab == key, color = c, onClick = { onSelectTab(key) })
        }
        Spacer(Modifier.weight(1f))
        Text(
          ReaderCore.formatAttention(minutes[tab] ?: 0),
          fontFamily = ReaderFonts.Ui, fontSize = 15.sp, color = c.secondary,
        )
      }
      val list = if (isFiltering) {
        searchResults ?: lists.values.flatten().filter { doc ->
          doc.title.contains(trimmedQuery, ignoreCase = true) ||
            (doc.sourceName?.contains(trimmedQuery, ignoreCase = true) == true) ||
            doc.sourceType.contains(trimmedQuery, ignoreCase = true)
        }
      } else {
        lists[tab].orEmpty()
      }
      if (!loaded) CircularProgressIndicator(Modifier.padding(24.dp))
      else if (tab == "highlights" && !isFiltering) highlights()
      else if (list.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Text(
            if (isFiltering) "No articles matching “$trimmedQuery”." else emptyHint(tab),
            fontFamily = ReaderFonts.Ui, color = c.secondary, fontSize = 15.sp,
          )
        }
      } else {
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp), state = listState) {
          items(list, key = { it.documentId }) { d ->
            if (tab == Triage.ARCHIVED) {
              ArchiveSwipeRow(d, c, onOpen = { onOpen(d.documentId) }, onMenu = { menuFor = d.documentId }, onAction = { action ->
                if (action == ArticleAction.Delete) onDelete(d.documentId) else onUnarchive(d.documentId)
              })
            } else {
              SwipeRow(
                doc = d, list = if (isFiltering) d.list else tab, colors = c,
                onOpen = { onOpen(d.documentId) },
                onSwiped = { target ->
                  val previous = if (isFiltering) d.list else tab
                  onMove(d.documentId, target)
                  scope.launch {
                    val res = snackbar.showSnackbar(Triage.movedLabel(target), actionLabel = "Undo")
                    if (res == SnackbarResult.ActionPerformed) onUndoMove(d.documentId, previous)
                  }
                },
              )
            }
            Divider(color = c.divider, thickness = 0.5.dp)
          }
        }
      }
    }
  }
  if (showAdd) {
    AlertDialog(
      onDismissRequest = { showAdd = false },
      containerColor = c.background,
      title = { Text("Add", fontFamily = ReaderFonts.Ui, color = c.text) },
      text = {
        Column {
          AddOption("Import file", c) { showAdd = false; onImportFile() }
          AddOption("Paste text or markdown", c) { showAdd = false; showPaste = true }
          AddOption("Pair Chrome", c) { showAdd = false; onPair() }
        }
      },
      confirmButton = {},
    )
  }
  if (showPaste) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
      onDismissRequest = { showPaste = false },
      containerColor = c.background,
      title = { Text("Paste", fontFamily = ReaderFonts.Ui, color = c.text) },
      text = {
        OutlinedTextField(
          value = text, onValueChange = { text = it },
          placeholder = { Text("Paste text or markdown…", fontFamily = ReaderFonts.Ui) },
          modifier = Modifier.fillMaxWidth().height(220.dp),
          keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
      },
      confirmButton = {
        TextButton(
          onClick = { showPaste = false; onPasteText(text) },
          enabled = text.isNotBlank(),
          colors = ButtonDefaults.textButtonColors(contentColor = c.text),
        ) { Text("Save", fontFamily = ReaderFonts.Ui) }
      },
      dismissButton = {
        TextButton(onClick = { showPaste = false }, colors = ButtonDefaults.textButtonColors(contentColor = c.text)) {
          Text("Cancel", fontFamily = ReaderFonts.Ui)
        }
      },
    )
  }
  menuFor?.let { id ->
    AlertDialog(
      onDismissRequest = { menuFor = null },
      containerColor = c.background,
      title = { Text("Article", fontFamily = ReaderFonts.Ui, color = c.text) },
      text = { Text("Unarchive returns it to the inbox.", fontFamily = ReaderFonts.Ui, color = c.text) },
      confirmButton = {
        TextButton(onClick = { menuFor = null; onUnarchive(id) }, colors = ButtonDefaults.textButtonColors(contentColor = c.text)) {
          Text("Unarchive", fontFamily = ReaderFonts.Ui)
        }
      },
      dismissButton = {
        TextButton(onClick = { menuFor = null; onDelete(id) }, colors = ButtonDefaults.textButtonColors(contentColor = c.error)) {
          Text("Delete permanently", fontFamily = ReaderFonts.Ui)
        }
      },
    )
  }
}

private fun emptyHint(tab: String): String = when (tab) {
  Triage.INBOX -> "Nothing here yet.\nSend something from Chrome."
  Triage.PRIORITY -> "Nothing prioritized.\nSwipe a row right in the Inbox."
  Triage.LATER -> "Nothing saved for later."
  else -> "No archived articles."
}

@Composable
private fun AddOption(label: String, c: com.reader.app.ui.theme.ReaderColors, onClick: () -> Unit) {
  TextButton(onClick = onClick, colors = ButtonDefaults.textButtonColors(contentColor = c.text)) {
    Text(label, fontFamily = ReaderFonts.Ui)
  }
}

@Composable
private fun TabText(text: String, selected: Boolean, color: com.reader.app.ui.theme.ReaderColors, onClick: () -> Unit) {
  Column(Modifier.clickable(onClick = onClick)) {
    Text(
      text, fontFamily = ReaderFonts.Ui, fontSize = 17.sp,
      fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
      color = if (selected) color.text else color.secondary,
    )
    Spacer(Modifier.height(2.dp))
    if (selected) Divider(color = color.focal, thickness = 2.dp, modifier = Modifier.width(28.dp))
  }
}

@Composable
private fun SwipeRow(
  doc: DocumentSummary,
  list: String,
  colors: com.reader.app.ui.theme.ReaderColors,
  onOpen: () -> Unit,
  onSwiped: (target: String) -> Unit,
) {
  // Tap-vs-swipe arbitration, textbook pattern: stock clickable owns
  // taps (it completes press→up only when no drag consumed the stream);
  // detectHorizontalDragGestures owns horizontal swipes and sets a guard
  // so the up that ends a swipe can't double-fire onClick.
  // NOTE (bug #1 post-mortem, 2026-09-04): row taps were never a gesture
  // problem — every detector variant fired fine. Navigation itself was
  // broken: MainActivity pushed routes + bumped a `tick` state nobody read,
  // so no recomposition ever rendered the new route. Fixed by keying the
  // route lookup on tick. (Also: Log.d is invisible on the TCL — verify
  // via screenshots/DB only.)
  val offset = remember { Animatable(0f) }
  val scope = rememberCoroutineScope()

  var gestureDrag by remember { mutableStateOf(false) }
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val density = LocalDensity.current
    val widthPx = with(density) { maxWidth.toPx() }
    val thresholdPx = widthPx * 0.35f
    fun settle() {
      scope.launch {
        val end = offset.value
        val hit = if (kotlin.math.abs(end) > thresholdPx) {
          Triage.swipeTarget(
            list,
            if (end > 0) Triage.Swipe.RIGHT else Triage.Swipe.LEFT,
          )
        } else {
          null
        }
        if (hit != null) {
          onSwiped(hit)
          offset.snapTo(0f)
        } else {
          offset.animateTo(0f)
        }
        gestureDrag = false
      }
    }
    val target = if (offset.value > 1f) {
      Triage.swipeTarget(list, Triage.Swipe.RIGHT)
    } else if (offset.value < -1f) {
      Triage.swipeTarget(list, Triage.Swipe.LEFT)
    } else {
      null
    }
    if (target != null) {
      val tint = if (target == Triage.PRIORITY) colors.success else colors.warning
      Box(
        Modifier.matchParentSize().padding(horizontal = 8.dp),
        contentAlignment = if (offset.value > 0) Alignment.CenterStart else Alignment.CenterEnd,
      ) {
        Text(
          Triage.tabLabel(target), fontFamily = ReaderFonts.Ui, fontWeight = FontWeight.Bold,
          fontSize = 14.sp, color = tint,
        )
      }
    }
    Box(
      Modifier
        .offset { IntOffset(offset.value.roundToInt(), 0) }
        .clickable(
          indication = null,
          interactionSource = remember { MutableInteractionSource() },
          onClick = { if (!gestureDrag) onOpen() },
        )
        .pointerInput(list, widthPx) {
          detectHorizontalDragGestures(
            onDragStart = { gestureDrag = true },
            onDragCancel = { settle() },
            onDragEnd = { settle() },
            onHorizontalDrag = { change, dx ->
              scope.launch { offset.snapTo((offset.value + dx).coerceIn(-widthPx, widthPx)) }
              change.consume()
            },
          )
        },
    ) {
      ArticleRow(doc, colors, onOpen = onOpen, onMenu = null)
    }
  }
}

@Composable
fun ArticleRow(
  d: DocumentSummary,
  c: com.reader.app.ui.theme.ReaderColors,
  onOpen: () -> Unit,
  onMenu: (() -> Unit)?,
) {
  val complete = d.progressFraction >= 0.999f
  Column(
    Modifier.fillMaxWidth().clickable(
      indication = null,
      interactionSource = remember { MutableInteractionSource() },
    ) { onOpen() }.padding(vertical = 12.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(
        d.title, fontFamily = ReaderFonts.Ui, fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
        color = if (complete) c.text.copy(alpha = 0.55f) else c.text,
        maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
      )
      if (complete) {
        Spacer(Modifier.width(8.dp))
        Icon(Icons.Default.Check, contentDescription = "Read", tint = c.secondary)
      }
      // Archive rows (the only callers passing onMenu) previously had no
      // affordance at all: onMenu was never invoked — the overflow dialog
      // was unreachable. Tap opens; ⋮ opens the menu.
      if (onMenu != null) {
        IconButton(onClick = onMenu) {
          Icon(Icons.Default.MoreVert, contentDescription = "Article options", tint = c.secondary)
        }
      }
    }
    Spacer(Modifier.height(2.dp))
    val mins = ReaderCore.readingMinutes(d.wordCount)
    val sourceLabel = displaySourceLabel(d.sourceName, d.sourceType)
    Text("$sourceLabel · $mins min", fontFamily = ReaderFonts.Ui, fontSize = 13.sp, color = c.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (d.progressFraction > 0.01f && d.progressFraction < 0.999f) {
      Spacer(Modifier.height(6.dp))
      LinearProgressIndicator(
        progress = d.progressFraction.coerceIn(0f, 1f),
        modifier = Modifier.fillMaxWidth().height(2.dp),
        color = c.text, trackColor = c.divider,
      )
    }
  }
}

private fun displaySourceLabel(sourceName: String?, sourceType: String): String {
  if (!sourceName.isNullOrBlank()) return sourceName
  return when (sourceType) {
    "android-share" -> "Shared"
    "android-process-text" -> "Selected text"
    "web" -> "Web"
    "chatgpt" -> "ChatGPT"
    "claude" -> "Claude"
    "gemini" -> "Gemini"
    "perplexity" -> "Perplexity"
    "notebook" -> "NotebookLM"
    "grok" -> "Grok"
    "substack" -> "Substack"
    "x" -> "X"
    "selection" -> "Selection"
    "paste" -> "Pasted"
    "file" -> "File"
    "mac-share", "mac-quick-action" -> "Mac"
    else -> sourceType.replaceFirstChar { it.uppercase() }
  }
}


@Composable
private fun ArchiveSwipeRow(doc: DocumentSummary, colors: com.reader.app.ui.theme.ReaderColors,
                            onOpen: () -> Unit, onMenu: () -> Unit, onAction: (ArticleAction) -> Unit) {
  var offset by remember(doc.documentId) { mutableFloatStateOf(0f) }
  var dragging by remember { mutableStateOf(false) }
  val latestAction by rememberUpdatedState(onAction)
  BoxWithConstraints(Modifier.fillMaxWidth()) {
    val width = with(LocalDensity.current) { maxWidth.toPx() }
    val action = ArticleAction.forArticle(Triage.ARCHIVED, offset > 0)!!
    val armed = ArticleAction.commits(action, offset, width)
    if (offset != 0f) Row(Modifier.matchParentSize().padding(8.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = if (offset > 0) Arrangement.Start else Arrangement.End) {
      val tint = if (action == ArticleAction.Delete) colors.error else colors.link
      Icon(if (action == ArticleAction.Delete) Icons.Default.Delete else Icons.Default.MoveToInbox, null, tint = tint)
      Spacer(Modifier.width(6.dp))
      Text(if (armed) action.releaseLabel else action.label, color = tint, fontFamily = ReaderFonts.Ui, fontSize = 13.sp)
    }
    Box(Modifier.offset { IntOffset(offset.roundToInt(), 0) }.background(colors.background).pointerInput(doc.documentId, width) {
      detectHorizontalDragGestures(
        onDragStart = { dragging = true },
        onDragCancel = { offset = 0f; dragging = false },
        onDragEnd = {
          val selected = ArticleAction.forArticle(Triage.ARCHIVED, offset > 0)!!
          val commit = ArticleAction.commits(selected, offset, width)
          offset = 0f; dragging = false
          if (commit) latestAction(selected)
        },
        onHorizontalDrag = { change, amount -> change.consume(); offset = (offset + amount).coerceIn(-width, width) },
      )
    }) { ArticleRow(doc, colors, onOpen = { if (!dragging) onOpen() }, onMenu = onMenu) }
  }
}
