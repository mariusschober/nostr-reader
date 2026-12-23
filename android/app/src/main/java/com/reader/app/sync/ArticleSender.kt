package com.reader.app.sync

import androidx.room.withTransaction
import com.reader.app.core.ReaderCore
import com.reader.app.core.ReaderGzip
import com.reader.app.data.*
import com.reader.app.nostr.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64

/**
 * Articles for another phone, in the messages Chrome uses. What is saved after the two were connected
 * goes at once; what was here before goes when the reader asks for it, and only without a data limit.
 * A few articles at a time become messages, so a large library never lies twice in the database.
 */
class ArticleSender(
  private val db: ReaderDb,
  private val clock: () -> Long = System::currentTimeMillis,
  private val unmetered: () -> Boolean = { true },
  private val picturesAllowed: suspend () -> Boolean = { true },
  private val picture: (documentId: String, src: String) -> java.io.File? = { _, _ -> null },
) {
  private val dao = db.links()

  /** Turn waiting articles into messages. Returns whether there are messages of articles to send. */
  suspend fun queue(channel: ChannelEntity): Boolean {
    val id = channel.channelId
    val peer = dao.peer(id)?.takeIf { it.app && it.can(CAPABILITY) } ?: return false
    val now = clock()
    dao.offerNew(id, channel.createdAt, now - SETTLE_MILLIS)
    dao.offerAgain(id, now / 1000, peer.heardAt)
    if (room(id, ARTICLE)) {
      var bytes = 0
      while (bytes < BATCH_BYTES) {
        val next = dao.nextArticle(id, library(id)) ?: break
        val messages = messages(channel, next)
        // Gone since, or nothing another device could store.
        if (messages == null) { dao.putSent(next.copy(state = "refused")); continue }
        db.withTransaction {
          for (payload in messages.second) dao.send(OutgoingEntity(channelId = id, topic = ARTICLE, payload = payload, createdAt = now / 1000, expiresAt = now / 1000 + LIFETIME))
          dao.putSent(next.copy(state = "sent", transferId = messages.first, sentAt = now, expiresAt = now / 1000 + LIFETIME))
        }
        bytes += messages.second.sumOf { it.length }
      }
    }
    if (peer.can("pictures-1") && room(id, SLICE) && picturesAllowed()) {
      for (row in dao.picturesToSend(id, now - 60_000, 2)) {
        val messages = withContext(Dispatchers.Default) { pictures(channel, row.documentId, peer.can("avif"), now / 1000) }
        db.withTransaction {
          for ((topic, payload) in messages) dao.send(OutgoingEntity(channelId = id, topic = topic, payload = payload, createdAt = now / 1000, expiresAt = now / 1000 + LIFETIME))
          dao.putSent(row.copy(picturesAt = now))
        }
      }
    }
    return dao.waitingOutgoing(id, ARTICLE) + dao.waitingOutgoing(id, SLICE) > 0
  }

  private suspend fun room(id: String, topic: String) = dao.freshOutgoing(id, topic) == 0 && dao.waitingOutgoing(id, topic) < MAX_WAITING

  /**
   * Whether the library may go on now. The other phone puts articles together from messages that
   * arrive in any order, so only some are under way at a time. A receipt can get lost: a day is enough.
   */
  private suspend fun library(id: String) = unmetered() && dao.underWay(id, clock() - 86_400_000) < MAX_UNDER_WAY

  /** No relay takes this message, so what it is a part of cannot arrive. */
  suspend fun giveUp(message: OutgoingEntity) = db.withTransaction {
    dao.dropOutgoing(message.id)
    if (message.topic != ARTICLE) return@withTransaction
    val transferId = (Json.parseToJsonElement(message.payload).jsonObject["transferId"] as? JsonPrimitive)?.contentOrNull ?: return@withTransaction
    dao.sentAs(message.channelId, transferId)?.takeIf { it.state == "sent" }?.let { dao.putSent(it.copy(state = "refused")) }
    dao.dropTransfer(message.channelId, transferId)
  }

  private suspend fun messages(channel: ChannelEntity, row: SentArticleEntity): Pair<String, List<String>>? {
    val article = db.documents().byId(row.documentId) ?: return null
    val known = if (row.library) dao.statesOf(row.documentId) else emptyList()
    return withContext(Dispatchers.Default) {
      val text = article.canonicalMarkdown.toByteArray(Charsets.UTF_8)
      if (text.isEmpty() || text.size > ReaderCore.MAX_EXPANDED_BYTES || ReaderCore.sha256Hex(text) != article.documentId) return@withContext null
      val packed = ReaderGzip.encode(text)
      val count = (packed.size + CHUNK_BYTES - 1) / CHUNK_BYTES
      if (packed.size > ReaderCore.MAX_COMPRESSED_BYTES || count > ReaderCore.MAX_CHUNKS) return@withContext null
      val now = clock() / 1000
      // A page saved days ago was not saved now, but its messages are new.
      val capturedAt = (article.capturedAt / 1000).takeIf { it in now - 3600..now } ?: now
      val expiry = capturedAt + LIFETIME
      val transferId = random(16)
      val hash = ReaderCore.sha256Hex(packed)
      val manifestId = ReaderCore.sha256Hex(buildJsonArray {
        add(ReaderCore.READER_PROTOCOL); add(transferId); add(article.documentId); add(hash); add(packed.size); add(count)
        add(channel.receiverPubkey); add(channel.trustedSenderPubkey); add(expiry)
      }.toString().toByteArray(Charsets.UTF_8))
      val messages = mutableListOf<String>()
      // First where it belongs and how far it was read, or it would lie unread in the other Inbox for a moment.
      val states = StateMessages { messages += it }
      for (row in known) states.add(Reader3.Entry(row.kind, row.id, Json.parseToJsonElement(row.value), row.at, row.by))
      states.close()
      messages += buildJsonObject {
        put("protocol", ReaderCore.READER_PROTOCOL); put("type", "manifest"); put("transferId", transferId); put("manifestId", manifestId)
        put("documentId", article.documentId); put("title", clip(article.title, ReaderCore.MAX_TITLE_LEN).ifBlank { "Untitled" })
        put("sourceType", article.sourceType.takeIf { it in TransferManager.SOURCE_TYPES } ?: "web")
        article.sourceName?.let { put("sourceName", clip(it, 200)) }
        article.sourceUrl?.takeIf { it.length <= ReaderCore.MAX_URL_LEN }?.let { put("sourceUrl", it) }
        article.author?.let { put("author", clip(it, 300)) }
        article.publishedAt?.takeIf { it > 0 }?.let { put("publishedAt", it / 1000) }
        put("capturedAt", capturedAt)
        article.language?.takeIf { it.length <= 16 }?.let { put("language", it) }
        put("mime", "text/markdown"); put("compression", "gzip"); put("wordCount", article.wordCount.coerceAtLeast(0))
        put("uncompressedBytes", text.size); put("compressedBytes", packed.size); put("compressedSha256", hash); put("documentSha256", article.documentId)
        put("chunkCount", count); put("senderDevicePubkey", channel.receiverPubkey); put("recipientChannelPubkey", channel.trustedSenderPubkey)
        put("expiresAt", expiry)
      }.toString()
      for (index in 0 until count) messages += buildJsonObject {
        put("protocol", ReaderCore.READER_PROTOCOL); put("type", "chunk"); put("transferId", transferId); put("manifestId", manifestId)
        put("documentId", article.documentId); put("compressedSha256", hash); put("index", index); put("count", count)
        put("dataBase64", Base64.getEncoder().encodeToString(packed.copyOfRange(index * CHUNK_BYTES, minOf(packed.size, (index + 1) * CHUNK_BYTES))))
        put("expiresAt", expiry)
      }.toString()
      transferId to messages
    }
  }

  /** The stored pictures as one encrypted package in signed slices, and the message that announces it. */
  private suspend fun pictures(channel: ChannelEntity, documentId: String, avif: Boolean, now: Long): List<Pair<String, String>> {
    val all = ByteArrayOutputStream()
    var count = 0
    val items = buildJsonArray {
      for (row in db.pictures().of(documentId).filter { it.stored && (avif || it.mime != "image/avif") }) {
        val data = picture(documentId, row.src)?.takeIf { it.isFile }?.readBytes() ?: continue
        if (count == Reader3.MAX_PICTURES || data.isEmpty() || all.size() + data.size > Reader3.MAX_PACK_BYTES) continue
        add(buildJsonObject {
          put("src", row.src); put("mime", row.mime); put("width", row.width); put("height", row.height); put("offset", all.size()); put("bytes", data.size)
        })
        all.write(data)
        count++
      }
    }
    if (items.isEmpty()) return emptyList()
    val (cipher, blob) = BlossomBlob.encrypt(all.toByteArray(), Reader3.PICTURES_MIME)
    val packId = random(16)
    // Known to nobody and used once: the slices cannot be connected with either phone.
    val author = Secp256k1.randomPrivateKey()
    val authorPubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(author))
    val slices = (cipher.size + Reader3.SLICE_BYTES - 1) / Reader3.SLICE_BYTES
    val expiresAt = now + LIFETIME
    val messages = (0 until slices).map { index ->
      val part = cipher.copyOfRange(index * Reader3.SLICE_BYTES, minOf(cipher.size, (index + 1) * Reader3.SLICE_BYTES))
      SLICE to NostrCodec.signEvent(authorPubkey, now, Reader3.PICTURE_KIND,
        listOf(listOf("d", "$packId:$index"), listOf("expiration", expiresAt.toString())), Base64.getEncoder().encodeToString(part), author).toJson()
    }
    return messages + (ARTICLE to buildJsonObject {
      put("protocol", Reader3.PROTOCOL); put("type", "pictures"); put("documentId", documentId); put("packId", packId); put("author", authorPubkey)
      put("relays", buildJsonArray { sliceRelays(channel.relays()).forEach { add(it) } }); put("slices", slices)
      put("blob", buildJsonObject {
        put("protocol", blob.protocol); put("sha256", blob.sha256); put("keyHex", blob.keyHex); put("nonceHex", blob.nonceHex); put("mime", blob.mime)
        put("ciphertextBytes", blob.ciphertextBytes); put("plaintextBytes", blob.plaintextBytes)
      })
      put("items", items); put("createdAt", now); put("expiresAt", expiresAt)
    }.toString())
  }

  /** The other phone has the article, or can never store it. Runs in the transaction that records the message. */
  suspend fun receipt(channel: ChannelEntity, payload: JsonObject) {
    fun text(key: String): String = (payload[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw IllegalArgumentException("invalid receipt")
    val required = setOf("protocol", "type", "transferId", "documentId", "manifestId", "contentHash", "senderChannelPubkey", "recipientDevicePubkey",
      "status", "receivedAt", "expiresAt")
    require(payload.keys == required || payload.keys == required + "reasonCode") { "invalid receipt fields" }
    require(text("protocol") == ReaderCore.READER_PROTOCOL && text("contentHash") == text("documentId") &&
      text("senderChannelPubkey") == channel.trustedSenderPubkey && text("recipientDevicePubkey") == channel.receiverPubkey) { "receipt for someone else" }
    val status = text("status")
    require(status == "stored" || status == "duplicate" || status == "rejected") { "invalid receipt status" }
    val row = dao.sent(channel.channelId, text("documentId")) ?: return
    if (row.transferId != text("transferId") || row.state == "received") return
    dao.putSent(row.copy(state = if (status == "rejected") "refused" else "received"))
  }

  /** Whether something could be sent right now. */
  suspend fun more(channelId: String): Boolean =
    dao.peer(channelId)?.let { it.app && it.can(CAPABILITY) } == true && dao.nextArticle(channelId, library(channelId)) != null

  private fun random(bytes: Int) = Secp256k1.bytesToHex(ByteArray(bytes).also(SecureRandom()::nextBytes))

  /** Half of a character would not survive the journey. */
  private fun clip(text: String, max: Int): String = text.take(max).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

  internal companion object {
    const val CAPABILITY = "articles-1"
    const val ARTICLE = "article"
    const val SLICE = "slice"
    const val CHUNK_BYTES = 16 * 1024
    const val BATCH_BYTES = 400_000
    const val LIFETIME = 7L * 86400
    /** How long an article from Chrome waits for the other phone to say that it has it too. */
    const val SETTLE_MILLIS = 5 * 60_000L
    const val MAX_UNDER_WAY = 40
    const val MAX_WAITING = 400
    fun sliceRelays(relays: List<String>): List<String> = relays.take(3)
  }
}

internal fun ChannelEntity.relays(): List<String> = Json.parseToJsonElement(relaysJson).jsonArray.map { it.jsonPrimitive.content }
