package com.reader.app

import com.reader.app.sync.ArticleExtractor
import org.junit.Assert.*
import org.junit.Test

class ArticleExtractorTest {
  @Test fun extractShareUrlHandlesBareAndTitledShares() {
    assertEquals(
      "https://example.com/posts/hello-world",
      ArticleExtractor.extractShareUrl("https://example.com/posts/hello-world"),
    )
    assertEquals(
      "https://sub.example.org/essay?id=42",
      ArticleExtractor.extractShareUrl("Great essay on local-first software https://sub.example.org/essay?id=42"),
    )
  }

  @Test fun extractShareUrlRejectsProseAndPrivateHosts() {
    assertNull(ArticleExtractor.extractShareUrl("http://127.0.0.1/admin"))
    assertNull(ArticleExtractor.extractShareUrl("http://localhost:8080/secret"))
    assertNull(ArticleExtractor.extractShareUrl("http://192.168.1.1/router"))
    assertNull(ArticleExtractor.extractShareUrl("http://169.254.169.254/latest/meta-data/"))
    assertNull(ArticleExtractor.extractShareUrl("javascript:alert(1)"))
    assertNull(ArticleExtractor.extractShareUrl("https://user:pass@example.com/private"))
    // Multi-paragraph text containing one link should stay text, not fetch.
    assertNull(
      ArticleExtractor.extractShareUrl(
        "First paragraph of my notes.\n\nSecond paragraph referencing https://example.com/ref for later.",
      ),
    )
  }

  @Test fun extractFromHtmlStripsNoiseAndProducesCleanMarkdown() {
    val html = """
      <!doctype html>
      <html>
        <head>
          <title>Site Name - Quiet Reading</title>
          <meta property="og:title" content="Quiet Reading">
          <meta name="author" content="Ada Lovelace">
        </head>
        <body>
          <nav><a href="/">Home</a><a href="/about">About</a></nav>
          <div class="cookie-banner">Accept all cookies now</div>
          <article>
            <h1>Quiet Reading</h1>
            <p>Some ideas deserve more than another open browser tab. Save them and return later with calm focus.</p>
            <blockquote><p>Attention is the rarest and purest form of generosity.</p></blockquote>
            <p>Read more at <a href="/guide">the guide</a> and keep <strong>key passages</strong>.</p>
            <ul><li>Offline first</li><li>End-to-end encrypted</li></ul>
          </article>
          <footer>Copyright 2026</footer>
        </body>
      </html>
    """.trimIndent()

    val extracted = ArticleExtractor.extractFromHtml(html, "https://www.example.com/posts/quiet")
    assertEquals("Quiet Reading", extracted.title)
    assertEquals("Ada Lovelace", extracted.author)
    assertEquals("example.com", extracted.sourceName)
    assertTrue(extracted.markdown.contains("Save them and return later"))
    assertTrue(extracted.markdown.contains("> Attention is the rarest"))
    assertTrue(extracted.markdown.contains("[the guide](https://www.example.com/guide)"))
    assertTrue(extracted.markdown.contains("**key passages**"))
    assertTrue(extracted.markdown.contains("- Offline first"))
    assertFalse(extracted.markdown.contains("Accept all cookies"))
    assertFalse(extracted.markdown.contains("Copyright 2026"))
  }
}
