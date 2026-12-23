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
  private suspend fun publish(url: String, event: NostrEvent, key: ByteArray): Boolean {
    assertTrue("an event relays take", event.frame().toByteArray().size <= 65_536)
    if (url in down) return false
    relays.getValue(url) += event
    return true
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

    suspend fun channel() = db.channels().active().single()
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
      link.dispatch(channel, key, channel.relays(), {}, ::publish)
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
    assertNull(b.db.links().sent("scanned", big))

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
    assertEquals(code.text, com.google.zxing.qrcode.QRCodeReader().decode(com.google.zxing.BinaryBitmap(com.google.zxing.common.HybridBinarizer(source))).text)
  }
}
