package com.reader.app

import com.reader.app.capture.ArticleExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pages on which the second review saw the phone lose or damage the article. */
class ArticleExtractorShapesTest {
  private val para = "This is an ordinary paragraph with enough plain words in it that the extractor will treat the page as a genuine " +
    "article and not as a navigation shell or an empty stub of a page."
  private fun extract(html: String) = ArticleExtractor.extract(html.toByteArray(), "https://example.com/a/b", "UTF-8")
  private fun article(inner: String) = "<html><head><title>T</title></head><body><main><article>$inner</article></main></body></html>"

  @Test fun titleWithPunctuationAppearsOnce() {
    val title = "Why We Sleep (and Dream): A Review"
    val out = extract("<html><head><meta property='og:title' content='$title'></head><body><main><article><h1>$title</h1><p>$para</p><p>$para</p></article></main></body></html>")
    assertEquals(title, out.title)
    assertEquals(1, Regex("Why We Sleep").findAll(out.markdown).count())
  }

  @Test fun realStoryWinsOverAnEarlierTeaser() {
    val many = (1..4).joinToString("\n") { "<p>Paragraph $it. $para</p>" }
    val md = extract("<html><head><title>x</title></head><body><section class='top'><article class='card'><h3>Another story</h3><p>$para</p></article></section>" +
      "<main><article class='story'><h1>The real story</h1>$many</article></main></body></html>").markdown
    assertTrue("Paragraph 4." in md)
    assertFalse("Another story" in md)
  }

  @Test fun relativeLinksCardsAndDefinitionsSurvive() {
    val md = extract(article("<h1>Links and lists</h1><p>See <a href='/wiki/Foo'>the foo page</a>.</p><a href='https://x.test/card'><h3>Card title</h3><p>Card text</p></a>" +
      "<dl><dt>Term</dt><dd>Definition</dd></dl><p>$para</p>")).markdown
    assertTrue(md, "[the foo page](https://example.com/wiki/Foo)" in md)
    for (word in listOf("Card title", "Card text", "Term", "Definition")) assertTrue(word, word in md)
  }

  @Test fun formulaIsReadOnceFromItsTex() {
    val md = extract(article("<h1>Energy and mass</h1><p>$para</p><p>Energy <span class='katex'><span class='katex-mathml'><math><semantics><mrow><mi>E</mi></mrow>" +
      "<annotation encoding='application/x-tex'>E=mc^2</annotation></semantics></math></span><span class='katex-html' aria-hidden='true'><span>E</span><span>c2</span></span></span> end.</p>")).markdown
    assertTrue(md, "E=mc" in md)
    assertFalse(md, "Ec2" in md)
  }

  @Test fun signInToCommentDoesNotBlockAWholeArticle() {
    val md = extract(article("<h1>A long read</h1>" + "<p>$para</p>".repeat(9)) + "<form><p>Please sign in to comment</p><input type='password'></form>").markdown
    assertTrue(para.take(40) in md)
  }

  @Test fun appendixHeadingNeverTakesTheArticleWithIt() {
    val md = extract(article("<h1>References</h1><p>$para</p><h2>References</h2>" + "<p>$para The later part.</p>".repeat(4))).markdown
    assertTrue("The later part." in md)
  }

  @Test fun authorThatIsAnAddressIsNoAuthor() {
    val out = extract("<html><head><meta property='article:author' content='https://facebook.com/someone'></head><body><article><h1>Some title here</h1><p>$para</p><p>$para</p></article></body></html>")
    assertNull(out.author)
  }
}
