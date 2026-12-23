package com.reader.app.sync

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import com.reader.app.core.BoundedText
import com.reader.app.data.ReaderDb
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Something another app shared, kept until the reader has said yes or no. Any app can
 * send a share, so nothing enters the library without that answer; but nothing gets
 * lost either because the screen turned, a second share arrived, or Android closed the app.
 */
@Entity(tableName = "pending_shares")
data class PendingShareEntity(
  @PrimaryKey(autoGenerate = true) val shareId: Long = 0,
  /** The first characters, for the question. */
  val preview: String,
  val subject: String?,
  val isHtml: Boolean,
  val sourceType: String,
  /** The text itself lies in a private file; a database row has a size limit. */
  val fileName: String,
  /** The reader said yes, and the import has not finished yet. */
  val accepted: Boolean = false,
  val receivedAt: Long,
)

@Dao
interface PendingShareDao {
  @Insert suspend fun insert(share: PendingShareEntity): Long

  @Query("SELECT * FROM pending_shares WHERE accepted = 0 ORDER BY shareId")
  fun observeWaiting(): Flow<List<PendingShareEntity>>

  @Query("SELECT * FROM pending_shares WHERE accepted = 1 ORDER BY shareId")
  suspend fun accepted(): List<PendingShareEntity>

  @Query("SELECT * FROM pending_shares WHERE shareId = :id")
  suspend fun byId(id: Long): PendingShareEntity?

  @Query("SELECT fileName FROM pending_shares")
  suspend fun fileNames(): List<String>

  @Query("UPDATE pending_shares SET accepted = :accepted WHERE shareId = :id")
  suspend fun setAccepted(id: Long, accepted: Boolean): Int

  @Query("DELETE FROM pending_shares WHERE shareId = :id")
  suspend fun delete(id: Long)
}

class ShareQueue(private val context: Context, private val db: ReaderDb = ReaderDb.get(context)) {
  private val shares get() = db.pendingShares()
  private val folder get() = File(context.filesDir, "pending-shares").apply { mkdirs() }

  fun waiting(): Flow<List<PendingShareEntity>> = shares.observeWaiting()

  /** Keeps the share. For a file this must run while the app that shared it still grants access. */
  suspend fun add(shared: Ingest.SharedContent): Long = withContext(Dispatchers.IO) {
    val stream = shared.stream
    val text = if (stream == null) shared.text else
      context.contentResolver.openInputStream(stream)?.use { BoundedText.readUtf8(it) } ?: throw IllegalArgumentException("Unreadable file")
    require(text.isNotBlank()) { "The shared file is empty" }
    BoundedText.requireSize(text)
    val name = if (stream == null) null else displayName(stream)
    val html = shared.isHtml || name != null && isHtmlFile(name, context.contentResolver.getType(stream!!))
    val file = File.createTempFile("share-", ".txt", folder)
    try {
      file.writeText(text)
      shares.insert(PendingShareEntity(
        preview = if (html) "" else text.trimStart().take(240),
        subject = shared.subject?.trim()?.ifBlank { null } ?: name,
        isHtml = html, sourceType = shared.sourceType, fileName = file.name,
        receivedAt = System.currentTimeMillis(),
      ))
    } catch (error: Throwable) { file.delete(); throw error }
  }

  suspend fun discard(id: Long) = withContext(Dispatchers.IO) { lock.withLock { remove(shares.byId(id)) } }

  /** The reader said yes. Returns null when another call has already done it. */
  suspend fun import(id: Long): Ingest.Saved? = withContext(Dispatchers.IO) {
    lock.withLock {
      if (shares.setAccepted(id, true) != 1) return@withLock null
      val share = shares.byId(id) ?: return@withLock null
      try {
        val text = File(folder, share.fileName).readText()
        Ingest.save(context, Ingest.SharedContent(text, share.subject, share.isHtml, share.sourceType), db).also { remove(share) }
      } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
          // Ask again rather than drop it; the reader can still say no.
          shares.setAccepted(id, false)
          throw error
        }
    }
  }

  /** After a restart: finish what was accepted, and clear files that belong to nothing. */
  suspend fun resume(): List<Ingest.Saved> = withContext(Dispatchers.IO) {
    val known = shares.fileNames().toSet()
    val old = System.currentTimeMillis() - 60_000
    folder.listFiles()?.filter { it.name !in known && it.lastModified() < old }?.forEach { it.delete() }
    shares.accepted().mapNotNull { runCatching { import(it.shareId) }.getOrNull() }
  }

  private suspend fun remove(share: PendingShareEntity?) {
    if (share == null) return
    shares.delete(share.shareId)
    File(folder, share.fileName).delete()
  }

  private fun displayName(uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
      if (it.moveToFirst()) it.getString(0) else null
    }
  }.getOrNull()?.substringAfterLast('/')?.take(200)

  private companion object {
    val lock = Mutex()
    fun isHtmlFile(name: String, type: String?) =
      type == "text/html" || name.endsWith(".html", true) || name.endsWith(".htm", true)
  }
}
