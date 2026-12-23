package com.reader.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.reader.app.core.ReaderCore
import com.reader.app.core.ReaderGzip
import com.reader.app.data.*
import com.reader.app.nostr.*
import com.reader.app.security.KeystoreWrap
import com.reader.app.sync.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(application = LocalReaderApp::class, sdk = [34])
class TwoPhonesTest {
  private val context = ApplicationProvider.getApplicationContext<LocalReaderApp>()
  private val open = mutableListOf<Phone>()
  /** What the relays hold, by address. */
  private val relays = READER_DEFAULT_RELAYS.associateWith { Collections.synchronizedList(mutableListOf<NostrEvent>()) }
  private val down = mutableSetOf<String>()
  private var refuses: (NostrEvent) -> Boolean = { false }
  private suspend fun publish(url: String, event: NostrEvent, key: ByteArray): Boolean = handOver(url, event, key) == Handover.ACCEPTED
  private suspend fun handOver(url: String, event: NostrEvent, key: ByteArray): Handover {
    assertTrue("an event relays take", event.frame().toByteArray().size <= 65_536)
    if (url in down) return Handover.FAILED
    if (refuses(event)) return Handover.REFUSED
    relays.getValue(url) += event
    return Handover.ACCEPTED
  }
  private fun held(pubkey: String): List<NostrEvent> = relays.values.flatten().distinctBy { it.id }.filter { it.kind == WRAP_KIND && listOf("p", pubkey) in it.tags }

  private inner class Phone(val name: String, device: String) {
    val db = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).allowMainThreadQueries().build()
    val sealed = HashMap<String, ByteArray>()
    val keys = object : KeystoreWrap(context) {
      override fun sealChannelKey(channelId: String, seckey: ByteArray) { sealed[channelId] = seckey }
      override fun openChannelKey(channelId: String): ByteArray? = sealed[channelId]
      override fun deleteChannelKey(channelId: String) { sealed.remove(channelId) }
    }
    val folder = File(context.cacheDir, "pictures-$name-${System.nanoTime()}")
    val pictures = PictureStore(db, folder, { relay, author, names, _ ->
      relays.getValue(relay).filter { event -> event.pubkey == author && event.tags.any { it[0] == "d" && it[1] in names } } })
    var unmetered = true
    val sync = LibrarySync(db, device)
    val link = DeviceLink(db, sync, device, name, "1", setOf("pictures-1", "avif", "state-1", "articles-1"),
      articles = ArticleSender(db, unmetered = { unmetered }, picture = pictures::file))
    val manager = TransferManager(db, link = link)
    val invite = PhoneInvite(context, db, keys, { url, recipient, _, _ -> held(recipient).filter { it in relays.getValue(url) } }, ::publish)
    init { open += this }

    suspend fun channel() = db.channels().active().single { it.channelId != "chrome" }
    suspend fun save(text: String, list: String = "inbox", at: Long = System.currentTimeMillis()): String {
      val id = ReaderCore.documentId(ReaderCore.canonicalize(text))
      db.insertDocument(DocumentEntity(id, "Title of $name", "url", "Site", "https://example.org/a", "Someone", 1_700_000_000_000, at, "en",
        ReaderCore.canonicalize(text), 200, 2, "unread", list, null, 0, 0f, 0, at, at))
      return id
    }
    /** Send, receive, and send receipts. */
    suspend fun turn() {
      val channel = channel()
      val key = sealed.getValue(channel.channelId)
      for (event in held(channel.receiverPubkey).shuffled(Random(5))) manager.ingestForSync(event, channel.channelId, channel.trustedSenderPubkey, key)
      for (intent in db.ackIntents().due(channel.channelId, System.currentTimeMillis() / 1000, System.currentTimeMillis(), 100)) {
        publish(READER_DEFAULT_RELAYS[0], manager.buildAck(intent, key), key)
        db.ackIntents().update(intent.copy(completedAt = 1))
      }
      link.dispatch(channel, key, channel.relays(), {}, ::handOver)
    }
  }

  @After fun close() = open.forEach { it.db.close(); it.folder.deleteRecursively() }

  /** What the scanning phone does for Chrome's codes, step by step as in PairingCoordinator. */
  private suspend fun connect(shows: Phone, scans: Phone) {
    val code = shows.invite.create()
    assertNull(shows.invite.answer(code))
    val now = System.currentTimeMillis() / 1000
    val request = PairingProtocol.validateRequest(code.text, now)
    assertTrue(request.fromPhone)
    val key = Secp256k1.randomPrivateKey()
    val pubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(key))
    // Someone who did not see the code cannot answer it.
    val guess = JsonObject(PairingProtocol.buildPairResponse(request, pubkey, "1.0", now) + ("nonce" to JsonPrimitive("0".repeat(64))))
    publish(READER_DEFAULT_RELAYS[1], NostrCodec.sealAndWrap(key, request.pairingPubkey, guess.toString(), expireSecs = 600).second, key)
    assertNull(shows.invite.answer(code))
    for (url in READER_DEFAULT_RELAYS.take(2)) publish(url, NostrCodec.sealAndWrap(key, request.pairingPubkey,
      PairingProtocol.buildPairResponse(request, pubkey, "1.0", now).toString(), expireSecs = 600).second, key)
    val channelId = shows.invite.answer(code)!!
    assertFalse("not before the other one is ready", shows.invite.confirm(channelId))
    assertTrue(shows.db.channels().active().isEmpty())
    val ack = held(pubkey).firstNotNullOf { event ->
      runCatching { NostrCodec.unwrapAndVerifyEnvelope(event, key, request.chromeDevicePubkey, setOf(PAIRING_PROTOCOL)) }.getOrNull()
    }
    PairingProtocol.validatePairAck(Json.parseToJsonElement(ack.payloadJson).jsonObject, request, pubkey, ack.senderPubkey, now)
    publish(READER_DEFAULT_RELAYS[2], NostrCodec.sealAndWrap(key, request.chromeDevicePubkey,
      PairingProtocol.buildPairComplete(request, pubkey, now).toString(), expireSecs = 600).second, key)
    assertFalse("an interrupted screen is finished later", shows.invite.processDue())
    scans.sealed["scanned"] = key
    scans.db.channels().upsert(ChannelEntity("scanned", pubkey, request.chromeDevicePubkey, System.currentTimeMillis(), null,
      JsonArray(request.relays.map(::JsonPrimitive)).toString(), state = "active"))
    scans.db.links().putPeer(PeerEntity("scanned", kind = "android"))
    assertEquals(pubkey, shows.channel().trustedSenderPubkey)
  }

  private fun longText(seed: Int, words: Int = 30_000) = Random(seed).let { r -> (1..words).joinToString(" ") { "w${r.nextInt(1_000_000)}" + if (it % 80 == 0) "\n\n" else "" } }

  @Test fun articlesTravelBetweenTwoPhones() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    val old = a.save("An old article, read long ago.", "archived", System.currentTimeMillis() - 200L * 86_400_000)
    a.db.documents().setProgress(old, "b1", 4, 0.5f, System.currentTimeMillis() - 199L * 86_400_000)
    a.db.labels().assignNorm(old, "Physik", System.currentTimeMillis())
    connect(a, b)
    down += READER_DEFAULT_RELAYS[0]
    Thread.sleep(5)
    val big = a.save(longText(1))
    repeat(4) { a.turn(); b.turn() }
    // The new one is there, the old one was not asked for.
    assertEquals(a.db.documents().byId(big)!!.canonicalMarkdown, b.db.documents().byId(big)!!.canonicalMarkdown)
    assertEquals("Title of a", b.db.documents().metadataById(big)!!.title)
    assertFalse(b.db.documents().exists(old))
    down.clear()
    b.turn(); b.db.ackIntents().due("scanned", System.currentTimeMillis() / 1000, Long.MAX_VALUE, 100)
    // The receipt could only go to the relay that was down.
    assertEquals("sent", a.db.links().sent(a.channel().channelId, big)!!.state)
    b.db.ackIntents().byTransfer("scanned", a.db.links().sent(a.channel().channelId, big)!!.transferId!!)!!.let {
      publish(READER_DEFAULT_RELAYS[0], b.manager.buildAck(it, b.sealed.getValue("scanned")), b.sealed.getValue("scanned")) }
    a.turn()
    assertEquals("received", a.db.links().sent(a.channel().channelId, big)!!.state)
    // It does not come back to where it came from.
    b.turn()
    assertNull(b.db.links().sent("scanned", big)?.transferId)

    a.unmetered = false
    a.db.links().offerLibrary(a.channel().channelId)
    a.turn(); b.turn()
    assertFalse("the library waits for Wi-Fi", b.db.documents().exists(old))
    a.unmetered = true
    repeat(3) { a.turn(); b.turn() }
    val there = b.db.documents().metadataById(old)!!
    assertEquals("archived", there.list)
    assertEquals(0.5f, there.progressFraction)
    assertEquals(a.db.documents().metadataById(old)!!.createdAt, there.createdAt)
    assertEquals(1, b.db.links().labels().size)
    assertEquals("archived", a.db.documents().metadataById(old)!!.list)
    assertEquals("inbox", a.db.documents().metadataById(big)!!.list)
    assertEquals(0, a.db.links().waitingOutgoing(a.channel().channelId))
  }

  @Test fun picturesGoAlong() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    Thread.sleep(5)
    val id = a.save("Text ![One](https://example.org/1.jpg) and ![Two](https://example.org/2.jpg)")
    val data = mapOf("1" to Random(1).nextBytes(70_000), "2" to Random(2).nextBytes(400))
    for ((name, bytes) in data) {
      val src = Reader3.pictureKey("https://example.org/$name.jpg")
      a.pictures.keep(id, src, "image/webp", 600, 400, bytes)
      a.db.pictures().put(a.db.pictures().of(id).single { it.src == src }.copy(addedAt = System.currentTimeMillis() - 120_000))
    }
    repeat(3) { a.turn(); b.turn() }
    b.pictures.fetchDue()
    for ((name, bytes) in data) assertArrayEquals(bytes, b.pictures.file(id, Reader3.pictureKey("https://example.org/$name.jpg")).readBytes())
    assertTrue(b.db.pictures().of(id).all { it.stored && it.width == 600 })
    // Once is enough.
    val before = relays.values.sumOf { it.size }
    a.turn()
    assertEquals(before, relays.values.sumOf { it.size })
  }

  @Test fun theSamePhoneConnectedAgainReplacesItself() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    repeat(2) { a.turn(); b.turn() }
    val first = a.channel().channelId
    a.db.channels().upsert(a.channel().copy(channelId = "again", createdAt = System.currentTimeMillis() + 1))
    a.db.links().putPeer(a.db.links().peer(first)!!.copy(channelId = "again"))
    assertEquals(listOf(first), a.db.links().superseded())
  }

  @Test fun theHandshakeIsTheOneChromeSpeaks() {
    val vector = Json.parseToJsonElement(File("../../shared/test-vectors/pairing-v2.json").takeIf { it.exists() }?.readText()
      ?: File("../shared/test-vectors/pairing-v2.json").readText()).jsonObject
    fun part(name: String) = vector[name]!!.jsonObject
    val times = part("validationNow").mapValues { it.value.jsonPrimitive.long }
    val phone = part("verifiedSenders")["androidChannelPubkey"]!!.jsonPrimitive.content
    val request = PairingProtocol.validateRequest(part("request").toString(), times["request"]!!)
    assertFalse(request.fromPhone)
    assertEquals(phone, PairingProtocol.validatePairResponse(part("response"), request, phone, times["response"]!!))
    val ack = part("ack")
    assertEquals(ack, PairingProtocol.createPairAck(request, phone, ack["acceptedRelays"]!!.jsonArray.map { it.jsonPrimitive.content }, ack["createdAt"]!!.jsonPrimitive.long))
    PairingProtocol.validatePairComplete(part("complete"), request, phone, phone, times["complete"]!!)
    val stranger = part("verifiedSenders")["chromeDevicePubkey"]!!.jsonPrimitive.content
    assertThrows(IllegalArgumentException::class.java) { PairingProtocol.validatePairResponse(part("response"), request, stranger, times["response"]!!) }
    assertThrows(IllegalArgumentException::class.java) { PairingProtocol.validatePairComplete(part("complete"), request, phone, stranger, times["complete"]!!) }
  }

  @Test fun whatIsPackedHereCanBeReadBack() {
    for (text in listOf("a", "Grüße 👩🏽‍💻\n", longText(3))) {
      val bytes = text.toByteArray()
      assertArrayEquals(bytes, ReaderGzip.decode(ReaderGzip.encode(bytes)))
    }
  }

  @Test fun theCodeCanBeScanned() = runBlocking<Unit> {
    val code = Phone("a", "00000000000000aa").invite.create()
    val bitmap = com.reader.app.ui.screens.qrBitmap(code.text)
    val scale = 4
    val pixels = IntArray(bitmap.width * scale * bitmap.height * scale) { bitmap.getPixel(it % (bitmap.width * scale) / scale, it / (bitmap.width * scale) / scale) }
    val source = com.google.zxing.RGBLuminanceSource(bitmap.width * scale, bitmap.height * scale, pixels)
    assertEquals(code.text, com.google.zxing.qrcode.QRCodeReader().decode(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source)),
      // A drawn code is too even for the search a camera picture needs.
      mapOf(com.google.zxing.DecodeHintType.PURE_BARCODE to true)).text)
  }

  /** What Chrome sends for one article: to each phone its own messages, saved at [savedAt] (seconds). */
  private suspend fun fromChrome(phone: Phone, text: String, savedAt: Long) {
    val chrome = "chrome"
    val phoneKey = phone.sealed.getOrPut(chrome) { Secp256k1.randomPrivateKey() }
    val chromeKey = Secp256k1.randomPrivateKey()
    val phonePub = Secp256k1.bytesToHex(Secp256k1.getPublicKey(phoneKey)); val chromePub = Secp256k1.bytesToHex(Secp256k1.getPublicKey(chromeKey))
    val canonical = ReaderCore.canonicalize(text).toByteArray(); val packed = ReaderGzip.encode(canonical)
    val id = ReaderCore.documentId(ReaderCore.canonicalize(text)); val hash = ReaderCore.sha256Hex(packed)
    val transfer = "%032x".format(Random.nextLong(1, Long.MAX_VALUE)); val expires = savedAt + 7 * 86400
    val manifestId = ReaderCore.sha256Hex(buildJsonArray { add("reader/2"); add(transfer); add(id); add(hash); add(packed.size); add(1); add(chromePub); add(phonePub); add(expires) }.toString().toByteArray())
    val messages = listOf(buildJsonObject {
      put("protocol", "reader/2"); put("type", "manifest"); put("transferId", transfer); put("manifestId", manifestId); put("documentId", id); put("title", "From Chrome")
      put("sourceType", "web"); put("capturedAt", savedAt); put("mime", "text/markdown"); put("compression", "gzip"); put("wordCount", 3)
      put("uncompressedBytes", canonical.size); put("compressedBytes", packed.size); put("compressedSha256", hash); put("documentSha256", id); put("chunkCount", 1)
      put("senderDevicePubkey", chromePub); put("recipientChannelPubkey", phonePub); put("expiresAt", expires)
    }, buildJsonObject {
      put("protocol", "reader/2"); put("type", "chunk"); put("transferId", transfer); put("manifestId", manifestId); put("documentId", id); put("compressedSha256", hash)
      put("index", 0); put("count", 1); put("dataBase64", java.util.Base64.getEncoder().encodeToString(packed)); put("expiresAt", expires)
    })
    for (message in messages) phone.manager.ingestForSync(NostrCodec.sealAndWrap(chromeKey, phonePub, message.toString()).second, chrome, chromePub, phoneKey)
    assertNotNull(phone.db.transferOutcomes().byTransfer(chrome, transfer))
  }
  private fun idOf(text: String) = ReaderCore.documentId(ReaderCore.canonicalize(text))
  private suspend fun Phone.place(id: String) = db.documents().metadataById(id)?.list

  @Test fun aLargeLibraryArrivesInAnyOrder() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    val old = System.currentTimeMillis() - 40L * 86_400_000
    repeat(90) { a.save("Article $it " + longText(it, 300), at = old + it) }
    a.db.links().offerLibrary(a.channel().channelId)
    a.turn(); b.turn(); a.turn()
    // b does nothing for a while: only so many are on their way, and one saved now still goes at once.
    repeat(5) { a.turn() }
    assertEquals(ArticleSender.MAX_UNDER_WAY, a.db.links().underWay(a.channel().channelId, 0))
    val fresh = a.save("Saved today")
    a.turn(); b.turn()
    assertTrue(b.db.documents().exists(fresh))
    repeat(5) { a.turn(); b.turn() }
    assertEquals(91, b.db.links().articles().size)
  }

  @Test fun aFullStoreLetsTheRestThrough() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    Thread.sleep(5)
    b.turn(); a.turn()
    val ids = (1..6).map { a.save("Article $it") }
    a.turn()
    val small = TransferManager(b.db, StagingLimits(transfers = 2), b.link)
    val key = b.sealed.getValue("scanned")
    val events = held(b.channel().receiverPubkey).sortedWith(compareByDescending<NostrEvent> { it.createdAt }.thenBy { it.id })
    var coverage: HistoryCoverage? = null
    suspend fun scan() = scanHistory(HistoryCoverage.plan(coverage, System.currentTimeMillis() / 1000), createdAt = NostrEvent::createdAt,
      query = { w -> events.filter { it.createdAt in w.since..w.until }.take(w.limit) },
      consume = { small.ingestForSync(it, "scanned", b.channel().trustedSenderPubkey, key) }, checkpoint = { coverage = it })
    scan()
    assertTrue(coverage!!.pending.isEmpty())
    repeat(6) { scan() }
    assertEquals(ids.toSet(), b.db.links().articles().map { it.documentId }.toSet())
    assertNull(coverage!!.skippedSince)
  }

  @Test fun whatWasPutAwayStaysAwayWhenTheArticleComesLate() = runBlocking<Unit> {
    for (heardFirst in listOf(false, true)) for (deleted in listOf(false, true)) {
      relays.values.forEach { it.clear() }
      val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
      connect(a, b)
      a.db.links().putPeer(a.db.links().peer(a.channel().channelId)!!.copy(kind = "android"))
      val now = System.currentTimeMillis()
      val text = "From Chrome, $heardFirst $deleted"; val id = idOf(text)
      fromChrome(a, text, now / 1000 - 7200)
      a.sync.collect()
      if (deleted) a.db.documents().deleteById(id) else a.db.documents().setList(id, "archived", now + 1)
      if (heardFirst) repeat(2) { a.turn(); b.turn() }
      // b was off. Chrome's message has waited for it.
      fromChrome(b, text, now / 1000 - 7200)
      b.db.openHelper.writableDatabase.execSQL("UPDATE documents SET createdAt = createdAt - 600000")
      repeat(3) { b.turn(); a.turn() }
      val case = "heard first $heardFirst, deleted $deleted"
      assertEquals(case, if (deleted) null else "archived", a.place(id))
      assertEquals(case, "archived", b.place(id))
      // Saved once more, it is wanted again.
      fromChrome(b, text, now / 1000 + 5)
      fromChrome(a, text, now / 1000 + 5)
      repeat(3) { b.turn(); a.turn() }
      assertEquals(case, "inbox" to "inbox", a.place(id) to b.place(id))
      a.db.close(); b.db.close(); open.clear()
    }
  }

  @Test fun anotherPhoneDoesNotBringBackWhatWasDeleted() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    val id = a.save("Read and done with")
    a.sync.collect()
    a.db.documents().deleteById(id)
    a.sync.collect()
    // b has not heard of it and passes on its own copy.
    b.save("Read and done with"); Thread.sleep(5)
    b.turn(); a.turn(); b.turn(); a.turn()
    assertNull(a.place(id))
    // Its reader may.
    Thread.sleep(5)
    a.save("Read and done with")
    repeat(2) { a.turn(); b.turn() }
    assertEquals("inbox", a.place(id))
  }

  @Test fun anArticleBothHaveFromChromeIsNotSentBetweenThem() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    connect(a, b)
    a.turn(); b.turn(); a.turn(); Thread.sleep(5)
    val text = "One article for both"; val saved = System.currentTimeMillis() / 1000
    fromChrome(a, text, saved); a.turn()
    assertNull("not at once", a.db.links().sent(a.channel().channelId, idOf(text)))
    b.turn()
    fromChrome(b, text, saved)
    repeat(2) { b.turn(); a.turn() }
    for (phone in listOf(a, b)) phone.db.openHelper.writableDatabase.execSQL("UPDATE documents SET createdAt = createdAt - 1")
    // Later, when an article only one of them has would go on.
    for (phone in listOf(a, b)) {
      val channel = phone.db.channels().active().single { it.channelId != "chrome" }
      phone.db.links().offerNew(channel.channelId, 0, Long.MAX_VALUE)
      assertEquals("received", phone.db.links().sent(channel.channelId, idOf(text))!!.state)
    }
    val only = "Only one has this"
    fromChrome(a, only, saved)
    a.db.links().offerNew(a.channel().channelId, 0, Long.MAX_VALUE)
    repeat(2) { a.turn(); b.turn() }
    assertEquals("inbox", b.place(idOf(only)))
  }

  @Test fun longHighlightsAndRefusedMessagesHoldNothingUp() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    val old = System.currentTimeMillis() - 40L * 86_400_000
    val words = "Some \"quoted\" words to read. "
    val marked = a.save("Marked " + words.repeat(900), at = old + 9_000)
    repeat(10) { a.db.highlights().insert(HighlightEntity("highlight-$it", marked, words.repeat(300).take(7_000 + it), "Marked", "https://example.org/a", old, old,
      "b0", it * 10, "b0", it * 10 + 7_000 + it, 2, it * 10, it * 10 + 7_000, "x".repeat(64), "y".repeat(64), "YELLOW")) }
    connect(a, b)
    a.turn(); b.turn()
    a.db.links().offerLibrary(a.channel().channelId)
    repeat(3) { a.turn(); b.turn() }
    assertTrue(b.db.documents().exists(marked))
    assertEquals(10, b.db.highlights().exportPage(100, 0).size)

    // One that every relay refuses.
    refuses = { it.content.length > 20_000 }
    Thread.sleep(5)
    val never = a.save(longText(9, 4_000)); a.turn()
    val channel = a.channel().channelId
    assertEquals("sent", a.db.links().sent(channel, never)!!.state)
    val next = a.save("Saved after it")
    a.turn()
    suspend fun again() { a.db.openHelper.writableDatabase.execSQL("UPDATE outgoing SET nextAttemptAt = 0"); a.turn(); b.turn() }
    again(); again()
    assertTrue("the next one is not held up", b.db.documents().exists(next))
    again()
    assertEquals("refused", a.db.links().sent(channel, never)!!.state)
    assertEquals(0, a.db.links().waitingOutgoing(channel))
  }
}
