package com.reader.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.reader.app.data.*
import com.reader.app.nostr.Reader3
import com.reader.app.sync.DeviceLink
import com.reader.app.sync.LibrarySync
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(application = LocalReaderApp::class, sdk = [34])
class LibrarySyncTest {
  private var now = 1_766_450_000_000L
  private val open = mutableListOf<Phone>()

  /** A phone with a real database; messages are handed over by the test instead of relays. */
  private inner class Phone(val name: String, val id: String, val clockError: Long = 0) {
    val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReaderDb::class.java).allowMainThreadQueries().build()
    var reading: String? = null
    val sync = LibrarySync(db, id, { now + clockError }, { reading })
    val link = DeviceLink(db, sync, id, name, "1", setOf("state-1"), { now + clockError })
    init { open += this }

    suspend fun connect(peer: String) = db.channels().upsert(ChannelEntity(peer, "", "", now, null, "[\"wss://a.example\",\"wss://b.example\"]", state = "active"))
    suspend fun save(document: String, list: String = "inbox") {
      db.insertDocument(DocumentEntity(document, "Title $document".take(20), "web", null, "https://example.org/${document.take(4)}", null, null, now, null,
        "Some text", 2, 2, "unread", list, null, 0, 0f, 0, now + clockError, now + clockError))
      sync.applyWaiting()
    }
    suspend fun place(document: String) = db.documents().metadataById(document)?.list
    suspend fun read(document: String, share: Float) = db.documents().setProgress(document, "b1", (share * 100).toInt(), share, now + clockError)
    suspend fun mark(id: String, document: String, start: Int, color: String = "YELLOW") = db.highlights().insert(HighlightEntity(id, document, "quote", "Title", null,
      now, now + clockError, "b1", start, "b1", start + 5, 2, 0, 9, "", "", color))
    /** Everything waiting for [peer], taken as sent. */
    suspend fun mail(peer: String): List<String> {
      link.prepare(peer)
      return db.links().dueOutgoing(peer, now + clockError, 10_000).map { id -> db.links().outgoing(id)!!.payload.also { db.links().dropOutgoing(id) } }
    }
    suspend fun hear(from: String, message: String) = link.receive(from, Json.parseToJsonElement(message).jsonObject)
    suspend fun view(): Map<String, Any?> = buildMap {
      for (article in db.links().articles()) {
        put("place ${article.documentId.takeLast(4)}", article.list.let { if (it == "deleted") "archived" else it })
        put("read ${article.documentId.takeLast(4)}", listOf(article.progressBlockId, article.progressCharOffset, article.progressFraction))
      }
      for (label in db.links().labels()) put("label ${label.documentId.takeLast(4)} ${label.normalized}", true)
      for (row in db.highlights().exportPage(1000, 0)) put("highlight ${row.id}", listOf(row.quote, row.color, row.startOffset, row.important))
    }
  }

  @After fun close() = open.forEach { it.db.close() }

  private fun doc(n: Int) = "%064x".format(n * 7919L + 1)
  private suspend fun meet(a: Phone, b: Phone) {
    a.connect(b.name); b.connect(a.name)
    repeat(4) { for (m in a.mail(b.name)) b.hear(a.name, m); for (m in b.mail(a.name)) a.hear(b.name, m) }
  }

  @Test fun aChangeReachesTheOtherPhone() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    a.save(doc(1)); b.save(doc(1))
    meet(a, b)
    now += 60_000
    a.db.documents().setList(doc(1), "later", now)
    a.db.labels().assignNorm(doc(1), "Physik", now)
    a.read(doc(1), 0.6f)
    a.mark("highlight-1", doc(1), 3)
    meet(a, b)
    assertEquals(a.view(), b.view())
    assertEquals("later", b.place(doc(1)))
    assertTrue(b.view().containsKey("highlight highlight-1"))
    // And back, including things taken away.
    now += 60_000
    b.db.labels().unassign(doc(1), b.db.labels().idForNormalized("physik")!!)
    b.db.highlights().deleteAtRevision("highlight-1", b.db.highlights().byId("highlight-1")!!.revision)
    meet(a, b)
    assertEquals(a.view(), b.view())
    assertFalse(a.view().keys.any { it.startsWith("label") || it.startsWith("highlight") })
    // Nothing changed, nothing to say.
    assertEquals(emptyList<String>(), a.mail("b") + b.mail("a"))
  }

  @Test fun anArticleBeingReadStaysWhereItIs() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    a.save(doc(1)); b.save(doc(1)); a.read(doc(1), 0.1f)
    meet(a, b)
    now += 60_000
    a.reading = doc(1)
    b.read(doc(1), 0.6f)
    meet(a, b)
    assertEquals(0.1f, a.db.documents().metadataById(doc(1))!!.progressFraction)
    a.reading = null
    a.sync.applyWaiting()
    assertEquals(0.6f, a.db.documents().metadataById(doc(1))!!.progressFraction)
    // Reading on here, after the other phone, is the later change.
    now += 60_000
    a.reading = doc(1); b.read(doc(1), 0.7f); meet(a, b)
    now += 60_000
    a.read(doc(1), 0.2f); a.reading = null
    meet(a, b)
    assertEquals(0.2f, b.db.documents().metadataById(doc(1))!!.progressFraction)
  }

  @Test fun deletingArchivesElsewhereAndSendingAgainBringsBack() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    a.save(doc(1), "archived"); b.save(doc(1))
    a.db.labels().assignNorm(doc(1), "Physik", now)
    meet(a, b)
    now += 60_000
    a.db.documents().deleteById(doc(1))
    a.mark("highlight-1", doc(1), 3)
    meet(a, b)
    assertEquals("archived", b.place(doc(1)))
    assertTrue(b.view().containsKey("label ${doc(1).takeLast(4)} physik"))
    now += 60_000
    a.save(doc(1)); a.sync.sentAgain(doc(1), now)
    meet(a, b)
    assertEquals("inbox", a.place(doc(1)))
    assertEquals("inbox", b.place(doc(1)))
    assertTrue(a.view().containsKey("label ${doc(1).takeLast(4)} physik"))
  }

  @Test fun thePlaceSaidBeforeTheArticleCameIsKept() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    a.save(doc(1)); meet(a, b)
    now += 60_000
    a.db.documents().setList(doc(1), "later", now); a.read(doc(1), 0.5f)
    meet(a, b)
    now += 60_000
    b.save(doc(1))
    assertEquals("later", b.place(doc(1)))
    assertEquals(0.5f, b.db.documents().metadataById(doc(1))!!.progressFraction)
    meet(a, b)
    assertEquals(a.view(), b.view())
  }

  @Test fun aBrowserHearsNoQuotesAndAnOldOneNothingAtAll() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa")
    a.connect("chrome"); a.save(doc(1)); a.mark("highlight-1", doc(1), 3); a.db.labels().assignNorm(doc(1), "Physik", now)
    val first = a.mail("chrome")
    assertEquals(listOf("hello"), first.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content })
    assertEquals(emptyList<String>(), a.mail("chrome"))
    a.hear("chrome", Reader3.helloJson(Reader3.Hello("00000000000000cc", "Chrome", "chrome", "1", setOf("state-1"), now)))
    val said = a.mail("chrome").filter { "\"state\"" in it }.flatMap { Reader3.state(Json.parseToJsonElement(it), now) }
    assertEquals(setOf("article", "place", "marks"), said.map { it.kind }.toSet())
    assertFalse(said.any { "quote" in it.value.toString() || "Physik" in it.value.toString() })
  }

  @Test fun afterALongSilenceEverythingRecentIsSaidAgain() = runBlocking<Unit> {
    val a = Phone("a", "00000000000000aa"); val b = Phone("b", "00000000000000bb")
    a.save(doc(1)); b.save(doc(1)); meet(a, b)
    // Two weeks in which every message to b expires.
    repeat(14) { day -> now += 86_400_000; a.db.documents().setList(doc(1), if (day % 2 == 0) "later" else "priority", now); a.mail("b") }
    meet(a, b)
    assertEquals("priority", b.place(doc(1)))
    assertEquals(a.view(), b.view())
  }

  @Test fun devicesAgreeWhateverHappensToTheMessages() = runBlocking<Unit> {
    for (seed in 1..12) {
      now = 1_766_450_000_000L
      val random = Random(seed)
      val phones = listOf(Phone("a", "00000000000000aa"), Phone("b", "00000000000000bb", 3_600_000), Phone("c", "00000000000000cc", -3_600_000))
      // A line for odd seeds, so that b passes on what a and c say; a triangle for even ones.
      val pairs = if (seed % 2 == 1) listOf(0 to 1, 1 to 2) else listOf(0 to 1, 1 to 2, 0 to 2)
      for ((x, y) in pairs) { phones[x].connect(phones[y].name); phones[y].connect(phones[x].name) }
      for (n in 1..4) for (phone in phones) if (random.nextInt(4) > 0) phone.save(doc(n))
      val air = mutableListOf<Triple<Phone, String, String>>()
      repeat(120) { step ->
        now += random.nextLong(1_000, 1_800_000)
        val phone = phones.random(random)
        val document = doc(random.nextInt(1, 5))
        val here = phone.db.documents().exists(document)
        when (random.nextInt(9)) {
          0 -> if (here) phone.db.documents().setList(document, listOf("inbox", "priority", "later", "archived").random(random), now + phone.clockError)
          1 -> if (here) phone.read(document, random.nextInt(100) / 100f)
          2 -> if (here) phone.db.labels().assignNorm(document, listOf("Physik", "Sport", "Kunst").random(random), now)
          3 -> phone.db.links().labels().randomOrNull(random)?.let { label -> phone.db.labels().unassign(label.documentId, phone.db.labels().idForNormalized(label.normalized)!!) }
          // Two phones often mark the same passage.
          4 -> if (here) runCatching { phone.mark("highlight-$seed-$step", document, random.nextInt(3)) }
          5 -> phone.db.highlights().exportPage(100, 0).randomOrNull(random)?.let { phone.db.highlights().deleteAtRevision(it.id, it.revision) }
          6 -> phone.db.highlights().exportPage(100, 0).randomOrNull(random)?.let { phone.db.highlights().update(it.copy(color = listOf("GREEN", "CYAN").random(random), updatedAt = now + phone.clockError, revision = it.revision + 1)) }
          7 -> if (!here) phone.save(document)
          8 -> for ((x, y) in pairs) for ((from, to) in listOf(phones[x] to phones[y], phones[y] to phones[x]))
            for (message in from.mail(to.name)) repeat(random.nextInt(1, 3)) { air += Triple(to, from.name, message) }
        }
        air.shuffle(random)
        repeat(random.nextInt(0, 4)) { air.removeLastOrNull()?.let { (to, from, message) -> to.hear(from, message) } }
      }
      for (n in 1..4) for (phone in phones) if (!phone.db.documents().exists(doc(n))) phone.save(doc(n))
      repeat(8) {
        now += 60_000
        for ((x, y) in pairs) for ((from, to) in listOf(phones[x] to phones[y], phones[y] to phones[x]))
          for (message in from.mail(to.name)) air += Triple(to, from.name, message)
        air.shuffle(random)
        while (air.isNotEmpty()) air.removeLast().let { (to, from, message) -> to.hear(from, message) }
      }
      val views = phones.map { it.view() }
      assertEquals("seed $seed", views[0], views[1])
      assertEquals("seed $seed", views[1], views[2])
      assertEquals("seed $seed goes quiet", 0, pairs.sumOf { (x, y) -> phones[x].mail(phones[y].name).size + phones[y].mail(phones[x].name).size })
      phones.forEach { it.db.close() }; open.clear()
    }
  }
}
