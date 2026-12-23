package com.reader.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Canvas
import android.text.StaticLayout
import android.text.TextPaint
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.reader.app.capture.PhonePicture
import com.reader.app.core.*
import com.reader.app.data.*
import com.reader.app.nostr.*
import com.reader.app.sync.*
import com.reader.app.ui.screens.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(application = LocalReaderApp::class, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PicturesTest {
  private val relays = listOf("wss://a.example", "wss://b.example")
  private val document = "a".repeat(64)

  private fun photo(width: Int, height: Int): ByteArray {
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    for (y in 0 until height step 8) for (x in 0 until width step 8) for (dy in 0 until 8) for (dx in 0 until 8)
      if (x + dx < width && y + dy < height) bitmap.setPixel(x + dx, y + dy, Color.rgb(x * 255 / width, y * 255 / height, (x xor y) and 255))
    return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
  }

  @Test fun theWordsStayTheSame() {
    val text = "Before ![A cat](https://e.org/cat.png) after\n\n[![](https://e.org/2.png)](https://e.org/big)\n\n- ![In a list](https://e.org/3.png)\n"
    val shown = RenderedText.project(ArticleParser.parseWithSources(text))
    assertEquals("Before [A cat] after\n\n[image]\n\n•  [In a list]\n\n", shown.text)
    assertEquals(listOf("[A cat]", "[image]", "[In a list]"), shown.pictures.map { shown.text.substring(it.start, it.end) })
    assertEquals("https://e.org/cat.png", shown.pictures[0].url)
    assertTrue(ArticleParser.readableText(ArticleParser.parse(text)).startsWith("Before [A cat] after"))
  }

  @Test fun aPictureTakesItsOwnLineOfItsOwnHeight() = runBlocking<Unit> {
    val value = RenderedText.project(ArticleParser.parseWithSources("Before ![A cat](https://e.org/cat.png) after\n\nMore"))
    val picture = ArticlePicture(Reader3.pictureKey("https://e.org/cat.png"), 960, 640, File("/nowhere"))
    val frame = PictureFrame(mapOf(picture.src to picture), this, 3f, 1500).apply { width = 600; spacing = 1.5f }
    val text = nativeArticleText(value, 3f, frame)
    assertEquals(value.text, text.toString())
    val layout = StaticLayout.Builder.obtain(text, 0, text.length, TextPaint().apply { textSize = 40f }, 600).setLineSpacing(0f, 1.5f).build()
    val at = value.pictures.single()
    val line = layout.getLineForOffset(at.start)
    assertEquals(at.start, layout.getLineStart(line))
    assertTrue(layout.getLineEnd(line) <= at.end + 1)
    // 600 wide, 400 high, a margin of 18 above and below, and at most the depth of the space that follows.
    assertTrue(layout.getLineBottom(line) - layout.getLineTop(line) in 436..456)
    layout.draw(Canvas(Bitmap.createBitmap(600, layout.height, Bitmap.Config.ARGB_8888)))
  }

  @Test fun aPackageComesInPiecesFromTwoRelays() = runBlocking<Unit> {
    val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReaderDb::class.java).allowMainThreadQueries().build()
    val root = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "pictures-test").apply { deleteRecursively() }
    try {
      db.channels().upsert(ChannelEntity("chrome", "", "", 1, null, JsonArray(relays.map(::JsonPrimitive)).toString(), state = "active"))
      val first = ByteArray(70_000) { (it * 31).toByte() }; val second = ByteArray(30_000) { (it * 17).toByte() }
      val (cipher, blob) = BlossomBlob.encrypt(first + second, Reader3.PICTURES_MIME)
      val key = Secp256k1.randomPrivateKey(); val author = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
      val now = System.currentTimeMillis() / 1000
      val pack = "b".repeat(32)
      val events = cipher.toList().chunked(Reader3.SLICE_BYTES).mapIndexed { i, slice ->
        NostrCodec.signEvent(author, now, Reader3.PICTURE_KIND, listOf(listOf("d", "$pack:$i")), Base64.getEncoder().encodeToString(slice.toByteArray()), key) }
      val message = buildJsonObject {
        put("protocol", "reader/3"); put("type", "pictures"); put("documentId", document); put("packId", pack); put("author", author)
        put("relays", JsonArray(relays.map(::JsonPrimitive))); put("slices", events.size)
        put("blob", buildJsonObject { put("protocol", BlossomBlob.PROTOCOL); put("sha256", blob.sha256); put("keyHex", blob.keyHex); put("nonceHex", blob.nonceHex)
          put("mime", blob.mime); put("ciphertextBytes", blob.ciphertextBytes); put("plaintextBytes", blob.plaintextBytes) })
        put("items", buildJsonArray {
          add(buildJsonObject { put("src", "1".repeat(32)); put("mime", "image/avif"); put("width", 960); put("height", 640); put("offset", 0); put("bytes", first.size) })
          add(buildJsonObject { put("src", "2".repeat(32)); put("mime", "image/webp"); put("width", 300); put("height", 200); put("offset", first.size); put("bytes", second.size) })
        })
        put("createdAt", now); put("expiresAt", now + 86_400)
      }
      val link = DeviceLink(db, LibrarySync(db, "00000000000000aa"), "00000000000000aa", "Phone", "1", setOf("pictures-1"))
      link.receive("chrome", message)
      assertEquals(listOf(false, false), db.pictures().of(document).map { it.stored })
      // The first relay has lost one piece and forged another; the second has everything.
      var asked = 0
      val store = PictureStore(db, root, { relay, _, names, _ ->
        asked++
        if (relay == relays[0]) listOf(events[0], events[1].copy(content = events[0].content)) else events.filter { it.tags[0][1] in names }
      })
      store.fetchDue()
      assertEquals(2, asked)
      assertArrayEquals(first, store.file(document, "1".repeat(32)).readBytes())
      assertArrayEquals(second, store.file(document, "2".repeat(32)).readBytes())
      assertTrue(db.pictures().of(document).all { it.stored })
      assertTrue(db.pictures().duePacks(Long.MAX_VALUE / 2000).isEmpty())
      store.drop(document)
      assertFalse(File(root, document).exists())
      // Relays of someone else are never asked.
      try { link.receive("chrome", JsonObject(message + ("relays" to buildJsonArray { add("wss://stranger.example") }))); fail() } catch (_: IllegalArgumentException) { }
    } finally { db.close(); root.deleteRecursively() }
  }

  @Test fun photosOfASavedPageBecomeSmall() {
    val original = photo(2400, 1600)
    val small = PhonePicture.compress(original)!!
    assertEquals(960 to 640, small.width to small.height)
    assertTrue("${small.data.size} of ${original.size}", small.data.size * 4 < original.size)
    assertNull(PhonePicture.compress(photo(40, 40)))
    assertNull(PhonePicture.compress("<html>".toByteArray()))
  }

  @Test fun aSavedPageNamesItsPictures() {
    val html = """<p>Text</p><figure><img src="data:image/gif;base64,AAAA" data-src="/a (1).jpg" alt=""><figcaption>Caption</figcaption></figure>
      <p><img alt="Chart" src="s.png" srcset="s.png 320w, m.png 1000w, https://cdn.example.org/l,x.png 2000w"> <img src="/pixel.gif"> <img alt="Old" src="http://plain.example.org/x.png"></p>"""
    val text = HtmlMarkdown.convert(html, "https://example.org/post/")
    assertTrue(text, "![](<https://example.org/a%20(1).jpg>)" in text)
    assertTrue(text, "![Chart](https://example.org/post/m.png)" in text)
    assertFalse(text, "pixel" in text)
    assertTrue(text, "[Old]" in text && "plain.example" !in text)
  }
}
