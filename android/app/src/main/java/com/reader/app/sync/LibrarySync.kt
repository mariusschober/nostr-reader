package com.reader.app.sync

import androidx.room.withTransaction
import com.reader.app.data.*
import com.reader.app.nostr.Reader3
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.math.roundToInt

/** A highlight as it travels: where it is and what it looks like, not how often it was reviewed. */
@Serializable
internal data class SharedHighlight(
  val documentId: String, val quote: String, val title: String, val url: String?, val createdAt: Long,
  val startBlock: String, val startOffset: Int, val endBlock: String, val endOffset: Int, val projection: Int,
  val canonicalStart: Int, val canonicalEnd: Int, val before: String, val after: String, val color: String, val important: Boolean,
) {
  fun valid(): Boolean = documentId.matches(documentIdPattern) && quote.isNotEmpty() && title.length <= 500 &&
    (url == null || url.length <= 2000 && (url.startsWith("https://") || url.startsWith("http://"))) &&
    startBlock.length in 1..40 && endBlock.length in 1..40 && startOffset >= 0 && endOffset >= 0 && projection > 0 &&
    canonicalStart >= 0 && canonicalEnd >= 0 && before.length <= 400 && after.length <= 400 && color in colors && createdAt > 0

  fun entity(id: String, at: Long, old: HighlightEntity?) = HighlightEntity(id, documentId, quote, title, url, createdAt, at,
    startBlock, startOffset, endBlock, endOffset, projection, canonicalStart, canonicalEnd, before, after, color, important,
    old?.reviewCount ?: 0, old?.lastReviewedAt, (old?.revision ?: 0) + 1)

  companion object {
    private val documentIdPattern = Regex("[0-9a-f]{64}")
    private val colors = setOf("YELLOW", "GREEN", "CYAN", "PURPLE")
    fun of(value: HighlightEntity) = SharedHighlight(value.documentId, value.quote, value.sourceTitle.take(500), value.sourceUrl, value.createdAt,
      value.startBlockId, value.startOffset, value.endBlockId, value.endOffset, value.projectionVersion, value.canonicalStart, value.canonicalEnd,
      value.prefixContext, value.suffixContext, value.color, value.important)
  }
}

/**
 * One table remembers, for every article, reading position, label and highlight, the last change and
 * the device that made it. The later change wins, so devices that have heard the same changes agree,
 * in whatever order the changes arrived.
 *
 * Changes made here are found by comparing the library with that table, not by a hook in every
 * place that changes something.
 */
class LibrarySync(
  private val db: ReaderDb, private val device: String,
  private val clock: () -> Long = System::currentTimeMillis,
  /** The article on screen. Its reading position is not moved under the reader's eyes. */
  private val openArticle: () -> String? = { null },
) {
  private val dao = db.links()
  @Volatile private var seen: String? = null

  /** Write down what changed here since the last call. */
  suspend fun collect() {
    val done = db.withTransaction {
      if (dao.revision() == seen) return@withTransaction null
      Collector().run()
      dao.revision()
    }
    if (done != null) seen = done
  }

  private inner class Collector {
    private val now = clock()
    private var seq = 0L

    private suspend fun record(old: SyncStateEntity?, kind: String, id: String, value: JsonElement, changedAt: Long) {
      // Later than what it replaces, even if the other device's clock is ahead of this one.
      val at = maxOf(changedAt.coerceIn(EARLIEST, maxOf(now, EARLIEST)), (old?.at ?: 0) + 1)
      dao.putState(SyncStateEntity(kind, id, value.toString(), at, device, ++seq, null, true))
    }

    suspend fun run() {
      seq = dao.lastSeq()
      val articles = dao.articles().associateBy { it.documentId }
      articles(articles)
      labels(articles.keys)
      highlights()
    }

    private suspend fun articles(articles: Map<String, SyncedArticle>) {
      val known = dao.states("article").mapTo(HashSet()) { it.id }
      val places = dao.states("place").associateBy { it.id }
      val progress = dao.states("progress").associateBy { it.id }
      val marks = dao.states("marks").associateBy { it.id }
      val fromPhones = dao.fromPhones().toHashSet()
      for (article in articles.values) {
        val id = article.documentId
        // Another phone sent it and has yet to say where it belongs. The Inbox is no decision of this one.
        if (id in fromPhones && id !in places && article.list == "inbox") continue
        if (id !in known) record(null, "article", id, buildJsonObject {
          put("title", article.title.take(500))
          put("url", article.sourceUrl?.takeIf { it.length <= 2000 && (it.startsWith("https://") || it.startsWith("http://")) })
        }, article.createdAt)
        val place = places[id]
        // An article that has merely arrived is no decision, however late it came: any real one since it was saved wins.
        if (place == null) record(null, "place", id, JsonPrimitive(article.list), if (article.list == "inbox") minOf(article.createdAt, article.capturedAt) else article.updatedAt)
        else if (place.applied && article.list != shownPlace(place)) record(place, "place", id, JsonPrimitive(article.list), article.updatedAt)
        val block = article.progressBlockId
        if (article.lastOpenedAt > 0 && block != null && block.length <= 40) {
          val old = progress[id]
          val value = progressValue((article.progressFraction * 1000).roundToInt().coerceIn(0, 1000), block, article.progressCharOffset.coerceIn(0, 1 shl 26))
          if (old == null || (if (old.applied) old.value != value.toString() else article.lastOpenedAt > old.at))
            record(old, "progress", id, value, article.lastOpenedAt)
        }
        val counted = marks[id]
        if (counted?.value != article.marks.toString() && (counted != null || article.marks > 0)) record(counted, "marks", id, JsonPrimitive(article.marks), now)
      }
      for (place in places.values) if (place.applied && place.id !in articles && place.value != DELETED) {
        record(place, "place", place.id, JsonPrimitive("deleted"), now)
        // If the article ever comes back, so do its labels and the place where reading stopped.
        for (row in listOfNotNull(progress[place.id]) + dao.states("label").filter { it.id.startsWith(place.id + "/") }) dao.putState(row.copy(applied = false))
      }
    }

    private suspend fun labels(articles: Set<String>) {
      val known = dao.states("label").associateBy { it.id }
      val present = dao.labels().associateBy { "${it.documentId}/${it.normalized}" }
      for ((id, label) in present) {
        val old = known[id]
        if (old == null || old.applied && old.value == NONE) record(old, "label", id, JsonPrimitive(label.name), if (old == null) label.createdAt else now)
      }
      for (old in known.values) if (old.applied && old.value != NONE && old.id !in present && old.id.substringBefore('/') in articles)
        record(old, "label", old.id, JsonNull, now)
    }

    private suspend fun highlights() {
      val known = dao.states("highlight").associateBy { it.id }
      val present = HashSet<String>()
      var offset = 0
      while (true) {
        val page = db.highlights().exportPage(200, offset)
        for (row in page) {
          present += row.id
          val old = known[row.id]
          if (old != null && !old.applied) continue
          val value = SharedHighlight.of(row)
          if (old != null && old.value != NONE && decode(old.value) == value) continue
          val text = json.encodeToJsonElement(SharedHighlight.serializer(), value)
          if (value.valid() && idPattern.matches(row.id) && text.toString().toByteArray(Charsets.UTF_8).size <= MAX_HIGHLIGHT_BYTES)
            record(old, "highlight", row.id, text, row.updatedAt)
        }
        if (page.size < 200) break
        offset += page.size
      }
      for (old in known.values) if (old.applied && old.value != NONE && old.id !in present) record(old, "highlight", old.id, JsonNull, now)
    }
  }

  /** What another device says has changed. What changed here in the meantime is written down first. */
  suspend fun apply(entries: List<Reader3.Entry>, source: String) = db.withTransaction {
    collect()
    var seq = dao.lastSeq()
    val phone = dao.peer(source)?.takeIf { it.app }?.device
    for (entry in entries) {
      if (entry.kind == "marks") continue
      if (entry.kind == "article") {
        dao.backdate(entry.id, entry.at, source)
        // It has the article itself, so it need not be sent there.
        if (phone != null && entry.by == phone) { dao.addHeld(source, entry.id, clock()); dao.markHeld(source, entry.id, clock()) }
      }
      if (entry.kind == "highlight" && entry.value !is JsonNull && decode(entry.value.toString())?.valid() != true) continue
      val old = dao.state(entry.kind, entry.id)
      if (old != null && !Reader3.isNewer(entry.at, entry.by, old.at, old.by)) continue
      dao.putState(SyncStateEntity(entry.kind, entry.id, entry.value.toString(), entry.at, entry.by, ++seq, source, false))
    }
    showWaiting()
  }

  /** Bring the library up to date with what was said about articles that have arrived, or been closed, since. */
  suspend fun applyWaiting() = db.withTransaction {
    collect() // an article read further here meanwhile stays where it is
    showWaiting()
  }

  private suspend fun showWaiting() {
    for (row in dao.unapplied()) if (show(row)) dao.putState(row.copy(applied = true))
  }

  /** An article came from another phone, perhaps after what that phone said about it. */
  suspend fun arrived(documentId: String) { dao.state("article", documentId)?.let { dao.backdate(documentId, it.at) } }

  /**
   * An article from Chrome. Saved again after another device put it away, it is wanted in the Inbox;
   * a message from before that, which took its time, changes nothing.
   */
  suspend fun sentAgain(documentId: String, savedAt: Long) {
    dao.state("place", documentId)?.takeIf { !it.applied && it.at < savedAt }?.let {
      dao.putState(it.copy(value = "\"inbox\"", at = savedAt, by = device, seq = dao.lastSeq() + 1, source = null, applied = true))
    }
    // The phone that told of it first would otherwise not learn that it is here as well, and send it.
    dao.state("article", documentId)?.takeIf { it.source != null }?.let {
      dao.putState(it.copy(at = it.at + 1, by = device, seq = dao.lastSeq() + 1, source = null, applied = true))
    }
  }

  /** Deleted by its reader. Only a new save brings it back, not another phone that still has it. */
  suspend fun deleted(documentId: String): Boolean = dao.state("place", documentId)?.value == DELETED

  private suspend fun show(row: SyncStateEntity): Boolean = when (row.kind) {
    "place" -> db.documents().metadataById(row.id)?.let { doc ->
      val place = shownPlace(row)
      if (doc.list != place && place != "deleted") { db.documents().setList(row.id, place, clock()); ArticleMutationClock.advance(row.id) }
      true
    } ?: false
    "progress" -> if (openArticle() == row.id || !db.documents().exists(row.id)) false else {
      val value = Json.parseToJsonElement(row.value).jsonObject
      dao.moveReading(row.id, value["block"]!!.jsonPrimitive.content, value["offset"]!!.jsonPrimitive.int,
        value["share"]!!.jsonPrimitive.int / 1000f, row.at, clock())
      true
    }
    "label" -> {
      val (documentId, normalized) = row.id.split('/', limit = 2)
      val name = Json.parseToJsonElement(row.value).jsonPrimitive.contentOrNull
      when {
        !db.documents().exists(documentId) -> false
        name == null -> { db.labels().idForNormalized(normalized)?.let { db.labels().unassign(documentId, it) }; true }
        LabelNorm.normalize(name) != normalized -> false
        // With twenty labels already here, this one waits.
        else -> db.labels().assignNorm(documentId, name, clock())
      }
    }
    "highlight" -> { showHighlight(row); true }
    else -> true
  }

  private suspend fun showHighlight(row: SyncStateEntity) {
    val highlights = db.highlights()
    val old = highlights.byId(row.id)
    val value = if (row.value == NONE) null else decode(row.value)
    if (value == null) { if (old != null) highlights.deleteAtRevision(old.id, old.revision); return }
    // The same passage marked on two devices is one highlight. Both devices keep the same one of the two.
    val twin = highlights.byRange(value.documentId, value.projection, value.startBlock, value.startOffset, value.endBlock, value.endOffset)?.takeIf { it.id != row.id }
    if (twin != null) {
      if (twin.id < row.id) { if (old != null) highlights.deleteAtRevision(old.id, old.revision); return }
      highlights.deleteAtRevision(twin.id, twin.revision)
    }
    val next = value.entity(row.id, row.at, old ?: twin)
    if (old != null) highlights.update(next) else highlights.insert(next)
  }

  internal companion object {
    const val NONE = "null"
    const val DELETED = "\"deleted\""
    const val EARLIEST = 1_577_836_800_000L
    const val MAX_HIGHLIGHT_BYTES = 12 * 1024
    val idPattern = Regex("[0-9a-zA-Z-]{8,64}")
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    fun decode(value: String): SharedHighlight? = runCatching { json.decodeFromString(SharedHighlight.serializer(), value) }.getOrNull()
    fun progressValue(share: Int, block: String, offset: Int) = buildJsonObject { put("share", share); put("block", block); put("offset", offset) }
  }

  /** Another device's "deleted" puts the article here into the Archive; only its reader deletes it. */
  private fun shownPlace(row: SyncStateEntity): String =
    Json.parseToJsonElement(row.value).jsonPrimitive.content.let { if (it == "deleted" && row.by != device) "archived" else it }
}
