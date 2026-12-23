package com.reader.app.sync

import androidx.room.withTransaction
import com.reader.app.core.ReaderCore
import com.reader.app.data.*
import com.reader.app.nostr.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

/** What became of a message at one relay. */
enum class Handover {
  ACCEPTED,
  /** The relay will never take this message, but perhaps the next one. */
  REFUSED,
  /** Not reached, or not willing at the moment. */
  FAILED;

  companion object {
    private val lasting = Regex("^\\W*(invalid|blocked|restricted|pow)\\b|too (large|big|long)|max(imum)? .*(size|length)", RegexOption.IGNORE_CASE)
    fun of(result: RelayClient.PublishResult): Handover = when {
      result.accepted -> ACCEPTED
      result.terminalState == RelayClient.PublishState.OK_FALSE && lasting.containsMatchIn(result.reasonPrefix.orEmpty()) -> REFUSED
      else -> FAILED
    }
  }
}

/** The reader/3 half of a connection: introductions, changes to the library, announced pictures. */
class DeviceLink(
  private val db: ReaderDb, val library: LibrarySync,
  private val device: String, private val name: String, private val version: String, private val can: Set<String>,
  private val clock: () -> Long = System::currentTimeMillis,
  val articles: ArticleSender = ArticleSender(db, clock),
) {
  private val dao = db.links()
  private val sending = Mutex()

  /** Inside the transaction that records the message as read. Throws IllegalArgumentException for a message that breaks the rules. */
  suspend fun receive(channelId: String, payload: JsonObject) {
    val now = clock()
    if (payload["protocol"]?.jsonPrimitive?.contentOrNull == ReaderCore.READER_PROTOCOL) {
      db.channels().byId(channelId)?.let { articles.receipt(it, payload) }
      return
    }
    when (payload["type"]?.jsonPrimitive?.contentOrNull) {
      "hello" -> hear(channelId, Reader3.hello(payload, now), now)
      "state" -> {
        val entries = Reader3.state(payload, now)
        library.apply(entries, channelId)
        dao.peer(channelId)?.let { dao.putPeer(it.copy(heardAt = now)) }
      }
      "pictures" -> {
        val channel = db.channels().byId(channelId) ?: return
        val pictures = Reader3.pictures(payload, channel.relays(), now / 1000)
        db.pictures().addPack(PicturePackEntity(pictures.packId, channelId, pictures.documentId, payload.toString(), now, pictures.expiresAt))
        db.pictures().announce(pictures.items.map { PictureEntity(pictures.documentId, it.src, it.mime, it.width, it.height, false, now) })
      }
      // A kind of message that came later.
      else -> Unit
    }
  }

  private suspend fun hear(channelId: String, hello: Reader3.Hello, now: Long) {
    val old = dao.peer(channelId) ?: PeerEntity(channelId)
    if (hello.at <= old.helloAt) return
    val stranger = old.device != hello.device
    // Relays keep messages for a week. After a long silence some may be lost, so everything recent is said again.
    val again = stranger || now - old.heardAt > SILENCE
    if (again) dao.dropOutgoing(channelId, "state")
    dao.putPeer(old.copy(device = hello.device, name = hello.name, kind = hello.kind, can = hello.can.joinToString(" "),
      helloAt = hello.at, heardAt = now, saidAt = if (stranger) 0 else old.saidAt, sentSeq = if (again) 0 else old.sentSeq))
  }

  /** Put what this device has to say to [channelId] into the outgoing messages. */
  suspend fun prepare(channelId: String) = db.withTransaction {
    val now = clock()
    var peer = dao.peer(channelId) ?: PeerEntity(channelId)
    if (now - peer.saidAt !in 0 until DAY || peer.saidVersion != version) {
      dao.dropOutgoing(channelId, "hello")
      say(channelId, "hello", Reader3.helloJson(Reader3.Hello(device, name, "android", version, can, now)), now)
      peer = peer.copy(saidAt = now, saidVersion = version)
      dao.putPeer(peer)
    }
    if (!peer.can("state-1")) return@withTransaction
    library.applyWaiting()
    val since = if (peer.sentSeq == 0L) now - RECENT else 0
    val wanted = if (peer.app) APP_KINDS else BROWSER_KINDS
    var seq = peer.sentSeq
    val messages = StateMessages { say(channelId, "state", it, now) }
    while (true) {
      val page = dao.changesAfter(seq, since, channelId, 200)
      for (row in page) {
        seq = row.seq
        if (row.kind !in wanted) continue
        messages.add(Reader3.Entry(row.kind, row.id, Json.parseToJsonElement(row.value), row.at, row.by))
      }
      if (page.size < 200) break
    }
    messages.close()
    val last = maxOf(seq, dao.lastSeq())
    if (last != peer.sentSeq) dao.putPeer(peer.copy(sentSeq = last))
  }

  private suspend fun say(channelId: String, topic: String, payload: String, now: Long) =
    dao.send(OutgoingEntity(channelId = channelId, topic = topic, payload = payload, createdAt = now / 1000, expiresAt = now / 1000 + OUTER_TTL_SECS))

  /**
   * Hand the waiting messages to the relays. One is done when two relays hold it, or one if all the
   * others refuse it. A message that every relay keeps refusing is given up. Returns whether some are left.
   */
  internal suspend fun dispatch(
    channel: ChannelEntity, key: ByteArray, relays: List<String>, check: suspend () -> Unit,
    publish: suspend (String, NostrEvent, ByteArray) -> Handover,
  ): Boolean = sending.withLock {
    prepare(channel.channelId)
    val startedAt = clock()
    // A relay that cannot be reached is left alone until the next time. One that refuses a message may take the next.
    val failed = java.util.Collections.synchronizedSet(HashSet<String>())
    val due = ArrayDeque<Long>()
    while (clock() - startedAt <= 45_000) {
      if (due.isEmpty()) {
        articles.queue(channel)
        due += dao.dueOutgoing(channel.channelId, startedAt, 64)
      }
      val id = due.removeFirstOrNull() ?: break
      check()
      val message = dao.outgoing(id) ?: continue
      val slice = message.topic == ArticleSender.SLICE
      val targets = if (slice) ArticleSender.sliceRelays(relays) else relays
      val accepted = acceptedAckRelays(message.acceptedRelaysJson, targets)
      dao.updateOutgoing(message.copy(attempts = message.attempts + 1, nextAttemptAt = clock() + ackRetryDelayMillis(message.attempts + 1, "%02x".format(id % 256))))
      val left = message.expiresAt - clock() / 1000
      if (left <= 60) continue
      // Slices of pictures are encrypted and signed already.
      val wrap = withContext(Dispatchers.Default) {
        if (slice) NostrCodec.parseEvent(message.payload) else NostrCodec.sealAndWrap(key, channel.trustedSenderPubkey, message.payload, expireSecs = left).second
      }
      val answers = coroutineScope {
        targets.filterNot { it in accepted || it in failed }.map { url -> async(Dispatchers.IO) {
          url to try { publish(url, wrap, key) } catch (error: CancellationException) { throw error } catch (_: Exception) { Handover.FAILED }
        } }.awaitAll()
      }
      for ((url, answer) in answers) when (answer) { Handover.ACCEPTED -> accepted += url; Handover.FAILED -> failed += url; Handover.REFUSED -> Unit }
      val refused = answers.count { it.second == Handover.REFUSED }
      check()
      if (accepted.size >= minOf(READER_RELAY_WRITE_QUORUM, targets.size) || accepted.isNotEmpty() && accepted.size + refused == targets.size) dao.dropOutgoing(id)
      // Asked three times, minutes apart: the reason was not a passing one.
      else if (refused == targets.size && message.attempts >= 2) articles.giveUp(message)
      else dao.outgoing(id)?.let { dao.updateOutgoing(it.copy(acceptedRelaysJson = Json.encodeToString(accepted.toList()))) }
      if (relays.size - failed.size + accepted.size < READER_RELAY_WRITE_QUORUM) break
    }
    dao.waitingOutgoing(channel.channelId) > 0 || articles.more(channel.channelId)
  }

  suspend fun tidy() {
    val now = clock()
    dao.purgeOutgoing(now / 1000)
    dao.forgetPeers()
    dao.forgetOutgoing()
    dao.forgetSent()
    dao.purgeRemovals(now - 365 * DAY)
  }

  private companion object {
    const val DAY = 86_400_000L
    const val SILENCE = 5 * DAY
    const val RECENT = 90 * DAY
    val BROWSER_KINDS = setOf("article", "place", "progress", "marks")
    val APP_KINDS = setOf("article", "place", "progress", "label", "highlight")
  }
}
