package com.reader.app

import com.reader.app.data.HighlightEntity
import com.reader.app.data.ObsidianExport
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

class ObsidianExportTest {
  private fun sampleQuote(id: String, docId: String, title: String, quote: String, important: Boolean = false) = HighlightEntity(
    id = id,
    documentId = docId,
    quote = quote,
    sourceTitle = title,
    sourceUrl = "https://example.com/essay",
    createdAt = 1_770_000_000_000L,
    updatedAt = 1_770_000_000_000L,
    startBlockId = "b0",
    startOffset = 0,
    endBlockId = "b0",
    endOffset = quote.length,
    projectionVersion = 1,
    canonicalStart = 0,
    canonicalEnd = quote.length,
    prefixContext = "",
    suffixContext = "",
    color = "YELLOW",
    important = important,
  )

  @Test fun renderArticleNoteIncludesFrontmatterLabelsAndBlockquotes() {
    val md = ObsidianExport.renderArticleNote(
      sourceTitle = "Quiet \"Reading\" Notes",
      sourceUrl = "https://example.com/essay",
      highlights = listOf(sampleQuote("h1", "doc1", "Quiet \"Reading\" Notes", "Line one\nLine two", important = true)),
      exportedAtMillis = 1_770_000_000_000L,
      labels = listOf("Deep Reading", "AI / ML", "reader"),
    )
    assertTrue(md.startsWith("---\ntitle: \"Quiet \\\"Reading\\\" Notes\"\n"))
    assertTrue(md.contains("source: \"https://example.com/essay\""))
    assertTrue(md.contains("tags:\n  - reader\n  - highlights\n  - deep-reading\n  - ai-ml\n"))
    assertTrue(md.contains("> Line one\n> Line two\n"))
    assertTrue(md.contains("yellow · important"))
  }

  @Test fun buildZipDeduplicatesIdenticalTitlesAcrossDocuments() {
    val zipBytes = ObsidianExport.buildZip(
      listOf(
        sampleQuote("h1", "aaaaaa111111", "Same Title", "First quote"),
        sampleQuote("h2", "bbbbbb222222", "Same Title", "Second quote"),
      ),
    )
    val names = mutableListOf<String>()
    ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
      while (true) {
        val entry = zis.nextEntry ?: break
        names += entry.name
      }
    }
    assertEquals(2, names.size)
    assertEquals(2, names.toSet().size)
    assertTrue(names.all { it.startsWith("Reader Highlights/") && it.endsWith(".md") })
  }
}
