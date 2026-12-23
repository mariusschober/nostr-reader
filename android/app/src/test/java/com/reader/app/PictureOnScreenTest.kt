package com.reader.app

import android.app.Activity
import android.graphics.*
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.reader.app.core.ArticleParser
import com.reader.app.core.RenderedText
import com.reader.app.cursor.SemanticCursor
import com.reader.app.nostr.Reader3
import com.reader.app.prefs.ReaderSettings
import com.reader.app.ui.screens.*
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.io.File
import java.io.FileOutputStream

/**
 * Draws the article the way a phone does, into a display list. A selectable text view keeps the text
 * it has drawn there, which a drawing in software does not show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = LocalReaderApp::class, sdk = [34], qualifiers = "w400dp-h800dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class PictureOnScreenTest {
  private val scope = CoroutineScope(Dispatchers.Main + Job())
  private val width = 800
  private val height = 1400
  private lateinit var frame: PictureFrame
  private lateinit var view: NativeArticleView
  private lateinit var body: TextView

  @After fun stop() = scope.cancel()

  private fun show(text: String, pictures: Map<String, Bitmap>, later: Boolean = false): Map<String, ArticlePicture> {
    val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    val files = pictures.entries.associate { (url, bitmap) ->
      val key = Reader3.pictureKey(url)
      val file = File(activity.cacheDir, "$key.png").also { FileOutputStream(it).use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) } }
      key to ArticlePicture(key, bitmap.width, bitmap.height, file)
    }
    val value = RenderedText.project(ArticleParser.parseWithSources(text))
    frame = PictureFrame(if (later) emptyMap() else files, scope, 2f, 1200)
    view = NativeArticleView(activity)
    activity.setContentView(view, ViewGroup.LayoutParams(-1, -1))
    view.pictures = frame
    view.display("d", value, nativeArticleText(value, 2f, frame), ReaderSettings(), Color.BLACK, Color.WHITE, 10, SemanticCursor.start("d"))
    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
    view.layout(0, 0, width, height)
    body = (0 until view.childCount).map(view::getChildAt).first { it is TextView && it.text.isNotEmpty() } as TextView
    // Robolectric draws in software. The text view only asks whether the window has a renderer.
    val info = View::class.java.getDeclaredField("mAttachInfo").apply { isAccessible = true }.get(body)!!
    val field = info.javaClass.getDeclaredField("mThreadedRenderer").apply { isAccessible = true }
    if (field.get(info) == null) {
      val made = Class.forName("android.view.ThreadedRenderer").declaredConstructors.first().apply { isAccessible = true }
      field.set(info, made.newInstance(*made.parameterTypes.map { when (it) { android.content.Context::class.java -> activity; Boolean::class.javaPrimitiveType -> false; else -> "t" } }.toTypedArray()))
    }
    return files
  }

  private fun drawn(): Bitmap {
    val node = RenderNode("page").apply { setPosition(0, 0, this@PictureOnScreenTest.width, this@PictureOnScreenTest.height) }
    val canvas = node.beginRecording(width, height)
    canvas.translate(0f, -body.scrollY.toFloat())
    body.draw(canvas)
    node.endRecording()
    val reader = android.media.ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1)
    val renderer = HardwareRenderer().apply { setSurface(reader.surface); setContentRoot(node); isOpaque = false }
    renderer.createRenderRequest().setWaitForPresent(true).syncAndDraw()
    return reader.acquireNextImage().use { image ->
      val plane = image.planes.first()
      Bitmap.createBitmap(plane.rowStride / 4, height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(plane.buffer) }
    }
  }
  private fun count(color: Int): Int = drawn().let { shot -> (0 until height step 4).sumOf { y -> (0 until width step 4).count { x -> shot.getPixel(x, y) == color } } }
  private fun load() = repeat(20) { Thread.sleep(20); shadowOf(Looper.getMainLooper()).idle() }
  private fun plain(color: Int, w: Int = 400, h: Int = 300) = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

  @Test fun aPictureAppearsOnceItIsLoaded() {
    show("Before\n\n![A cat](https://e.org/cat.png)\n\nAfter the picture.", mapOf("https://e.org/cat.png" to plain(Color.RED)))
    assertEquals(0, count(Color.RED))
    load()
    assertTrue("the picture is on screen", count(Color.RED) > 5_000)
  }

  /** Chrome sends the text first. The article is open when the pictures are announced and come. */
  @Test fun aPictureThatComesWhileTheArticleIsOpenIsShownInTheText() {
    val files = show("Before\n\n![](https://e.org/cat.png)\n\nAfter the picture.", mapOf("https://e.org/cat.png" to plain(Color.RED)), later = true)
    load()
    assertEquals(0, count(Color.RED))
    frame.arrived(files)
    load(); again(); drawn(); load()
    assertTrue("the picture is on screen", count(Color.RED) > 5_000)
  }

  @Test fun aPictureThatComesLateDoesNotMoveThePassageOrTheSelection() {
    val text = "![](https://e.org/cat.png)\n\n" + (1..80).joinToString("\n\n") { "Paragraph number $it of the text." }
    val files = show(text, mapOf("https://e.org/cat.png" to plain(Color.RED)), later = true)
    load()
    val at = body.text.indexOf("Paragraph number 40 ")
    fun place() = body.layout.getLineTop(body.layout.getLineForOffset(at)) - body.scrollY
    body.scrollTo(0, body.layout.getLineTop(body.layout.getLineForOffset(at)) - 100)
    android.text.Selection.setSelection(body.text as android.text.Spannable, at, at + 9)
    val before = place(); val height = body.layout.height
    frame.arrived(files)
    load(); again()
    assertTrue("room was made", body.layout.height > height + 300)
    assertEquals(before, place())
    assertEquals(at to at + 9, body.selectionStart to body.selectionEnd)
  }
  private fun again() {
    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
    view.layout(0, 0, width, height)
    body.viewTreeObserver.dispatchOnPreDraw()
  }

  @Test fun aSlowSwipeOverTextThatCannotMoveSelectsNothing() {
    show("One short paragraph that fits on the screen.", emptyMap()); load(); drawn()
    fun send(action: Int, y: Float, at: Long) = MotionEvent.obtain(0, at, action, 60f, y, 0).let { view.dispatchTouchEvent(it); it.recycle() }
    val y = body.totalPaddingTop + 10f
    fun hold(move: Float): Boolean {
      send(MotionEvent.ACTION_DOWN, y, 0)
      if (move > 0) send(MotionEvent.ACTION_MOVE, y + move, 50)
      shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
      return (body.selectionStart != body.selectionEnd).also { send(MotionEvent.ACTION_CANCEL, y + move, 2_000) }
    }
    assertFalse(hold(200f))
    assertTrue("holding still selects a word", hold(0f))
  }

  private val long = (1..60).joinToString("\n\n") { "Paragraph number $it of a text that is long enough to go over more than one line on the screen of a phone." }
  private fun tap(x: Float, time: Long) = tapAt(x, height / 2f, time)
  private fun tapAt(x: Float, y: Float, time: Long) {
    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(time, time + 10, action, x, y, 0).let { view.dispatchTouchEvent(it); it.recycle() }
    shadowOf(Looper.getMainLooper()).idle()
  }

  @Test fun noLineIsCutInTwoByATurnedPage() {
    show(long, emptyMap()); load(); drawn()
    // What the text view leaves free around its text when it is scrolled.
    fun whole(): List<Int> = (0 until body.layout.lineCount).filter {
      body.layout.getLineTop(it) >= body.scrollY && body.layout.getLineBottom(it) <= body.scrollY + body.height - body.totalPaddingTop - body.totalPaddingBottom
    }
    repeat(4) {
      val before = whole()
      view.turnPage(true)
      assertEquals(before.last(), whole().first())
    }
    repeat(3) {
      val before = whole()
      view.turnPage(false)
      assertTrue(whole().last() in before.first()..before.first() + 1)
    }
  }

  @Test fun aTapInTheMarginTurnsThePage() {
    show(long, emptyMap()); load(); drawn()
    view.edgeTaps = true
    assertTrue(body.left > 5)
    tap(width - 2f, 2_000)
    val turned = body.scrollY
    assertTrue(turned > 0)
    tap(2f, 6_000)
    assertEquals(0, body.scrollY)
    assertEquals(body.selectionStart, body.selectionEnd)
  }

  @Test fun aTapInTheMarginOpensNoLink() {
    show((1..60).joinToString("\n\n") { "[A link that is long enough to go over more than one line on the screen of a phone $it](https://e.org/$it)." }, emptyMap()); load(); drawn()
    val started = shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
    var taps = 0
    view.onTap = { taps++ }
    for (step in 0 until 5) tap(width - 2f, 2_000L * (step + 1))
    assertEquals(5, taps)
    assertNull(started.nextStartedActivity)
  }

  @Test fun aTapBehindTheEndOfALineOpensNoLink() {
    show("[Short link](https://e.org/a)\n\nMore text.", emptyMap()); load(); drawn()
    val started = shadowOf(androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>())
    var taps = 0
    view.onTap = { taps++ }
    val y = body.totalPaddingTop + body.layout.getLineBottom(0) / 2f
    tapAt(body.left + body.layout.getLineRight(0) + 60, y, 2_000)
    assertEquals(1, taps)
    assertNull(started.nextStartedActivity)
    tapAt(body.left + body.layout.getLineRight(0) / 2, y, 6_000)
    assertEquals("the link itself still opens", 1, taps)
  }

  @Test fun theBeginningStaysTheBeginningWhenItsHeaderComesBack() {
    show(long, emptyMap()); load(); drawn()
    view.retainPassageOnLayout()
    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height - 300, View.MeasureSpec.EXACTLY))
    view.layout(0, 0, width, height - 300)
    assertEquals(0, body.scrollY)
  }

  @Test fun aTurnedPageLeavesTheSelectionBehind() {
    show(long, emptyMap()); load(); drawn()
    android.text.Selection.setSelection(body.text as android.text.Spannable, 0, 9)
    view.turnPage(true)
    assertTrue(body.scrollY > 0)
    assertEquals(body.selectionStart, body.selectionEnd)
  }

  @Test fun closingAPictureLeavesThePageWhereItWas() {
    val words = (1..30).joinToString("\n\n") { "Paragraph number $it of the text." }
    show("$words\n\n![A cat](https://e.org/cat.png)\n\n$words", mapOf("https://e.org/cat.png" to plain(Color.RED, 700, 900)))
    load(); drawn()
    val line = body.layout.getLineForOffset(body.text.indexOf("[A cat]"))
    // The picture is cut off by the lower edge.
    val at = body.layout.getLineTop(line) - height + 300
    body.scrollTo(0, at)
    var opened = 0
    view.onPicture = { opened++ }
    tapAt(width / 2f, height - 100f, 2_000)
    assertEquals(1, opened)
    view.dispatchWindowFocusChanged(false)
    body.clearFocus(); body.requestFocus()
    view.dispatchWindowFocusChanged(true)
    shadowOf(Looper.getMainLooper()).idle()
    body.viewTreeObserver.dispatchOnPreDraw(); load()
    assertEquals(at, body.scrollY)
  }

  @Test fun theTextForgetsWhereItWasTappedWhenAPictureOpensOverIt() {
    show((1..80).joinToString("\n\n") { "Paragraph number $it of the text." }, emptyMap()); load()
    android.text.Selection.setSelection(body.text as android.text.Spannable, 5)
    view.dispatchWindowFocusChanged(false)
    assertEquals(-1, body.selectionStart)
  }

  @Test fun bothHalvesOfAPictureTakeATap() {
    show("Before\n\n![A cat](https://e.org/cat.png)\n\nAfter the picture.", mapOf("https://e.org/cat.png" to plain(Color.RED)))
    load(); count(Color.RED)
    var opened = 0; var taps = 0
    view.onPicture = { opened++ }; view.onTap = { taps++ }
    val start = body.text.indexOf("[A cat]")
    val line = body.layout.getLineForOffset(start)
    val y = (body.layout.getLineTop(line) + body.layout.getLineBottom(line)) / 2f + body.totalPaddingTop
    // Far enough apart not to be a double tap.
    var time = 0L
    fun tap(x: Float, y: Float) {
      time += 2_000
      for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) MotionEvent.obtain(time, time + 10, action, x, y, 0).let { body.dispatchTouchEvent(it); it.recycle() }
      shadowOf(Looper.getMainLooper()).idle()
    }
    for (part in listOf(.2f, .45f, .55f, .8f)) tap(body.width * part, y)
    assertEquals(4, opened)
    assertEquals(0, taps)
    tap(body.width * .5f, body.totalPaddingTop + 5f)
    assertEquals(4 to 1, opened to taps)
  }

  @Test fun manyPicturesDoNotStayInMemory() {
    val urls = (1..40).map { "https://e.org/$it.png" }
    val large = plain(Color.RED, 760, 1100)
    show(urls.joinToString("\n\n") { "![P]($it)" }, urls.associateWith { large })
    val limit = (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(64L * 1024 * 1024) / (760 * 1100 * 4)
    for (url in urls.indices) {
      val at = Regex("\\[P]").findAll(body.text).elementAt(url).range.first
      body.scrollTo(0, body.layout.getLineTop(body.layout.getLineForOffset(at)))
      drawn(); load()
      assertTrue("picture ${url + 1}", count(Color.RED) > 5_000)
    }
    assertTrue("${frame.held()} held, $limit allowed", frame.held() <= limit + 2)
  }
}
