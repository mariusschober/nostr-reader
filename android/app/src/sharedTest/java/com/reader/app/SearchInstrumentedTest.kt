package com.reader.app

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.reader.app.core.ReaderCore
import com.reader.app.data.LibrarySearch
import com.reader.app.data.LibrarySearchRequest
import com.reader.app.data.MIGRATION_11_12
import com.reader.app.data.MIGRATION_12_13
import com.reader.app.data.MIGRATION_13_14
import com.reader.app.data.ReaderDb
import com.reader.app.data.SearchRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SearchInstrumentedTest {
  private lateinit var context: Context
  private lateinit var db: ReaderDb
  private lateinit var repo: SearchRepository

  @org.junit.Rule @JvmField
  val helper = androidx.room.testing.MigrationTestHelper(
    androidx.test.platform.app.InstrumentationRegistry.getInstrumentation(),
    ReaderDb::class.java,
  )

  @Before fun setUp() {
    context = ApplicationProvider.getApplicationContext()
    db = Room.inMemoryDatabaseBuilder(context, ReaderDb::class.java).build()
    repo = SearchRepository(db, com.reader.app.data.ArticleRepository(db))
  }

  @After fun tearDown() {
    db.close()
  }

  private suspend fun seedDoc(id: String, title: String, body: String) {
    val canonical = com.reader.app.core.ReaderCore.canonicalize("# $title\n\n$body\n")
    db.insertDocument(
      com.reader.app.data.DocumentEntity(
        documentId = ReaderCore.documentId(canonical), title = title, sourceType = "web",
        sourceName = null, sourceUrl = null, author = null, publishedAt = null,
        capturedAt = 1, language = null, canonicalMarkdown = canonical,
        wordCount = ReaderCore.effectiveWords(canonical), parserVersion = 2,
        state = "unread", progressBlockId = null, progressCharOffset = 0, progressFraction = 0f,
        lastOpenedAt = 0L, createdAt = 1, updatedAt = 1,
      ),
    )
  }

  private suspend fun titles(text: String, titlesOnly: Boolean = false, shelf: String? = null) =
    withTimeout(5_000) { LibrarySearch(db).observe(LibrarySearchRequest(text, shelf, titlesOnly)).take(if (titlesOnly) 1 else 2).toList() }
      .last().rows.map { it.title }

  @Test fun titlesComeFirstAndTheTextFollows() = runBlocking {
    seedDoc("a", "Nostr relays", "Encrypted messages travel between devices every day. ".repeat(10))
    seedDoc("b", "Gardening notes", "Relays have nothing to do with soil and seeds here. ".repeat(10))
    val steps = LibrarySearch(db).observe(LibrarySearchRequest("relays")).take(2).toList()
    assertEquals(listOf("Nostr relays"), steps[0].rows.map { it.title })
    assertEquals(listOf("Nostr relays", "Gardening notes"), steps[1].rows.map { it.title })
  }

  @Test fun umlautFoldingAndCompoundRecall() = runBlocking {
    seedDoc("c", "Müller report", "Herr Müller misst die Lesegeschwindigkeit jeden Morgen. ".repeat(8))
    assertEquals(listOf("Müller report"), titles("mueller"))
    val inside = LibrarySearch(db).observe(LibrarySearchRequest("geschwindigkeit")).first()
    assertEquals(listOf("Müller report"), inside.rows.map { it.title })
  }

  @Test fun scopesFilter() = runBlocking {
    seedDoc("d", "Unrelated title", "Zebra stripes appear only in this body text here. ".repeat(10))
    seedDoc("e", "Zebra facts", "Completely different body about savannas and grass. ".repeat(10))
    assertEquals(listOf("Zebra facts"), titles("zebra", titlesOnly = true))
    db.documents().setList(db.documents().observeSummaries().first().first { it.title == "Zebra facts" }.documentId, "later", 2)
    assertEquals(listOf("Zebra facts"), titles("zebra", shelf = "later"))
    assertEquals(emptyList<String>(), LibrarySearch(db).observe(LibrarySearchRequest("facts", "inbox")).first().rows.map { it.title })
  }

  @Test fun matchOffsetResolvesToRenderedCursor() = runBlocking {
    val body = "Opening line here. " + "Filler sentence number nine. ".repeat(30) +
      "The needle phrase sleeps here quietly. " + "Closing filler sentence. ".repeat(30)
    seedDoc("h", "Needle article", body)
    val id = db.documents().observeSummaries().first().first { it.title == "Needle article" }.documentId
    val hit = repo.matchOffset(id, "needle phrase")!!
    assertEquals(id, hit.cursor.documentId)
    val prepared = com.reader.app.data.ArticleRepository(db).section(id, hit.part)
    val around = prepared.projection.text.substring(
      (hit.cursor.let { prepared.projection.offset(it.blockId, it.charOffset) } - 40).coerceAtLeast(0),
      (hit.endRendered + 40).coerceAtMost(prepared.projection.text.length),
    )
    assertTrue(around.contains("needle", ignoreCase = true))
  }

  @Test fun theUnusedSearchCopyGoesWithTheUpdate() {
    val name = "search-v11-v14"
    helper.createDatabase(name, 11).apply {
      execSQL(
        """INSERT INTO documents(documentId, title, sourceType, capturedAt, canonicalMarkdown,
          wordCount, parserVersion, state, list, progressCharOffset, progressFraction, lastOpenedAt, createdAt, updatedAt)
          VALUES ('kept-doc','Kept Title','web',1,'Kept Title\n',2,2,'unread','inbox',0,0.0,0,1,1)""",
      )
      execSQL(
        """INSERT INTO document_content(documentId, part, text, startUtf16, endUtf16)
          VALUES ('kept-doc',0,'Kept Title\n\nThis body mentions turnips often.',0,45)""",
      )
      // As version 12 left it, on a phone whose SQLite can hold it.
      try {
        execSQL("CREATE VIRTUAL TABLE documents_fts USING FTS5(title, body, documentId UNINDEXED)")
        execSQL("CREATE TRIGGER trg_documents_fts_del AFTER DELETE ON documents BEGIN DELETE FROM documents_fts WHERE documentId=old.documentId; END")
      } catch (_: android.database.SQLException) { }
      close()
    }
    helper.runMigrationsAndValidate(name, 14, false, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14).use { migrated ->
      migrated.query("SELECT name FROM sqlite_master WHERE name LIKE '%documents_fts%'").use { assertFalse(it.moveToFirst()) }
    }
    val migrated = Room.databaseBuilder(context, ReaderDb::class.java, name).build()
    try {
      runBlocking {
        assertEquals(1, LibrarySearch(migrated).observe(LibrarySearchRequest("turnips")).first().rows.size)
        migrated.documents().deleteById("kept-doc")
      }
    } finally {
      migrated.close()
      context.deleteDatabase(name)
    }
  }
}
