package com.reader.app

import com.reader.app.core.*
import com.reader.app.sync.Ingest
import org.junit.Assert.*
import org.junit.Test

class HtmlMarkdownTest {
  @Test fun inlineHtmlKeepsWordBoundaries() {
    val markdown = HtmlMarkdown.convert("<p>A<strong> bold </strong>B<em> soft </em>C<a href='https://example.com'> link </a>D</p>")
    assertEquals("A bold B soft C link D", ArticleParser.readableText(ArticleParser.parse(markdown)).trim())
  }

  @Test fun compactTablesAreMarkdownWithOrWithoutOuterPipes() {
    for (text in listOf("| A | B |\n|---|---|\n|one|two|", "A | B\n--- | ---\none | two")) {
      assertTrue(Ingest.looksLikeMarkdown(text))
      val table = ArticleParser.parse(text).filterIsInstance<ArticleBlock.Table>().single()
      assertEquals(listOf("A", "B"), table.header)
      assertEquals(listOf(listOf("one", "two")), table.rows)
    }
  }
  @Test fun nestedHtmlKeepsTableAndInlineMeaning() {
    val md = HtmlMarkdown.convert("""<article><h2>Title &amp; more</h2><p>A <strong>bold</strong> and <em>soft</em> <a href="https://example.com">link</a>.</p><table><thead><tr><th>A</th><th>B</th></tr></thead><tbody><tr><td>one | two</td><td><b>three</b></td></tr></tbody></table><ul><li>First<ul><li>Nested</li></ul></li><li>Second</li></ul></article>""")
    val blocks = ArticleParser.parse(md)
    assertEquals("Title & more", ArticleParser.readableText(listOf(blocks.first())).trim())
    val paragraph = blocks.filterIsInstance<ArticleBlock.Paragraph>().single()
    assertTrue(paragraph.inlines.any { it is Inline.Strong })
    assertTrue(paragraph.inlines.any { it is Inline.Emphasis })
    assertTrue(paragraph.inlines.any { it is Inline.Link })
    val table = blocks.filterIsInstance<ArticleBlock.Table>().single()
    assertEquals(listOf("one | two", "three"), table.rows.single())
    assertTrue(blocks.filterIsInstance<ArticleBlock.BulletList>().single().items.first().blocks.any { it is ArticleBlock.BulletList })
  }
  @Test fun htmlDoesNotExecuteOrAccidentallyCreateMarkdown() {
    val md = HtmlMarkdown.convert("<script>alert(1)</script><p>Literal *stars* and [brackets]. <a href='javascript:alert(2)'>safe label</a></p><pre>one\n  two\n```</pre>")
    val blocks = ArticleParser.parse(md)
    assertFalse(md.contains("alert"))
    val paragraph = blocks.filterIsInstance<ArticleBlock.Paragraph>().single()
    assertFalse(paragraph.inlines.any { it is Inline.Emphasis || it is Inline.Link })
    assertEquals("one\n  two\n```", blocks.filterIsInstance<ArticleBlock.CodeBlock>().single().code.trimEnd())
  }

  private fun plain(html: String) = ArticleParser.readableText(ArticleParser.parse(HtmlMarkdown.convert(html))).trim()

  @Test fun invisibleCharactersAreDroppedAndNumbersRaised() {
    assertEquals("Donaudampf x² H₂O", plain("<p>Donau\u00addampf\ufeff x<sup>2</sup> H<sub>2</sub>O\u0007</p>"))
    assertEquals("the 4th word", plain("<p>the 4<sup>th</sup> word</p>"))
  }
  @Test fun unknownTagsInPlainTextAreTextAndBreaksAreLines() {
    fun text(markdown: String) = ArticleParser.readableText(ArticleParser.parse(markdown)).trim()
    assertEquals("Use List<String> here", text("Use List<String> here"))
    assertEquals("one\ntwo", text("one<br>two"))
    assertEquals("plain", text("<span class=\"x\">plain</span>"))
    val table = ArticleParser.parse("| A | B |\n|---|---|\n| one<br>two | x |").filterIsInstance<ArticleBlock.Table>().single()
    assertEquals("one\ntwo", table.rows.single().first())
  }
  @Test fun codeLosesLineNumbersAndKeepsItsLanguage() {
    val md = HtmlMarkdown.convert("<pre><code class='language-kotlin'><span class='lineno'>1</span>val a = 1<br><span class='lineno'>2</span>val b = 2</code></pre>")
    assertEquals("```kotlin\nval a = 1\nval b = 2\n```\n", md)
  }
}
