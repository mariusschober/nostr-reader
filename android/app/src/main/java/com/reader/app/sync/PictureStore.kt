package com.reader.app.sync

import android.content.Context
import android.net.ConnectivityManager
import com.reader.app.data.PictureEntity
import com.reader.app.data.PicturePackEntity
import com.reader.app.data.ReaderDb
import com.reader.app.nostr.*
import com.reader.app.prefs.PictureLoading
import com.reader.app.prefs.Prefs
import com.reader.app.security.KeystoreWrap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * The pictures of the saved articles: small files beside the database. They come encrypted from the
 * same relays as the text, or are made here for a page this phone saved itself.
 */
class PictureStore(
  private val db: ReaderDb, private val root: File,
  private val query: suspend (relay: String, author: String, names: List<String>, channelId: String) -> List<NostrEvent>,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val dao = db.pictures()
  private val fetching = Mutex()

  fun file(documentId: String, src: String): File = File(File(root, documentId), src)

  suspend fun keep(documentId: String, src: String, mime: String, width: Int, height: Int, data: ByteArray) {
    withContext(Dispatchers.IO) {
      val target = file(documentId, src)
      target.parentFile!!.mkdirs()
      // Written aside first, so that a file with its final name is always whole.
      val part = File(target.parentFile, "$src.part")
      part.writeBytes(data)
      check(part.renameTo(target)) { "picture could not be stored" }
    }
    dao.put(PictureEntity(documentId, src, mime, width, height, true, clock()))
  }

  /** Everything announced that has not been fetched yet, the newest article first. */
  suspend fun fetchDue() = fetching.withLock { for (pack in dao.duePacks(clock())) fetch(pack) }

  /** The pictures of an article that is being opened, without waiting for their turn. */
  suspend fun fetchFor(documentId: String) = fetching.withLock { for (pack in dao.packsOf(documentId, clock() / 1000)) fetch(pack) }

  private suspend fun fetch(pack: PicturePackEntity) {
    val channel = db.channels().byId(pack.channelId)
    val relays = channel?.let { Json.parseToJsonElement(it.relaysJson).jsonArray.map { relay -> relay.jsonPrimitive.content } }.orEmpty()
    val message = runCatching { Reader3.pictures(Json.parseToJsonElement(pack.message), relays, pack.receivedAt / 1000) }.getOrNull()
    if (message == null) { dao.dropPack(pack.packId); return }
    dao.tried(pack.packId, clock() + ackRetryDelayMillis(pack.attempts + 1, pack.packId))
    val slices = arrayOfNulls<ByteArray>(message.slices)
    for (relay in message.relays) {
      val missing = slices.indices.filter { slices[it] == null }
      if (missing.isEmpty()) break
      // A few at a time: one answer must stay below what a relay connection may bring.
      for (batch in missing.chunked(16)) {
        val names = batch.associateBy { "${message.packId}:$it" }
        val events = try { query(relay, message.author, names.keys.toList(), pack.channelId) }
          catch (error: CancellationException) { throw error } catch (_: Exception) { break }
        for (event in events) {
          val index = names[event.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1)] ?: continue
          if (slices[index] == null) slices[index] = withContext(Dispatchers.Default) { slice(event, message, index) }
        }
      }
    }
    if (slices.any { it == null }) return
    val plain = withContext(Dispatchers.Default) {
      val all = ByteArrayOutputStream(message.blob.ciphertextBytes).also { out -> slices.forEach { out.write(it!!) } }.toByteArray()
      runCatching { BlossomBlob.decrypt(all, message.blob) }.getOrNull()
    }
    // Complete and still not what was announced: no other relay has a better copy of signed parts.
    if (plain == null) { dao.dropPack(pack.packId); dao.dropUnfulfilled(); return }
    for (item in message.items) keep(pack.documentId, item.src, item.mime, item.width, item.height, plain.copyOfRange(item.offset, item.offset + item.bytes))
    dao.dropPack(pack.packId)
  }

  private fun slice(event: NostrEvent, message: Reader3.Pictures, index: Int): ByteArray? {
    if (event.kind != Reader3.PICTURE_KIND || event.pubkey != message.author || !NostrCodec.verifyEvent(event)) return null
    val expected = if (index < message.slices - 1) Reader3.SLICE_BYTES else message.blob.ciphertextBytes - index * Reader3.SLICE_BYTES
    return runCatching { Base64.getDecoder().decode(event.content) }.getOrNull()?.takeIf { it.size == expected }
  }

  suspend fun drop(documentId: String) {
    dao.drop(documentId)
    dao.dropPacksOf(documentId)
    withContext(Dispatchers.IO) { File(root, documentId).deleteRecursively() }
  }

  /** Pictures can come before their article. After eight days it is not coming any more. */
  suspend fun tidy() {
    dao.purgePacks(clock() / 1000)
    dao.dropUnfulfilled()
    for (id in dao.orphans(clock() - 8 * 86_400_000L)) drop(id)
  }

  companion object {
    fun of(context: Context, db: ReaderDb, relays: RelayClient): PictureStore {
      val keys = KeystoreWrap(context)
      return PictureStore(db, File(context.filesDir, "pictures"), { relay, author, names, channelId ->
        val key = runCatching { keys.openChannelKey(channelId) }.getOrNull()
        runInterruptible(Dispatchers.IO) { relays.byName(relay, author, Reader3.PICTURE_KIND, names, 30, key) }
      })
    }

    /** Whether the reader's setting and the present connection allow pictures. */
    suspend fun allowed(context: Context): Boolean = allowed(context, Prefs(context).load().pictures)

    fun allowed(context: Context, setting: PictureLoading): Boolean = when (setting) {
      PictureLoading.NEVER -> false
      PictureLoading.ALWAYS -> true
      PictureLoading.WIFI -> context.getSystemService(ConnectivityManager::class.java)?.let { it.activeNetwork != null && !it.isActiveNetworkMetered } == true
    }
  }
}
