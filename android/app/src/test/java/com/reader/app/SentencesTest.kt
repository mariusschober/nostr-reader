package com.reader.app

import com.reader.app.core.ArticleParser
import com.reader.app.tts.Narration
import org.junit.Assert.assertEquals
import org.junit.Test

class SentencesTest {
  private fun spoken(text: String) = Narration.sentences(ArticleParser.parse(text)).map { it.text }

  @Test fun aFullStopInsideASentenceDoesNotEndIt() {
    for (sentence in listOf(
      "Version 3.5 costs 1.200,50 euros at example.com today.",
      "Dr. Meyer and Prof. J. S. Bach met Mrs. Lee.",
      "Das gilt z. B. für Hunde, d. h. für Tiere, vgl. S. 12 und Nr. 5.",
      "Am 3. Oktober kam er zurück.",
      "It took approx. five days.",
      "“Really?” he said.",
      "See e.g. Smith for more.",
    )) assertEquals(listOf(sentence), spoken(sentence))
  }

  @Test fun sentencesEndWhereAReaderWouldPause() {
    assertEquals(listOf("One.", "Two!", "Three?", "Four"), spoken("One. Two! Three? Four"))
    assertEquals(listOf("He said “no.”", "She left."), spoken("He said “no.” She left."))
    assertEquals(listOf("No.", "That is wrong."), spoken("No. That is wrong."))
    assertEquals(listOf("Apples, pears etc.", "The rest is gone."), spoken("Apples, pears etc. The rest is gone."))
    assertEquals(listOf("Wait…", "What?!", "In 2024.", "Then."), spoken("Wait… What?! In 2024. Then."))
    assertEquals(listOf("これは文です。", "次の文です。"), spoken("これは文です。次の文です。"))
  }

  @Test fun offsetsStillPointIntoTheArticle() {
    val text = "Dr. Who came. He left."
    val projection = com.reader.app.core.RenderedText.project(ArticleParser.parse(text))
    for (unit in Narration.sentences(projection)) {
      val at = projection.offset(unit.blockId, unit.blockOffset(0))
      assertEquals(unit.text, projection.text.substring(at, at + unit.text.length))
    }
  }
}
