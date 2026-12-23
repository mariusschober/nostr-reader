package com.reader.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reader.app.data.ReaderDb
import com.reader.app.sync.Ingest
import com.reader.app.sync.ShareQueue
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareQueueInstrumentedTest {
  private lateinit var context: Context
  private lateinit var db: ReaderDb
  private lateinit var queue: ShareQueue
  private val folder get() = File(context.filesDir, "pending-shares")

  @Before fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    folder.deleteRecursively()
    queue = ShareQueue(context, db)
  }

  @After fun tearDown() { db.close(); folder.deleteRecursively() }

  private fun text(value: String, subject: String? = null, html: Boolean = false) = Ingest.SharedContent(value, subject, html, "android-share")

  @Test fun everyShareWaitsForItsOwnAnswer() = runBlocking {
    val first = queue.add(text("One note that someone shared"))
    val second = queue.add(text("https://example.com/story", "A story"))
    val third = queue.add(text("Something unwanted"))
    // A second queue stands for the app after a restart.
    val later = ShareQueue(context, db)
    assertEquals(listOf(first, second, third), later.waiting().first().map { it.shareId })
    assertTrue(db.documents().inbox().isEmpty())

    val note = later.import(first) as Ingest.Saved.Article
    assertEquals("Added to Reader", note.message)
    assertNull("a second tap does nothing", later.import(first))
    val link = later.import(second) as Ingest.Saved.Link
    assertEquals("https://example.com/story", db.captureRequests().byId(link.requestId)!!.originalUrl)
    later.discard(third)
    assertTrue(later.waiting().first().isEmpty())
    assertEquals(0, folder.list()!!.size)
    assertEquals(listOf(note.documentId), db.documents().inbox().map { it.documentId })
  }

  @Test fun anAcceptedShareIsFinishedAfterAnInterruption() = runBlocking {
    val id = queue.add(text("A note that was accepted just before the app was closed"))
    db.pendingShares().setAccepted(id, true)
    assertTrue(queue.waiting().first().isEmpty())
    assertEquals(1, queue.resume().size)
    assertEquals(1, db.documents().inbox().size)
    assertTrue(queue.resume().isEmpty())
  }

  @Test fun aShareThatCannotBeReadStaysInTheQueue() = runBlocking {
    val id = queue.add(text("Some words"))
    folder.listFiles()!!.forEach { it.delete() }
    try { queue.import(id); fail() } catch (_: Exception) { }
    assertEquals(id, queue.waiting().first().single().shareId)
  }

  @Test fun savingAnArchivedArticleAgainBringsItBack() = runBlocking {
    val words = text("An article worth keeping")
    val id = (queue.import(queue.add(words)) as Ingest.Saved.Article).documentId
    assertEquals("Already in your Inbox.", queue.import(queue.add(words))!!.message)
    db.documents().setList(id, "archived", System.currentTimeMillis())
    assertEquals("Already in Reader. Moved back to Inbox.", queue.import(queue.add(words))!!.message)
    assertEquals(listOf(id), db.documents().inbox().map { it.documentId })
  }

  @Test fun htmlKeepsTheSubjectAsItsTitle() = runBlocking {
    val saved = queue.import(queue.add(text("<p>${"Many words. ".repeat(30)}</p>", "The title", html = true))) as Ingest.Saved.Article
    assertEquals("The title", db.documents().byId(saved.documentId)!!.title)
  }

  @Test fun intentsWithFilesAndMislabelledTextAreUnderstood() {
    val file = Uri.parse("content://other.app/notes.md")
    val stream = Ingest.handleIntentText(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, file))!!
    assertEquals(file, stream.stream)
    val own = Uri.fromFile(File(context.filesDir, "anything"))
    assertNull(Ingest.handleIntentText(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, own)))
    val bare = Ingest.handleIntentText(Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_TEXT, "https://example.com/a"))!!
    assertFalse(bare.isHtml)
  }
}
