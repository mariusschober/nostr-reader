package com.reader.app.ui.screens

import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ReplacementSpan
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.reader.app.ui.theme.ReaderColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt

/** A picture of the article on screen; [file] exists once it has arrived. */
class ArticlePicture(val src: String, val width: Int, val height: Int, val file: File)

/**
 * The pictures of one displayed article part, and the measure they are drawn to. Text and offsets are
 * those of the article without pictures: a picture only covers the words "[...]" that name it.
 */
class PictureFrame(pictures: Map<String, ArticlePicture>, private val scope: CoroutineScope, internal val density: Float, internal val tallest: Int) {
  /** What there is room for in the text. Main thread. */
  var pictures = pictures
    private set
  /** Width of the text column, set before the text is laid out. */
  var width = 0
  /** The line spacing of the text also stretches the line a picture stands in; the picture makes up for it. */
  var spacing = 1f
  var monochrome = false
  var changed: () -> Unit = {}

  /** The page colour, which lies behind a picture that is transparent in places. */
  internal var ground = Color.TRANSPARENT
  private val limit = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L * 1024 * 1024)
  /** The one used longest ago comes first. */
  private val bitmaps = LinkedHashMap<String, Bitmap>(16, .75f, true)
  private val loading = HashSet<String>()

  /** The picture if it is at hand; otherwise it is loaded and [changed] called. Main thread. */
  internal fun bitmap(picture: ArticlePicture, target: Int): Bitmap? {
    bitmaps[picture.src]?.let { return it }
    if (loading.add(picture.src)) scope.launch {
      val loaded = withContext(Dispatchers.IO) { loadPicture(picture.file, target) }
      if (loaded != null) { bitmaps[picture.src] = loaded; loading -= picture.src; changed() }
    }
    return null
  }

  /** Let go of pictures beyond the limit, but never of one that is on screen. */
  internal fun trim(onScreen: Set<String>) {
    var held = bitmaps.values.sumOf { it.allocationByteCount.toLong() }
    val all = bitmaps.entries.iterator()
    while (held > limit && all.hasNext()) {
      val (src, bitmap) = all.next()
      if (src !in onScreen) { held -= bitmap.allocationByteCount; all.remove() }
    }
  }
  internal fun held(): Int = bitmaps.size

  /** More pictures were announced or have arrived, also while the article is being read. Room once given stays. */
  fun arrived(more: Map<String, ArticlePicture> = emptyMap()) { pictures = pictures + more; loading.clear(); changed() }
}

/** Decoded no larger than needed for [target] pixels of width; null if the file is missing or no picture. */
internal fun loadPicture(file: File, target: Int): Bitmap? = runCatching {
  if (!file.exists()) return null
  val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
  BitmapFactory.decodeFile(file.path, options)
  if (options.outWidth !in 1..8192 || options.outHeight !in 1..8192) return null
  options.inSampleSize = (options.outWidth / target.coerceAtLeast(1)).coerceAtLeast(1).takeHighestOneBit()
  options.inJustDecodeBounds = false
  BitmapFactory.decodeFile(file.path, options)
}.getOrNull()

/**
 * Keeps the room of a picture in the text and shows its description. The picture itself is painted by
 * [paint] on every frame: a selectable text view records its text once and would never show a picture
 * that is loaded later, and what it has recorded would keep every picture in memory.
 */
internal class PictureSpan(val picture: ArticlePicture, private val name: String, private val frame: PictureFrame, private val indent: Int) : ReplacementSpan() {
  private val margin = (6 * frame.density).roundToInt()

  private var left = 0f

  internal fun column() = (frame.width - indent).coerceAtLeast(1)
  internal fun size(): Pair<Int, Int> {
    val scale = minOf(column().toFloat() / picture.width, frame.density, frame.tallest.toFloat() / picture.height)
    return (picture.width * scale).roundToInt().coerceAtLeast(1) to (picture.height * scale).roundToInt().coerceAtLeast(1)
  }

  /** As wide as the column, so that nothing else shares its line. */
  override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
    if (metrics != null) {
      metrics.ascent = -ceil((size().second + 2 * margin) / frame.spacing.coerceAtLeast(1f)).toInt()
      metrics.top = metrics.ascent
      metrics.descent = 0
      metrics.bottom = 0
    }
    return column()
  }

  override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
    left = x + (column() - size().first) / 2f
    val area = area(top)
    // Room is kept, so that the text does not move when the picture arrives.
    val line = Paint(paint).apply { style = Paint.Style.STROKE; strokeWidth = frame.density; if (!frame.monochrome) alpha = 90 }
    canvas.drawRect(area, line)
    val words = TextPaint(paint).apply { textSize = paint.textSize * .75f; textAlign = Paint.Align.CENTER }
    canvas.drawText(TextUtils.ellipsize(name.trim('[', ']'), words, area.width() * .9f, TextUtils.TruncateAt.END).toString(), area.centerX(), area.centerY(), words)
  }

  private fun area(top: Int): RectF = size().let { (width, height) -> RectF(left, (top + margin).toFloat(), left + width, (top + margin + height).toFloat()) }

  /** The picture over its description, once it is loaded. [top] is the top of its line. */
  fun paint(canvas: Canvas, top: Int) {
    val area = area(top)
    val bitmap = frame.bitmap(picture, area.width().roundToInt()) ?: return
    canvas.drawRect(RectF(area).apply { inset(-frame.density, -frame.density) }, Paint().apply { color = frame.ground })
    canvas.drawBitmap(bitmap, null, area, if (frame.monochrome) grey else plain)
  }

  private companion object {
    val plain = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    val grey = Paint(plain).apply { colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) }
  }
}

/** One picture over the whole screen. Two fingers or a double tap enlarge it. */
@Composable
internal fun PictureViewer(picture: ArticlePicture, name: String, link: String?, monochrome: Boolean, colors: ReaderColors, onOpen: (String) -> Unit, onDismiss: () -> Unit) {
  var bitmap by remember(picture) { mutableStateOf<Bitmap?>(null) }
  LaunchedEffect(picture) { bitmap = withContext(Dispatchers.IO) { loadPicture(picture.file, 4096) } }
  var scale by remember(picture) { mutableFloatStateOf(1f) }
  var offset by remember(picture) { mutableStateOf(Offset.Zero) }
  val move = rememberTransformableState { zoom, pan, _ ->
    scale = (scale * zoom).coerceIn(1f, 6f)
    offset = if (scale == 1f) Offset.Zero else offset + pan
  }
  Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Surface(Modifier.fillMaxSize(), color = colors.background, contentColor = colors.text) {
      Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp)) {
          TextButton(onClick = onDismiss) { Text("Close picture") }
          Spacer(Modifier.weight(1f))
          if (link != null) TextButton(onClick = { onDismiss(); onOpen(link) }) { Text("Open link") }
        }
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().transformable(move).pointerInput(picture) {
          detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f })
        }, contentAlignment = Alignment.Center) {
          bitmap?.let {
            androidx.compose.foundation.Image(it.asImageBitmap(), contentDescription = name, contentScale = ContentScale.Fit,
              colorFilter = if (monochrome) ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix().apply { setToSaturation(0f) }) else null,
              modifier = Modifier.fillMaxSize().graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y))
          }
        }
        if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth().padding(16.dp), maxLines = 6)
      }
    }
  }
}
