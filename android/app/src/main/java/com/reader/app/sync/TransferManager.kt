package com.reader.app.sync

import androidx.room.withTransaction
import com.reader.app.data.TransferOutcomeEntity
import com.reader.app.core.ReaderCore
import com.reader.app.core.ReaderGzip
import com.reader.app.data.AckIntentEntity
import com.reader.app.data.ChunkEntity
import com.reader.app.data.DocumentEntity
import com.reader.app.data.ManifestEntity
import com.reader.app.data.ProcessedEventEntity
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.NostrCodec
import com.reader.app.nostr.NostrEvent
import com.reader.app.nostr.Reader3
import com.reader.app.nostr.Secp256k1
import com.reader.app.nostr.StrictJson
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

data class StagingLimits(
  /** Parts of many articles arrive mixed: messages carry a random time of the last two days. */
  val transfers: Int = 1_000,
  val totalBytes: Long = 64L * 1024 * 1024,
  val transferBytes: Long = ReaderCore.MAX_COMPRESSED_BYTES.toLong(),
  val processedEvents: Int = 100_000,
)

class StagingCapacityException : java.io.IOException("Incoming storage budget reached; pending transfers remain recoverable")

/** Authenticated and complete, but the content can never be what the sender announced. */
internal class BrokenTransferException(message: String) : IllegalArgumentException(message)

/** Refused by this device's clock; the same message may be fine in a minute. */
internal class ClockRefusalException(message: String) : IllegalArgumentException(message)

/** What Chrome is told about a refused transfer. */
internal const val ACK_REJECTION_REASON = "content-rejected"

/** Seconds since the epoch as the publisher states it, or null for a template default. */
internal fun plausiblePublishedMillis(seconds: Long?, nowMillis: Long): Long? =
  seconds?.takeIf { it >= 631_152_000L && it <= nowMillis / 1000 + 86_400L }?.times(1000)

/** Incoming transfer assembly: authenticate, bind manifest/chunks, verify, commit, ACK. */
class TransferManager(
  private val db: ReaderDb,
  private val limits: StagingLimits = StagingLimits(),
  private val link: DeviceLink? = null,
) {
  data class Intake(
    val transferId: String,
    val documentId: String,
    val manifestId: String,
    val status: String,
    val expiresAt: Long,
    val compressedSha256: String = "",
    val chunkCount: Int = 0,
    /** When the article was saved, in seconds; 0 if this message does not say. */
    val capturedAt: Long = 0,
  )

  private val hex16 = Regex("^[0-9a-f]{32}$")
  private val hex32 = Regex("^[0-9a-f]{64}$")
  private val ackStatuses = setOf("stored", "duplicate", "rejected")

  suspend fun ingestWrap(
    wrap: NostrEvent,
    channelId: String,
    trustedSender: String,
    receiverSeckey: ByteArray,
  ): Intake? {
    return ingestForSync(wrap, channelId, trustedSender, receiverSeckey)
  }

  /**
   * Sync entrypoint: document mutation, processed-wrapper recording, and ACK
   * intent creation share one Room transaction. A crash can therefore leave
   * either all durable effects or none, never a committed document with no
   * recoverable ACK path.
   */
  suspend fun ingestForSync(
    wrap: NostrEvent,
    channelId: String,
    trustedSender: String,
    receiverSeckey: ByteArray,
    /** Called after a message of the device at the other end that is not part of an article. */
    onDeviceMessage: () -> Unit = {},
    activeGeneration: suspend () -> Unit = {},
  ): Intake? {
    require(channelId.isNotBlank()) { "invalid channel" }
    // This is a no-op for already committed content, never authentication of a
    // new effect. Recompute the canonical hash instead of trusting a claimed ID.
    val processed = db.processedEvents().byId(wrap.id)
    if (processed?.channelId == channelId && NostrCodec.eventId(wrap.pubkey, wrap.createdAt,
        wrap.kind, wrap.tags, wrap.content) == wrap.id) return null
    val envelope = try {
      NostrCodec.unwrapAndVerifyEnvelope(wrap, receiverSeckey, trustedSender,
        if (link == null) setOf(ReaderCore.READER_PROTOCOL) else setOf(ReaderCore.READER_PROTOCOL, Reader3.PROTOCOL))
    } catch (_: Exception) {
      return null
    }
    val payload = StrictJson.parseObject(envelope.payloadJson)
    val receiverPubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(receiverSeckey))
    // Besides articles: what a device says about itself and its library, and another phone's receipts.
    if (link != null && (payload["protocol"]?.jsonPrimitive?.content == Reader3.PROTOCOL || payload["type"]?.jsonPrimitive?.content == "ack")) {
      try {
        db.withTransaction {
          activeGeneration()
          if (db.processedEvents().byId(wrap.id) != null) return@withTransaction
          link.receive(channelId, payload)
          db.processedEvents().insert(ProcessedEventEntity(wrap.id, channelId, "device", System.currentTimeMillis(), ledgerExpiry(wrap, System.currentTimeMillis() / 1000)))
          activeGeneration()
        }
      } catch (error: IllegalArgumentException) {
        refuse(wrap, channelId, trustedSender, payload, receiverPubkey, broken = false, activeGeneration)
        throw error
      }
      onDeviceMessage()
      return null
    }
    val type = payload["type"]?.jsonPrimitive?.content
    if (type != "manifest" && type != "chunk") return null
    return try {
      ingestAuthenticated(wrap, channelId, trustedSender, payload, envelope.senderPubkey, receiverPubkey, activeGeneration)
    } catch (error: ClockRefusalException) { throw error }
    catch (error: IllegalArgumentException) {
      // The sender is genuine and the message will never be acceptable. Remember that, or it is
      // downloaded, decrypted and refused again at every sync until it expires.
      refuse(wrap, channelId, trustedSender, payload, receiverPubkey, broken = error is BrokenTransferException, activeGeneration)
        ?: throw error
    }
  }

  private fun ledgerExpiry(wrap: NostrEvent, nowSecs: Long): Long =
    minOf(wrap.tags.single { it.firstOrNull() == "expiration" }[1].toLong(), nowSecs + ReaderCore.SYNC_WINDOW_DAYS * 86400L)

  /**
   * Record a refused message, and if the whole transfer is lost with it, tell the sender. Returns
   * the refusal when a receipt was queued.
   */
  private suspend fun refuse(
    wrap: NostrEvent, channelId: String, trustedSender: String, payload: JsonObject, receiverPubkey: String,
    broken: Boolean, activeGeneration: suspend () -> Unit,
  ): Intake? = db.withTransaction {
    activeGeneration()
    val nowSecs = System.currentTimeMillis() / 1000
    val lost = (if (broken) stagedTransfer(payload) else unusableManifest(payload, trustedSender, receiverPubkey))
      ?.takeIf { it.expiresAt > nowSecs && db.transferOutcomes().byTransfer(channelId, it.transferId) == null }
    db.processedEvents().insert(ProcessedEventEntity(wrap.id, channelId, lost?.transferId ?: "refused",
      System.currentTimeMillis(), ledgerExpiry(wrap, nowSecs)))
    if (lost != null) {
      db.chunks().clearTransfer(lost.transferId)
      db.manifests().clearTransfer(lost.transferId)
      db.transferOutcomes().insert(TransferOutcomeEntity(channelId, lost.transferId, lost.manifestId, lost.documentId,
        trustedSender, lost.status, nowSecs, lost.expiresAt, null, lost.compressedSha256, lost.chunkCount))
      queueAckIntent(channelId, trustedSender, lost, nowSecs)
    }
    activeGeneration()
    lost
  }

  /** The transfer whose last piece proved it broken: the manifest is stored, or is this message. */
  private suspend fun stagedTransfer(payload: JsonObject): Intake? {
    val id = payload["transferId"]?.jsonPrimitive?.content ?: return null
    db.manifests().byTransfer(id)?.let {
      return Intake(id, it.documentId, it.manifestId, "rejected", it.expiresAt, it.compressedSha256, it.chunkCount)
    }
    return if (payload["type"]?.jsonPrimitive?.content == "manifest") refusalOf(payload) else null
  }

  /** A manifest that is bound to this channel but asks for something this app cannot store. */
  private suspend fun unusableManifest(payload: JsonObject, trustedSender: String, receiverPubkey: String): Intake? {
    if (payload["type"]?.jsonPrimitive?.content != "manifest") return null
    val refusal = runCatching {
      require(payload["protocol"]!!.jsonPrimitive.content == ReaderCore.READER_PROTOCOL)
      require(payload["senderDevicePubkey"]!!.jsonPrimitive.content == trustedSender)
      require(payload["recipientChannelPubkey"]!!.jsonPrimitive.content == receiverPubkey)
      val value = checkNotNull(refusalOf(payload))
      val identity = buildJsonArray {
        add(ReaderCore.READER_PROTOCOL); add(value.transferId); add(value.documentId); add(value.compressedSha256)
        add(payload["compressedBytes"]!!.jsonPrimitive.int); add(value.chunkCount); add(trustedSender); add(receiverPubkey); add(value.expiresAt)
      }.toString()
      require(ReaderCore.sha256Hex(identity.toByteArray(Charsets.UTF_8)) == value.manifestId)
      value
    }.getOrNull() ?: return null
    // A second, contradicting manifest does not spoil the first one.
    return refusal.takeIf { db.manifests().byTransfer(it.transferId) == null }
  }

  private fun refusalOf(payload: JsonObject): Intake? = runCatching {
    val nowSecs = System.currentTimeMillis() / 1000
    require(listOf("expiresAt", "chunkCount", "compressedBytes").none { payload[it]?.jsonPrimitive?.isString == true })
    fun hex(key: String, pattern: Regex) = payload[key]!!.jsonPrimitive.content.also { require(pattern.matches(it)) }
    val expiresAt = payload["expiresAt"]!!.jsonPrimitive.long
    require(expiresAt > nowSecs && expiresAt <= nowSecs + 7L * 86400 + 60)
    Intake(hex("transferId", hex16), hex("documentId", hex32), hex("manifestId", hex32), "rejected", expiresAt,
      hex("compressedSha256", hex32), payload["chunkCount"]!!.jsonPrimitive.int)
  }.getOrNull()

  private suspend fun ingestAuthenticated(
    wrap: NostrEvent, channelId: String, trustedSender: String, payload: JsonObject, senderPubkey: String,
    receiverPubkey: String, activeGeneration: suspend () -> Unit,
  ): Intake? {
    when (payload["type"]?.jsonPrimitive?.content) {
      "manifest" -> exactKeys(payload, setOf("protocol", "type", "transferId", "manifestId", "documentId", "title", "sourceType",
        "capturedAt", "mime", "compression", "wordCount", "uncompressedBytes", "compressedBytes", "compressedSha256", "documentSha256",
        "chunkCount", "senderDevicePubkey", "recipientChannelPubkey", "expiresAt"),
        setOf("sourceName", "sourceUrl", "author", "publishedAt", "language"))
      "chunk" -> exactKeys(payload, setOf("protocol", "type", "transferId", "manifestId", "documentId", "compressedSha256",
        "index", "count", "dataBase64", "expiresAt"))
    }
    val nowSecs = System.currentTimeMillis() / 1000
    val ledgerExpiresAt = ledgerExpiry(wrap, nowSecs)
    return db.withTransaction {
      activeGeneration()
      if (db.processedEvents().byId(wrap.id) != null) return@withTransaction null
      if (db.processedEvents().count() >= limits.processedEvents) throw StagingCapacityException()
      val historical = payload["transferId"]?.jsonPrimitive?.content?.let { db.transferOutcomes().byTransfer(channelId, it) }
      val intake = if (historical != null) {
        require(payload["type"]?.jsonPrimitive?.content in setOf("manifest", "chunk"))
        require(payload["protocol"]?.jsonPrimitive?.content == ReaderCore.READER_PROTOCOL)
        if (payload["type"]?.jsonPrimitive?.content == "manifest") {
          require(payload["senderDevicePubkey"]?.jsonPrimitive?.content == trustedSender &&
            payload["recipientChannelPubkey"]?.jsonPrimitive?.content == receiverPubkey)
        }
        require(historical.recipientDevicePubkey == trustedSender &&
          payload["manifestId"]?.jsonPrimitive?.content == historical.manifestId &&
          payload["documentId"]?.jsonPrimitive?.content == historical.documentId &&
          payload["expiresAt"]?.jsonPrimitive?.long == historical.expiresAt) { "conflicting completed transfer" }
        // Bind the full byte identity when known (v10+ outcomes). Unknown
        // (empty/zero from pre-v10 backfill) skips that sub-check for compat.
        // A conflicting payload with the same IDs is rejected, never ACKed.
        if (historical.compressedSha256.isNotEmpty()) {
          require(payload["compressedSha256"]?.jsonPrimitive?.content == historical.compressedSha256) { "conflicting completed transfer" }
        }
        if (historical.chunkCount != 0) {
          val claimedCount = if (payload["type"]?.jsonPrimitive?.content == "manifest") {
            payload["chunkCount"]?.jsonPrimitive?.int
          } else {
            payload["count"]?.jsonPrimitive?.int
          }
          require(claimedCount == historical.chunkCount) { "conflicting completed transfer" }
        }
        // A fresh authenticated wrapper may refresh a historical receipt but
        // never stage payload or recreate a locally deleted document.
        Intake(historical.transferId, historical.documentId, historical.manifestId,
          if (historical.status == "rejected") "rejected" else "duplicate", historical.expiresAt,
          historical.compressedSha256, historical.chunkCount)
      } else when (payload["type"]?.jsonPrimitive?.content) {
        "manifest" -> handleManifest(payload, senderPubkey, receiverPubkey)
        "chunk" -> handleChunk(payload)
        else -> return@withTransaction null
      }
      // A null intake means the authenticated fragment was durably staged but
      // did not complete a transfer. Record it too: otherwise the same retained
      // wrapper would be parsed and staged on every rolling-window catch-up.
      val transferId = payload["transferId"]!!.jsonPrimitive.content
      val inserted = db.processedEvents().insert(
        ProcessedEventEntity(
          eventId = wrap.id,
          channelId = channelId,
          transferId = transferId,
          processedAt = System.currentTimeMillis(),
          expiresAt = ledgerExpiresAt,
        ),
      )
      if (inserted != -1L && intake != null) {
        if (historical == null) {
          // Concurrent live + coverage ingestion of the same transfer can both
          // observe no outcome and race to insert. ABORT would escape as a
          // SQLiteConstraintException and abort the window without checkpoint.
          // Re-read the winner and treat as duplicate instead.
          try {
            db.transferOutcomes().insert(TransferOutcomeEntity(
              channelId, intake.transferId, intake.manifestId, intake.documentId,
              trustedSender, intake.status, nowSecs, intake.expiresAt, null,
              intake.compressedSha256, intake.chunkCount))
          } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
          catch (_: android.database.SQLException) {
            db.transferOutcomes().byTransfer(channelId, intake.transferId)
              ?: throw IllegalStateException("completed transfer outcome missing")
          } catch (error: Exception) {
            // Non-constraint failures (e.g. storage full) must escape as
            // IOException so the window is retained, not checkpointed.
            if (error is kotlinx.coroutines.CancellationException) throw error
            val winner = runCatching { db.transferOutcomes().byTransfer(channelId, intake.transferId) }.getOrNull()
            if (winner == null) throw java.io.IOException("transfer outcome unavailable")
          }
        }
        queueAckIntent(channelId, trustedSender, intake, nowSecs, historical?.receivedAt ?: nowSecs)
      }
      // After the outcome is written down, which says who sent the article.
      if (link != null && historical == null && intake != null && intake.status != "rejected") {
        if (db.links().peer(channelId)?.app == true) link.library.arrived(intake.documentId)
        else if (intake.capturedAt > 0) link.library.sentAgain(intake.documentId, intake.capturedAt * 1000 + 999)
        link.library.applyWaiting()
      }
      activeGeneration()
      intake
    }
  }

  private suspend fun queueAckIntent(
    channelId: String,
    recipientDevicePubkey: String,
    intake: Intake,
    nowSecs: Long,
    receivedAt: Long = nowSecs,
  ) {
    require(intake.status in ackStatuses) { "invalid ACK status" }
    require(intake.expiresAt > nowSecs) { "cannot queue expired ACK" }
    val dao = db.ackIntents()
    val existing = dao.byTransfer(channelId, intake.transferId)
    val preferredStatus = if (intake.status == "rejected") "rejected"
      else if (existing?.status == "stored" || intake.status == "stored") "stored" else "duplicate"
    if (existing == null) {
      dao.insert(
        AckIntentEntity(
          channelId = channelId,
          transferId = intake.transferId,
          manifestId = intake.manifestId,
          documentId = intake.documentId,
          recipientDevicePubkey = recipientDevicePubkey,
          status = preferredStatus,
          receivedAt = receivedAt,
          expiresAt = intake.expiresAt,
          acceptedRelaysJson = "[]",
          attemptCount = 0,
          nextAttemptAt = null,
          completedAt = null,
          failedAt = null,
          lastErrorCode = null,
        ),
      )
      return
    }
    require(
      existing.manifestId == intake.manifestId && existing.documentId == intake.documentId &&
        existing.recipientDevicePubkey == recipientDevicePubkey,
    ) { "conflicting ACK intent" }
    // Called only for a newly authenticated wrapper, after the durable replay
    // ledger check. Never extend immutable expiry or reset lifetime attempts.
    require(existing.expiresAt == intake.expiresAt) { "conflicting ACK expiry" }
    dao.update(refreshAckOnDemand(existing.copy(status = preferredStatus), nowSecs * 1000))
  }

  private fun exactKeys(payload: JsonObject, required: Set<String>, optional: Set<String> = emptySet()) {
    require(payload.keys.containsAll(required)) { "missing message field" }
    require(payload.keys.all { it in required || it in optional }) { "unknown message field" }
    val numbers = setOf("capturedAt", "publishedAt", "expiresAt", "wordCount", "uncompressedBytes", "compressedBytes", "chunkCount", "index", "count")
    for ((key, value) in payload) {
      require(value is JsonPrimitive && if (key in numbers) !value.isString && value.longOrNull != null else value.isString) { "invalid field type" }
    }
  }

  private suspend fun requireStagingCapacity(transferId: String, additionalBytes: Int = 0) {
    val chunks = db.chunks()
    if ((!chunks.hasStagedTransfer(transferId) && chunks.stagedTransferCount() >= limits.transfers) ||
      // Adding up everything takes time. With this few pieces it cannot be too much.
      chunks.stagedChunkCount() * MAX_CHUNK_BYTES + additionalBytes > limits.totalBytes && chunks.stagedBytes() + additionalBytes > limits.totalBytes ||
      chunks.transferBytes(transferId) + additionalBytes > limits.transferBytes) throw StagingCapacityException()
  }

  private fun requiredString(payload: JsonObject, key: String, max: Int): String {
    val element = payload[key] ?: throw IllegalArgumentException("missing $key")
    require(element is JsonPrimitive && element.isString) { "invalid $key" }
    return element.content.also { require(it.length in 1..max) { "invalid $key" } }
  }

  private fun optionalString(payload: JsonObject, key: String, max: Int): String? {
    val element = payload[key] ?: return null
    require(element is JsonPrimitive && element.isString) { "invalid $key" }
    return element.content.also { require(it.length <= max) { "invalid $key" } }
  }

  private fun manifestIdentity(manifest: ManifestEntity): String {
    val canonical = buildJsonArray {
      add(ReaderCore.READER_PROTOCOL)
      add(manifest.transferId)
      add(manifest.documentId)
      add(manifest.compressedSha256)
      add(manifest.compressedBytes)
      add(manifest.chunkCount)
      add(manifest.senderDevicePubkey)
      add(manifest.recipientChannelPubkey)
      add(manifest.expiresAt)
    }.toString()
    return ReaderCore.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
  }

  private suspend fun handleManifest(
    payload: JsonObject,
    verifiedSenderPubkey: String,
    receiverPubkey: String,
  ): Intake? {
    val required = setOf(
      "protocol", "type", "transferId", "manifestId", "documentId", "title", "sourceType",
      "capturedAt", "mime", "compression", "wordCount", "uncompressedBytes", "compressedBytes",
      "compressedSha256", "documentSha256", "chunkCount", "senderDevicePubkey",
      "recipientChannelPubkey", "expiresAt",
    )
    val optional = setOf("sourceName", "sourceUrl", "author", "publishedAt", "language")
    exactKeys(payload, required, optional)
    require(payload["protocol"]?.jsonPrimitive?.content == ReaderCore.READER_PROTOCOL) { "wrong manifest protocol" }
    require(payload["type"]?.jsonPrimitive?.content == "manifest") { "wrong manifest type" }
    val nowSecs = System.currentTimeMillis() / 1000
    val transferId = requiredString(payload, "transferId", 32).also { require(hex16.matches(it)) { "invalid transferId" } }
    val manifestId = requiredString(payload, "manifestId", 64).also { require(hex32.matches(it)) { "invalid manifestId" } }
    val documentId = requiredString(payload, "documentId", 64).also { require(hex32.matches(it)) { "invalid documentId" } }
    val compressedSha256 = requiredString(payload, "compressedSha256", 64).also { require(hex32.matches(it)) { "invalid compressedSha256" } }
    val documentSha256 = requiredString(payload, "documentSha256", 64).also { require(hex32.matches(it)) { "invalid documentSha256" } }
    require(documentSha256 == documentId) { "document hash binding mismatch" }
    val sender = requiredString(payload, "senderDevicePubkey", 64).also { require(hex32.matches(it)) { "invalid sender key" } }
    val recipient = requiredString(payload, "recipientChannelPubkey", 64).also { require(hex32.matches(it)) { "invalid recipient key" } }
    require(sender == verifiedSenderPubkey && recipient == receiverPubkey) { "manifest endpoint binding mismatch" }
    val title = requiredString(payload, "title", ReaderCore.MAX_TITLE_LEN)
    val sourceType = requiredString(payload, "sourceType", 32).also { require(it in SOURCE_TYPES) { "invalid source type" } }
    val capturedAt = payload["capturedAt"]!!.jsonPrimitive.long
    val expiresAt = payload["expiresAt"]!!.jsonPrimitive.long
    if (capturedAt > nowSecs + 60 || capturedAt < nowSecs - 8L * 86400) throw ClockRefusalException("manifest timestamp out of range")
    if (expiresAt <= nowSecs) throw ClockRefusalException("manifest expired")
    require(expiresAt <= capturedAt + 7L * 86400 + 60) { "manifest overlong" }
    require(payload["mime"]!!.jsonPrimitive.content == "text/markdown") { "unsupported MIME type" }
    require(payload["compression"]!!.jsonPrimitive.content == "gzip") { "unsupported compression" }
    val wordCount = payload["wordCount"]!!.jsonPrimitive.int
    val uncompressedBytes = payload["uncompressedBytes"]!!.jsonPrimitive.int
    val compressedBytes = payload["compressedBytes"]!!.jsonPrimitive.int
    val chunkCount = payload["chunkCount"]!!.jsonPrimitive.int
    require(wordCount >= 0) { "invalid word count" }
    require(uncompressedBytes in 1..ReaderCore.MAX_EXPANDED_BYTES) { "invalid expanded size" }
    val sourceUrl = optionalString(payload, "sourceUrl", ReaderCore.MAX_URL_LEN)
    ReaderCore.checkLimits(compressedBytes, uncompressedBytes, title.length, sourceUrl?.length ?: 0, chunkCount)
    val manifest = ManifestEntity(
      transferId = transferId,
      manifestId = manifestId,
      documentId = documentId,
      title = title,
      sourceType = sourceType,
      sourceName = optionalString(payload, "sourceName", 200),
      sourceUrl = sourceUrl,
      author = optionalString(payload, "author", 300),
      publishedAt = payload["publishedAt"]?.jsonPrimitive?.long,
      capturedAt = capturedAt,
      language = optionalString(payload, "language", 16),
      mime = "text/markdown",
      compression = "gzip",
      wordCount = wordCount,
      uncompressedBytes = uncompressedBytes,
      compressedBytes = compressedBytes,
      compressedSha256 = compressedSha256,
      documentSha256 = documentSha256,
      chunkCount = chunkCount,
      senderDevicePubkey = sender,
      recipientChannelPubkey = recipient,
      expiresAt = expiresAt,
      receivedAt = System.currentTimeMillis(),
    )
    require(manifestIdentity(manifest) == manifestId) { "manifest identity mismatch" }
    requireStagingCapacity(transferId)
    val existing = db.manifests().byTransfer(transferId)
    if (existing != null) {
      require(existing.copy(receivedAt = manifest.receivedAt) == manifest) { "conflicting manifest" }
    } else {
      require(db.manifests().insert(manifest) != -1L) { "manifest insert conflict" }
    }
    if (db.documents().exists(documentId)) {
      db.withTransaction {
        db.chunks().clearTransfer(transferId)
        db.manifests().clearTransfer(transferId)
        returnToInbox(manifest)
      }
      return Intake(transferId, documentId, manifestId, "duplicate", expiresAt, compressedSha256, chunkCount, capturedAt)
    }
    deletedHere(manifest)?.let { return it }
    val chunks = db.chunks().forTransfer(transferId)
    return if (chunks.size == chunkCount) assemble(manifest, chunks.sortedBy { it.index }) else null
  }

  private suspend fun handleChunk(payload: JsonObject): Intake? {
    val required = setOf(
      "protocol", "type", "transferId", "manifestId", "documentId", "compressedSha256",
      "index", "count", "dataBase64", "expiresAt",
    )
    exactKeys(payload, required)
    require(payload["protocol"]?.jsonPrimitive?.content == ReaderCore.READER_PROTOCOL && payload["type"]?.jsonPrimitive?.content == "chunk") {
      "wrong chunk protocol or type"
    }
    val transferId = requiredString(payload, "transferId", 32).also { require(hex16.matches(it)) { "invalid transferId" } }
    val manifestId = requiredString(payload, "manifestId", 64).also { require(hex32.matches(it)) { "invalid manifestId" } }
    val documentId = requiredString(payload, "documentId", 64).also { require(hex32.matches(it)) { "invalid documentId" } }
    val compressedSha256 = requiredString(payload, "compressedSha256", 64).also { require(hex32.matches(it)) { "invalid compressedSha256" } }
    val index = payload["index"]!!.jsonPrimitive.int
    val count = payload["count"]!!.jsonPrimitive.int
    val expiresAtSecs = payload["expiresAt"]!!.jsonPrimitive.long
    val nowSecs = System.currentTimeMillis() / 1000
    require(count in 1..ReaderCore.MAX_CHUNKS && index in 0 until count) { "invalid chunk position" }
    if (expiresAtSecs <= nowSecs || expiresAtSecs > nowSecs + 7L * 86400 + 60) throw ClockRefusalException("chunk expired or overlong")
    val data = requiredString(payload, "dataBase64", 200000)
    val decoded = runCatching { Base64.getDecoder().decode(data) }
      .getOrElse { throw IllegalArgumentException("invalid chunk base64") }
    require(decoded.isNotEmpty() && decoded.size <= MAX_CHUNK_BYTES) { "invalid chunk size" }
    val chunk = ChunkEntity(
      transferId = transferId,
      index = index,
      manifestId = manifestId,
      documentId = documentId,
      compressedSha256 = compressedSha256,
      count = count,
      bytesB64 = data,
      receivedAt = System.currentTimeMillis(),
      expiresAt = expiresAtSecs * 1000,
    )
    db.chunks().byIndex(transferId, index)?.let { existing ->
      require(existing == chunk.copy(receivedAt = existing.receivedAt)) { "conflicting duplicate chunk" }
      return null
    }
    db.chunks().first(transferId)?.let { first ->
      require(
        first.manifestId == manifestId && first.documentId == documentId &&
          first.compressedSha256 == compressedSha256 && first.count == count && first.expiresAt == chunk.expiresAt,
      ) { "conflicting chunk set" }
    }
    requireStagingCapacity(transferId, decoded.size)
    db.chunks().insert(chunk)
    val manifest = db.manifests().byTransfer(transferId) ?: return null
    return if (db.chunks().count(transferId) == manifest.chunkCount) assemble(manifest, db.chunks().forTransfer(transferId)) else null
  }

  /** Saving an article again asks for it again, unless it was put away after that. */
  private suspend fun returnToInbox(manifest: ManifestEntity) {
    // Another phone passes on what it has. Where the article belongs is for the two to compare, not a new wish.
    if (db.links().appOf(manifest.senderDevicePubkey, manifest.recipientChannelPubkey)) return
    db.documents().returnToInbox(manifest.documentId, manifest.capturedAt * 1000 + 999, System.currentTimeMillis())
  }

  /**
   * The text the sender announced, proven by its hash. Runtimes clean text and count words slightly
   * differently, so neither is a reason to refuse an article whose hash is right.
   */
  private fun content(manifest: ManifestEntity, chunks: List<ChunkEntity>): String {
    require(chunks.size == manifest.chunkCount) { "incomplete chunk set" }
    require(chunks.map { it.index } == (0 until manifest.chunkCount).toList()) { "chunk index gap" }
    require(chunks.all {
      it.transferId == manifest.transferId && it.manifestId == manifest.manifestId &&
        it.documentId == manifest.documentId && it.compressedSha256 == manifest.compressedSha256 &&
        it.count == manifest.chunkCount && it.expiresAt == manifest.expiresAt * 1000
    }) { "chunk manifest binding mismatch" }
    val compressed = ByteArrayOutputStream()
    var compressedTotal = 0
    for (chunk in chunks) {
      val bytes = Base64.getDecoder().decode(chunk.bytesB64)
      compressedTotal += bytes.size
      require(compressedTotal <= ReaderCore.MAX_COMPRESSED_BYTES) { "compressed overflow" }
      compressed.write(bytes)
    }
    val gzipBytes = compressed.toByteArray()
    require(gzipBytes.size == manifest.compressedBytes) { "compressed size mismatch" }
    require(ReaderCore.sha256Hex(gzipBytes) == manifest.compressedSha256) { "compressed hash mismatch" }
    val canonicalBytes = ReaderGzip.decode(gzipBytes)
    require(canonicalBytes.size == manifest.uncompressedBytes) { "expanded size mismatch" }
    val canonical = Charsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
      .decode(ByteBuffer.wrap(canonicalBytes))
      .toString()
    require(ReaderCore.documentId(canonical) == manifest.documentId) { "document hash mismatch" }
    return canonical
  }

  /** Another phone still had an article that was deleted here. It gets its receipt, and nothing is stored. */
  private suspend fun deletedHere(manifest: ManifestEntity): Intake? {
    if (link?.library?.deleted(manifest.documentId) != true ||
      !db.links().appOf(manifest.senderDevicePubkey, manifest.recipientChannelPubkey)) return null
    db.chunks().clearTransfer(manifest.transferId)
    db.manifests().clearTransfer(manifest.transferId)
    return Intake(manifest.transferId, manifest.documentId, manifest.manifestId, "duplicate", manifest.expiresAt,
      manifest.compressedSha256, manifest.chunkCount)
  }

  private suspend fun assemble(manifest: ManifestEntity, chunks: List<ChunkEntity>): Intake {
    if (db.documents().exists(manifest.documentId)) {
      db.withTransaction {
        db.chunks().clearTransfer(manifest.transferId)
        db.manifests().clearTransfer(manifest.transferId)
        returnToInbox(manifest)
      }
      return Intake(manifest.transferId, manifest.documentId, manifest.manifestId, "duplicate", manifest.expiresAt,
        manifest.compressedSha256, manifest.chunkCount, manifest.capturedAt)
    }
    deletedHere(manifest)?.let { return it }
    val canonical = try { content(manifest, chunks) }
    catch (error: IllegalArgumentException) { throw BrokenTransferException(error.message ?: "broken transfer") }
    catch (_: java.nio.charset.CharacterCodingException) { throw BrokenTransferException("content is not UTF-8") }
    val nowMillis = System.currentTimeMillis()
    val document = DocumentEntity(
      documentId = manifest.documentId,
      title = manifest.title,
      sourceType = manifest.sourceType,
      sourceName = manifest.sourceName,
      sourceUrl = manifest.sourceUrl,
      author = manifest.author,
      publishedAt = plausiblePublishedMillis(manifest.publishedAt, nowMillis),
      capturedAt = manifest.capturedAt * 1000,
      language = manifest.language,
      canonicalMarkdown = canonical,
      wordCount = ReaderCore.effectiveWords(canonical),
      parserVersion = 2,
      state = "unread",
      progressBlockId = null,
      progressCharOffset = 0,
      progressFraction = 0f,
      lastOpenedAt = 0L,
      createdAt = nowMillis,
      updatedAt = nowMillis,
    )
    db.withTransaction {
      val inserted = db.insertDocument(document)
      require(inserted != -1L || db.documents().exists(manifest.documentId)) { "document commit failed" }
      db.chunks().clearTransfer(manifest.transferId)
      db.manifests().clearTransfer(manifest.transferId)
    }
    return Intake(manifest.transferId, manifest.documentId, manifest.manifestId, "stored", manifest.expiresAt,
      manifest.compressedSha256, manifest.chunkCount, manifest.capturedAt)
  }

  /** Encrypted endpoint-bound ACK, emitted only after durable document presence. */
  fun buildAck(intake: Intake, senderDevicePubkey: String, channelSeckey: ByteArray): NostrEvent {
    val now = System.currentTimeMillis() / 1000
    return buildAck(
      AckIntentEntity(
        channelId = "direct",
        transferId = intake.transferId,
        manifestId = intake.manifestId,
        documentId = intake.documentId,
        recipientDevicePubkey = senderDevicePubkey,
        status = intake.status,
        receivedAt = now,
        expiresAt = minOf(intake.expiresAt, now + ReaderCore.TRANSPORT_TTL_DAYS * 86400L),
        acceptedRelaysJson = "[]",
        attemptCount = 0,
        nextAttemptAt = null,
        completedAt = null,
        failedAt = null,
        lastErrorCode = null,
      ),
      channelSeckey,
    )
  }

  /** Build a fresh NIP-59 wrapper around one stable durable ACK intent. */
  fun buildAck(intent: AckIntentEntity, channelSeckey: ByteArray): NostrEvent {
    val senderDevicePubkey = intent.recipientDevicePubkey
    require(hex32.matches(senderDevicePubkey)) { "invalid ACK recipient" }
    require(intent.status in ackStatuses) { "invalid ACK status" }
    val channelPubkey = Secp256k1.bytesToHex(Secp256k1.getPublicKey(channelSeckey))
    val now = System.currentTimeMillis() / 1000
    require(intent.receivedAt <= now + 60 && intent.expiresAt > now) { "ACK intent expired or in future" }
    val payload = buildJsonObject {
      put("protocol", ReaderCore.READER_PROTOCOL)
      put("type", "ack")
      put("transferId", intent.transferId)
      put("documentId", intent.documentId)
      put("manifestId", intent.manifestId)
      put("contentHash", intent.documentId)
      put("senderChannelPubkey", channelPubkey)
      put("recipientDevicePubkey", senderDevicePubkey)
      put("status", intent.status)
      if (intent.status == "rejected") put("reasonCode", ACK_REJECTION_REASON)
      put("receivedAt", intent.receivedAt)
      put("expiresAt", intent.expiresAt)
    }.toString()
    return NostrCodec.sealAndWrap(channelSeckey, senderDevicePubkey, payload).second
  }

  internal companion object {
    private const val MAX_CHUNK_BYTES = 64L * 1024
    val SOURCE_TYPES = setOf(
      "web", "chatgpt", "claude", "gemini", "perplexity", "notebook", "grok", "substack", "x", "selection",
      "android-share", "android-process-text", "file", "mac-share", "mac-quick-action",
    )
  }
}
