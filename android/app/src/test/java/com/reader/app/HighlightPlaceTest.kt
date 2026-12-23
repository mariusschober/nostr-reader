package com.reader.app

import com.reader.app.core.ArticleParser
import com.reader.app.core.RENDERED_PROJECTION_VERSION
import com.reader.app.core.RenderedText
import com.reader.app.data.HighlightAnchors
import com.reader.app.data.HighlightMark
import org.junit.Assert.*
import org.junit.Test

class HighlightPlaceTest {
  private val shown = RenderedText.project(ArticleParser.parseWithSources("First words, then the same again.\n\nSecond words, second words."))
  private fun mark(quote: String, block: Int, start: Int, end: Int = start + quote.length, version: Int = RENDERED_PROJECTION_VERSION) =
    shown.blocks[block].id.let { HighlightAnchors.shown(HighlightMark("h", "d", "YELLOW", 1, it, start, it, end, version, quote), shown)?.let { range -> shown.text.substring(range.first, range.last + 1) to range.first } }

  @Test fun drawnOverItsOwnWordsOrNotAtAll() {
    assertEquals("then" to 13, mark("then", 0, 13))
    // The text before it has become shorter or longer since.
    assertEquals("then" to 13, mark("then", 0, 9))
    val second = shown.blocks[1].start
    assertEquals("words, second" to second + 7, mark("words, second", 1, 2))
    // Twice in the paragraph, or not there any more: which words were meant is not known.
    assertNull(mark("words", 1, 3))
    assertEquals("words" to second + 7, mark("words", 1, 7))
    assertNull(mark("gone", 0, 3))
    assertNull(mark("then", 1, 3))
    assertNull(mark("then", 0, 13, version = 1))
  }
}
