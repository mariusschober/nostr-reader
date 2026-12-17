package com.reader.app.data

import androidx.room.withTransaction
import com.reader.app.core.ReaderCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class BackupDocument(
  val documentId: String,
  val title: String,
  val sourceType: String,
  val sourceName: String? = null,
  val sourceUrl: String? = null,
  val author: String? = null,
  val publishedAt: Long? = null,
  val capturedAt: Long,
  val language: String? = null,
  val canonicalMarkdown: String,
  val wordCount: Int,
  val parserVersion: Int = 2,
  val state: String = "unread",
  val list: String = "inbox",
  val progressBlockId: String? = null,
  val progressCharOffset: Int = 0,
  val progressFraction: Float = 0f,
  val lastOpenedAt: Long = 0L,
  val createdAt: Long,
  val updatedAt: Long,
  val finishedAt: Long? = null,
)

@Serializable
data class BackupPayload(
  val version: Int = 1,
  val exportedAt: Long,
  val documents: List<BackupDocument>,
  val highlights: List<HighlightEntity>,
)

data class RestoreSummary(
  val documentsRestored: Int,
  val documentsSkipped: Int,
  val highlightsRestored: Int,
  val highlightsSkipped: Int,
)

/**
 * Passphrase-encrypted, restorable library backup (.readerbackup).
 * Format: "RDBK" (4B) || version=1 (1B) || salt (16B) || nonce (12B) || AES-256-GCM(gzip(json)).
 * Never includes Nostr pairing or channel private keys.
 */
object LibraryBackup {
  private val MAGIC = byteArrayOf('R'.code.toByte(), 'D'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
  private const val FORMAT_VERSION: Byte = 1
  private const val SALT_BYTES = 16
  private const val NONCE_BYTES = 12
  private const val PBKDF2_ITERATIONS = 200_000
  private const val MIN_PASSPHRASE_LENGTH = 8
  private const val MAX_RESTORE_BYTES = 128 * 1024 * 1024
  private val random = SecureRandom()
  private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

  private fun gzipCompress(input: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(input) }
    return out.toByteArray()
  }

  private fun gzipDecompress(input: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPInputStream(ByteArrayInputStream(input)).use { gz ->
      val buf = ByteArray(32768)
      var total = 0
      while (true) {
        val n = gz.read(buf)
        if (n <= 0) break
        total += n
        require(total <= MAX_RESTORE_BYTES) { "Backup exceeds maximum restore size" }
        out.write(buf, 0, n)
      }
    }
    return out.toByteArray()
  }

  private fun deriveKey(passphrase: CharArray, salt: ByteArray): SecretKeySpec {
    require(passphrase.size >= MIN_PASSPHRASE_LENGTH) { "Passphrase must be at least $MIN_PASSPHRASE_LENGTH characters" }
    val spec = PBEKeySpec(passphrase, salt, PBKDF2_ITERATIONS, 256)
    return try {
      val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
      SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    } finally {
      spec.clearPassword()
    }
  }

  fun encryptPayload(payload: BackupPayload, passphrase: CharArray): ByteArray {
    val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
    val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
    val key = deriveKey(passphrase, salt)
    val header = MAGIC + byteArrayOf(FORMAT_VERSION) + salt
    val compressed = gzipCompress(json.encodeToString(BackupPayload.serializer(), payload).toByteArray(Charsets.UTF_8))
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
    cipher.updateAAD(header)
    val ciphertext = cipher.doFinal(compressed)
    return ByteArrayOutputStream(header.size + nonce.size + ciphertext.size).apply {
      write(header)
      write(nonce)
      write(ciphertext)
    }.toByteArray()
  }

  fun decryptPayload(bytes: ByteArray, passphrase: CharArray): BackupPayload {
    val headerLen = MAGIC.size + 1 + SALT_BYTES
    require(bytes.size > headerLen + NONCE_BYTES + 16) { "Invalid or truncated backup file" }
    require(bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "Not a Reader backup file" }
    require(bytes[MAGIC.size] == FORMAT_VERSION) { "Unsupported backup format version" }
    val header = bytes.copyOfRange(0, headerLen)
    val salt = bytes.copyOfRange(MAGIC.size + 1, headerLen)
    val nonce = bytes.copyOfRange(headerLen, headerLen + NONCE_BYTES)
    val ciphertext = bytes.copyOfRange(headerLen + NONCE_BYTES, bytes.size)
    val key = deriveKey(passphrase, salt)
    val compressed = try {
      val cipher = Cipher.getInstance("AES/GCM/NoPadding")
      cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
      cipher.updateAAD(header)
      cipher.doFinal(ciphertext)
    } catch (_: AEADBadTagException) {
      throw IllegalArgumentException("Wrong passphrase or corrupted backup")
    }
    val plaintext = gzipDecompress(compressed).toString(Charsets.UTF_8)
    val decoded = json.decodeFromString(BackupPayload.serializer(), plaintext)
    require(decoded.version == 1) { "Unsupported backup payload version" }
    return decoded
  }

  suspend fun exportEncrypted(db: ReaderDb, passphrase: CharArray): ByteArray = withContext(Dispatchers.IO) {
    val summaries = db.documents().observeSummaries().first()
    val docs = buildList {
      for (summary in summaries) {
        val meta = db.documents().observeMetadata(summary.documentId).first() ?: continue
        val partCount = db.documents().contentPartCount(meta.documentId)
        val markdown = if (partCount > 0) {
          buildString {
            for (part in 0 until partCount) {
              append(db.documents().contentPart(meta.documentId, part).orEmpty())
            }
          }
        } else {
          meta.canonicalMarkdown
        }
        add(
          BackupDocument(
            documentId = meta.documentId,
            title = meta.title,
            sourceType = meta.sourceType,
            sourceName = meta.sourceName,
            sourceUrl = meta.sourceUrl,
            author = meta.author,
            publishedAt = meta.publishedAt,
            capturedAt = meta.capturedAt,
            language = meta.language,
            canonicalMarkdown = markdown,
            wordCount = meta.wordCount,
            parserVersion = meta.parserVersion,
            state = meta.state,
            list = meta.list,
            progressBlockId = meta.progressBlockId,
            progressCharOffset = meta.progressCharOffset,
            progressFraction = meta.progressFraction,
            lastOpenedAt = meta.lastOpenedAt,
            createdAt = meta.createdAt,
            updatedAt = meta.updatedAt,
            finishedAt = meta.finishedAt,
          ),
        )
      }
    }
    val highlights = mutableListOf<HighlightEntity>()
    var offset = 0
    while (true) {
      val page = db.highlights().exportPage(100, offset)
      if (page.isEmpty()) break
      highlights += page
      offset += page.size
    }
    encryptPayload(BackupPayload(version = 1, exportedAt = System.currentTimeMillis(), documents = docs, highlights = highlights), passphrase)
  }

  suspend fun importEncrypted(db: ReaderDb, bytes: ByteArray, passphrase: CharArray): RestoreSummary = withContext(Dispatchers.IO) {
    val payload = decryptPayload(bytes, passphrase)
    var docsRestored = 0
    var docsSkipped = 0
    var highlightsRestored = 0
    var highlightsSkipped = 0
    db.withTransaction {
      for (doc in payload.documents) {
        val canonical = ReaderCore.canonicalize(doc.canonicalMarkdown)
        val verifiedId = ReaderCore.documentId(canonical)
        if (db.documents().exists(verifiedId)) {
          docsSkipped++
          continue
        }
        db.insertDocumentIndexed(
          DocumentEntity(
            documentId = verifiedId,
            title = doc.title.take(500),
            sourceType = doc.sourceType.take(32),
            sourceName = doc.sourceName?.take(200),
            sourceUrl = doc.sourceUrl?.take(2048),
            author = doc.author?.take(300),
            publishedAt = doc.publishedAt,
            capturedAt = doc.capturedAt,
            language = doc.language?.take(16),
            canonicalMarkdown = canonical,
            wordCount = ReaderCore.wordCount(canonical),
            parserVersion = doc.parserVersion,
            state = doc.state,
            list = doc.list.takeIf { it in setOf("inbox", "priority", "later", "archived") } ?: "inbox",
            progressBlockId = doc.progressBlockId,
            progressCharOffset = doc.progressCharOffset.coerceAtLeast(0),
            progressFraction = doc.progressFraction.coerceIn(0f, 1f),
            lastOpenedAt = doc.lastOpenedAt,
            createdAt = doc.createdAt,
            updatedAt = doc.updatedAt,
            finishedAt = doc.finishedAt,
          ),
        )
        docsRestored++
      }
      for (quote in payload.highlights) {
        if (db.highlights().byId(quote.id) != null ||
          db.highlights().byRange(quote.documentId, quote.projectionVersion, quote.startBlockId, quote.startOffset, quote.endBlockId, quote.endOffset) != null
        ) {
          highlightsSkipped++
          continue
        }
        db.highlights().insert(quote)
        highlightsRestored++
      }
    }
    RestoreSummary(docsRestored, docsSkipped, highlightsRestored, highlightsSkipped)
  }
}
