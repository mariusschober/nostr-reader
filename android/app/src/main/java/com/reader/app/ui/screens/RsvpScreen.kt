package com.reader.app.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.reader.app.core.ReaderCore
import com.reader.app.cursor.SemanticCursor
import com.reader.app.prefs.ReaderSettings
import com.reader.app.rsvp.RsvpModel
import com.reader.app.rsvp.RsvpToken
import com.reader.app.ui.theme.ReaderFonts
import com.reader.app.ui.theme.readerColors
import com.reader.app.ui.theme.fontFor
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

import androidx.activity.compose.BackHandler

/** Genuine single-word RSVP. Focal glyph X is physically anchored. */
@Composable
fun RsvpScreen(
  tokens: List<RsvpToken>,
  settings: ReaderSettings,
  startIndex: Int,
  onWpm: (Int) -> Unit,
  onExit: (SemanticCursor) -> Unit,
  /** The place reached so far, whenever the words stop. */
  onPosition: (SemanticCursor) -> Unit = {},
) {
  val c = readerColors(settings.background)
  val font = fontFor(settings.font)
  // No lock screen while words are running; paused, the screen may go dark as usual.
  val keepAwakeContext = androidx.compose.ui.platform.LocalContext.current
  var playing by rememberSaveable { mutableStateOf(false) }
  androidx.compose.runtime.DisposableEffect(playing) {
    val window = (keepAwakeContext as? android.app.Activity)?.window
    if (playing) window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
  }
  var index by rememberSaveable { mutableStateOf(startIndex.coerceIn(0, (tokens.size - 1).coerceAtLeast(0))) }
  var wpm by rememberSaveable { mutableStateOf(settings.rsvpWpm) }
  BackHandler { onExit(cursorOf(tokens, index)) }
  val token = tokens.getOrNull(index)
  val lifecycleOwner = LocalLifecycleOwner.current
  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) playing = false }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  // Android may close a paused app without asking; the place is stored before that.
  var touched by remember { mutableStateOf(false) }
  LaunchedEffect(playing) {
    if (playing) touched = true else if (touched) onPosition(cursorOf(tokens, index))
  }

  // Monotonic scheduler: absolute deadlines, no drift accumulation.
  LaunchedEffect(playing, wpm, tokens) {
    if (!playing) return@LaunchedEffect
    val sched = RsvpModel.Scheduler(wpm)
    sched.reset(SystemClock.elapsedRealtime())
    var i = index
    while (isActive && i < tokens.size) {
      if (!playing) break
      val t = tokens[i]
      val isParagraphBreak = i > 0 && tokens[i].blockId != tokens[i - 1].blockId
      // Absolute-deadline scheduling: sleep only the remaining time so
      // frame/overhead costs never accumulate into drift.
      sched.delayFor(t, paragraphBreak = isParagraphBreak)
      val wait = (sched.deadline() - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
      if (wait > 0) delay(wait)
      if (!isActive || !playing) break
      i++
      index = i.coerceAtMost(tokens.size - 1)
    }
    if (i >= tokens.size) {
      playing = false
    }
  }

  val progress = if (tokens.size > 1) (index.toFloat() / (tokens.size - 1)).coerceIn(0f, 1f) else 0f
  val remainingMins = (((tokens.size - index).coerceAtLeast(0) + wpm - 1) / wpm.coerceAtLeast(1))

  Scaffold(containerColor = c.background) { pad ->
    Box(
      Modifier.padding(pad).fillMaxSize().clickable { playing = !playing },
      contentAlignment = Alignment.Center,
    ) {
      if (token == null) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          Text("This part has no words for speed reading.", color = c.text)
          TextButton(onClick = { onExit(cursorOf(tokens, index)) }) { Text("Exit", color = c.text) }
        }
      } else if (playing) {
        FocalReticle(colors = c) {
          FocalWord(token = token.text, font = font, colors = c)
        }
        Column(
          modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 32.dp, vertical = 24.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth().height(2.dp),
            color = c.focal,
            trackColor = c.divider,
          )
          Spacer(Modifier.height(8.dp))
          Text(
            "${index + 1} / ${tokens.size} · ~${remainingMins}m left",
            fontFamily = ReaderFonts.Ui, fontSize = 12.sp, color = c.secondary,
          )
        }
      } else {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
          FocalReticle(colors = c) {
            FocalWord(token = token.text, font = font, colors = c)
          }
          Spacer(Modifier.height(32.dp))
          Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onExit(cursorOf(tokens, index)) }) { Text("Exit", color = c.text, fontFamily = ReaderFonts.Ui) }
            TextButton(onClick = { index = (index - 10).coerceAtLeast(0) }) { Text("-10", color = c.text, fontFamily = ReaderFonts.Ui) }
            Button(
              onClick = { playing = true },
              colors = ButtonDefaults.buttonColors(containerColor = c.text, contentColor = c.background),
            ) { Text("Play", fontFamily = ReaderFonts.Ui) }
            TextButton(onClick = { index = (index + 10).coerceAtMost(tokens.size - 1) }) { Text("+10", color = c.text, fontFamily = ReaderFonts.Ui) }
          }
          Text("$wpm WPM · ~${remainingMins}m left", fontFamily = ReaderFonts.Ui, color = c.secondary)
          Slider(
            value = wpm.toFloat(), onValueChange = { wpm = it.toInt() }, onValueChangeFinished = { onWpm(wpm) },
            valueRange = 100f..1200f, steps = 43,
            modifier = Modifier.padding(horizontal = 48.dp),
            colors = SliderDefaults.colors(thumbColor = c.text, activeTrackColor = c.text, inactiveTrackColor = c.divider),
          )
        }
      }
    }
  }
}

@Composable
private fun FocalReticle(colors: com.reader.app.ui.theme.ReaderColors, content: @Composable () -> Unit) {
  Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    HorizontalDivider(color = colors.divider, thickness = 1.dp)
    Box(Modifier.width(1.5.dp).height(8.dp).align(Alignment.CenterHorizontally)) {
      HorizontalDivider(color = colors.focal, thickness = 8.dp)
    }
    Spacer(Modifier.height(8.dp))
    content()
    Spacer(Modifier.height(8.dp))
    Box(Modifier.width(1.5.dp).height(8.dp).align(Alignment.CenterHorizontally)) {
      HorizontalDivider(color = colors.focal, thickness = 8.dp)
    }
    HorizontalDivider(color = colors.divider, thickness = 1.dp)
  }
}

private fun cursorOf(tokens: List<RsvpToken>, index: Int): SemanticCursor {
  val t = tokens.getOrNull(index) ?: return SemanticCursor("", "b0", 0)
  return SemanticCursor("", t.blockId, t.start)
}

/** Custom layout: [left][FOCAL][right] with the focal glyph fixed at center X. */
@Composable
private fun FocalWord(token: String, font: FontFamily, colors: com.reader.app.ui.theme.ReaderColors) {
  val boundaries = remember(token) { com.reader.app.core.Graphemes(token) }
  // Keep one whole grapheme together; never split a combining/emoji sequence.
  val focalIdx = boundaries.floor(ReaderCore.Rsvp.focalIndex(token.length))
  val focalEnd = boundaries.ceil((focalIdx + 1).coerceAtMost(token.length))
  val left = token.substring(0, focalIdx)
  val focal = token.substring(focalIdx, focalEnd)
  val right = token.substring(focalEnd)
  val mono = com.reader.app.ui.theme.LocalDisplayPolicy.current.monochrome
  // Fit one long token as a coordinated layout: bounded reduction for unusual
  // words only, ordinary words keep full size.
  val wordSize = when {
    token.length > 20 -> 30.sp
    token.length > 12 -> 40.sp
    else -> 48.sp
  }
  // All three segments share the same line metrics. The focal segment only
  // changes weight/colour/decoration; it must not inherit a different display
  // style that moves its baseline relative to the surrounding word.
  val segmentStyle = androidx.compose.material3.MaterialTheme.typography.displayLarge.copy(
    fontFamily = font,
    fontSize = wordSize,
  )
  Layout(
    content = {
      Text(left, style = segmentStyle, color = colors.text, maxLines = 1)
      Text(
        focal,
        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
        // Keep the normal-theme accent that makes the focal grapheme easy to
        // track. Monochrome/e-ink deliberately collapses this role to the
        // same black as the surrounding word; its bold + underline cue is
        // the reliable distinction on a panel without colour.
        color = if (mono) colors.text else colors.focal,
        style = segmentStyle.copy(textDecoration = if (mono) androidx.compose.ui.text.style.TextDecoration.Underline else null),
        maxLines = 1,
      )
      Text(right, style = segmentStyle, color = colors.text, maxLines = 1)
    },
  ) { measurables, constraints ->
    // Measure with final weights so the emphasized glyph never hops.
    val leftP = measurables[0].measure(constraints)
    val focalP = measurables[1].measure(constraints)
    val rightP = measurables[2].measure(constraints)
    // Align by the actual first baseline rather than each placeable's top.
    // Bold fonts and decorations can have different ascent/descent metrics;
    // this keeps the three fragments on one typographic line.
    fun baselineOf(placeable: Placeable): Int = placeable[FirstBaseline]
      .takeUnless { it == AlignmentLine.Unspecified }
      ?: placeable.height
    val baseline = maxOf(baselineOf(leftP), baselineOf(focalP), baselineOf(rightP))
    val leftY = baseline - baselineOf(leftP)
    val focalY = baseline - baselineOf(focalP)
    val rightY = baseline - baselineOf(rightP)
    val cx = constraints.maxWidth / 2
    val focalX = cx - focalP.width / 2 // anchored: never moves
    val height = maxOf(leftY + leftP.height, focalY + focalP.height, rightY + rightP.height)
    layout(constraints.maxWidth, height) {
      leftP.placeRelative(focalX - leftP.width, leftY)
      focalP.placeRelative(focalX, focalY)
      rightP.placeRelative(focalX + focalP.width, rightY)
    }
  }
}
