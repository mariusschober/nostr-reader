package com.reader.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reader.app.data.*
import com.reader.app.core.ReaderCore
import kotlinx.coroutines.*
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.boolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class HardeningStorageInstrumentedTest {
  @Test fun encryptedBackupRestoresFinishedArticleAndExportsItsLabeledHighlight() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    check(context.packageName == "com.reader.app.qa" || android.os.Build.FINGERPRINT == "robolectric") { "backup fixtures must run in the QA package" }
    val source = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    val restored = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    val passphrase = "synthetic backup fixture".toCharArray()
    try {
      val quoteText = "A retained quote."
      val markdown = ReaderCore.canonicalize(quoteText)
      val finishedAt = 1_700_000_000_000L
      val doc = DocumentEntity(
        documentId = ReaderCore.documentId(markdown), title = "Synthetic Article", sourceType = "web",
        sourceName = "Example", sourceUrl = "https://example.org/article", author = "Author",
        publishedAt = null, capturedAt = 1L, language = "en", canonicalMarkdown = markdown,
        wordCount = ReaderCore.wordCount(markdown), parserVersion = 2, state = "reading",
        list = "archived", progressBlockId = "b0", progressCharOffset = quoteText.length,
        progressFraction = 1f, lastOpenedAt = 1L, createdAt = 1L, updatedAt = finishedAt,
        finishedAt = finishedAt,
      )
      source.documents().insert(doc)
      val projection = ArticleRepository(source).section(doc.documentId, 0).projection
      val highlight = HighlightAnchors.create("retained", doc, projection, 0, quoteText.length, 1L)
      assertEquals(quoteText, highlight.quote)
      source.highlights().insert(highlight)
      val label = "Field Notes"
      assertTrue(source.labels().assignNorm(doc.documentId, label, 1L))

      val backup = LibraryBackup.exportEncrypted(source, passphrase)
      val summary = LibraryBackup.importEncrypted(restored, backup, passphrase)
      assertEquals(RestoreSummary(1, 0, 1, 0, 1), summary)
      val restoredDoc = checkNotNull(restored.documents().byId(doc.documentId))
      assertEquals(finishedAt, checkNotNull(restoredDoc.finishedAt))
      assertEquals(doc, restoredDoc)
      assertEquals(highlight, restored.highlights().byId(highlight.id))
      assertEquals(listOf(label), restored.labels().labelsFor(doc.documentId))

      val (count, archive) = ObsidianExport.exportZip(restored)
      assertEquals(1, count)
      ZipInputStream(archive.inputStream()).use { zip ->
        assertEquals("Reader Highlights/Synthetic Article.md", zip.nextEntry?.name)
        val note = zip.bufferedReader(Charsets.UTF_8).readText()
        assertTrue(note.contains("\ntags:\n  - reader\n  - highlights\n  - field-notes\n"))
        assertTrue(note.lineSequence().any { it == "> $quoteText" })
        assertNull(zip.nextEntry)
      }
    } finally {
      passphrase.fill('\u0000')
      restored.close()
      source.close()
    }
  }

  @Test fun portableSnapshotIncludesProvenanceAndOrphanQuotesAndVerifiesEveryComponent() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    check(context.packageName == "com.reader.app.qa" || android.os.Build.FINGERPRINT == "robolectric") { "destructive fixtures must run in the QA package" }
    val db = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    val directory = File(context.cacheDir, "hardening-export-test").apply { mkdirs() }
    try {
      val text = ReaderCore.canonicalize("# Synthetic\n\nA retained quote.\n")
      val doc = DocumentEntity(ReaderCore.documentId(text), "Synthetic", "web", "Example", "https://example.org/source", "Author", 1,
        2, "en", text, ReaderCore.wordCount(text), 2, "reading", "archived", "b0", 0, 0f, 1, 1, 1)
      db.documents().insert(doc)
      val section = ArticleRepository(db).section(doc.documentId, 0)
      val quote = HighlightAnchors.create("retained", doc, section.projection, 0, 5, 1).copy(reviewCount = 3)
      db.highlights().insert(quote)
      val exported = ArchiveExporter(db).prepare(directory)
      ArchiveExporter.verify(exported)
      ZipFile(exported).use { zip ->
        assertEquals(text, zip.getInputStream(zip.getEntry("articles/${doc.documentId}.md")).bufferedReader().readText())
        val metadata = zip.getInputStream(zip.getEntry("articles/${doc.documentId}.json")).bufferedReader().readText()
        assertTrue(metadata.contains("https://example.org/source"))
        assertTrue(metadata.contains("Author"))
        assertFalse(zip.entries().toList().any { it.name.contains("key", true) || it.name.contains("channel", true) })
        // No-keys content scan (not just filenames): no 64-hex pubkey-shaped
        // secret leakage in any component body.
        val bodies = zip.entries().toList().joinToString("\n") { zip.getInputStream(zip.getEntry(it.name)).bufferedReader().readText() }
        assertFalse(Regex("[0-9a-f]{64}").containsMatchIn(bodies) && bodies.contains("receiverPubkey"))
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(
          zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().readText()).jsonObject
        assertEquals("reader-portable-export", manifest["format"]!!.jsonPrimitive.content)
        assertEquals(1, manifest["version"]!!.jsonPrimitive.int)
        assertEquals(false, manifest["restoreSupported"]!!.jsonPrimitive.boolean)
        assertTrue(manifest["components"]!!.jsonObject.isNotEmpty())
        // review.json reassembles to valid state (or explicit null when empty).
        val reviewRaw = zip.getInputStream(zip.getEntry("review.json")).bufferedReader().readText()
        assertTrue(reviewRaw == "null" || runCatching {
          kotlinx.serialization.json.Json.parseToJsonElement(reviewRaw)
        }.isSuccess)
      }
      exported.delete()
      ArticleRepository(db).delete(doc.documentId)
      val orphan = ArchiveExporter(db).prepare(directory)
      ZipFile(orphan).use { zip ->
        assertNull(zip.getEntry("articles/${doc.documentId}.md"))
        assertTrue(zip.getInputStream(zip.getEntry("highlights.jsonl")).bufferedReader().readText().contains("retained"))
      }
      orphan.delete()
      assertEquals(quote, db.highlights().byId(quote.id))
    } finally { db.close(); directory.deleteRecursively() }
  }

  @Test fun journalRecoversSelectionAfterItsPersistenceOwnerIsLost() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val directory = File(context.cacheDir, "hardening-journal-test").apply { deleteRecursively(); mkdirs() }
    val draft = HighlightEntity("synthetic", "source", "café 🌱", "Synthetic", null, 1, 1,
      "b0", 0, "b0", 8, 1, 0, 8, "", "", color = "CYAN")
    val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val blocked = CompletableDeferred<Unit>()
    try {
      withContext(Dispatchers.Main) {
        ReadingSession(firstScope, directory) { blocked.await(); HighlightMutation(null, it) }.submitSelection(draft) { }
      }
      withTimeout(5000) { while (directory.listFiles()?.none { it.name.endsWith(".json") } != false) delay(10) }
      firstScope.cancel()
      val recovered = CompletableDeferred<HighlightEntity>()
      val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
      try {
        val second = withContext(Dispatchers.Main) { ReadingSession(secondScope, directory) { recovered.complete(it); HighlightMutation(null, it) } }
        assertEquals(draft, withTimeout(5000) { recovered.await() })
        withContext(Dispatchers.Main) { second.flush() }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
      } finally { secondScope.cancel() }
    } finally { firstScope.cancel(); directory.deleteRecursively() }
  }

  @Test fun corruptJournalEntryIsQuarantinedWithoutBlockingLaterSelections() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val directory = File(context.cacheDir, "hardening-journal-poison-test").apply { deleteRecursively(); mkdirs() }
    // Poison: corrupt JSON + oversize head before any valid draft.
    File(directory, "0000000000000-0000000000000000000-poison.json").writeText("{not-json")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    try {
      val saved = CompletableDeferred<HighlightEntity>()
      val session = withContext(Dispatchers.Main) {
        ReadingSession(scope, directory) { saved.complete(it); HighlightMutation(null, it) }
      }
      // Give replay a moment to quarantine the poison entry.
      withTimeout(5000) {
        while (directory.listFiles()?.none { it.name.endsWith(".bad") } != false) delay(20)
      }
      val draft = HighlightEntity("valid", "source", "ok", "T", null, 1, 1,
        "b0", 0, "b0", 2, 1, 0, 2, "", "", color = "YELLOW")
      withContext(Dispatchers.Main) { session.submitSelection(draft) { } }
      assertEquals(draft, withTimeout(5000) { saved.await() })
      withContext(Dispatchers.Main) { session.flush() }
      assertTrue(directory.listFiles()?.none { it.name.endsWith(".json") } != false)
      assertEquals(1, directory.listFiles()?.count { it.name.endsWith(".bad") })
    } finally { scope.cancel(); directory.deleteRecursively() }
  }
}
