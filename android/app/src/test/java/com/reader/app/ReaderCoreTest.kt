package com.reader.app

import com.reader.app.core.ArticleBlock
import com.reader.app.core.ArticleParser
import com.reader.app.core.Inline
import com.reader.app.core.ReaderCore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ReaderCoreTest {
  private val golden = "Hello Reader\n\nThis is a golden-vector article. It has two paragraphs.\n\n- one\n- two\n"

  @Test
  fun goldenDocumentId() {
    assertEquals(golden, ReaderCore.canonicalize(golden))
    assertEquals("78dad25a190e768000a895240766cbbcaab76c3d49db0129b5ba703ce5bff2d8", ReaderCore.documentId(golden))
  }

  @Test
  fun canonicalizationNormalizes() {
    assertEquals("a\n\n\nb\n", ReaderCore.canonicalize("a\r\n\r\n\r\n\r\nb   \n"))
  }

  @Test
  fun agreesWithEveryOtherRuntimeOnWhiteSpaceIdsAndWordCounts() {
    val fixture = Json.parseToJsonElement(
      checkNotNull(javaClass.classLoader?.getResourceAsStream("text-v2.json")) { "shared text-v2.json test resource missing" }
        .bufferedReader().use { it.readText() },
    ).jsonObject
    for (element in fixture["vectors"]!!.jsonArray) {
      val vector = element.jsonObject
      val name = vector["name"]!!.jsonPrimitive.content
      val canonical = vector["canonicalMarkdown"]!!.jsonPrimitive.content
      assertEquals(name, canonical, ReaderCore.canonicalize(vector["source"]!!.jsonPrimitive.content))
      assertEquals(name, canonical, ReaderCore.canonicalize(canonical))
      assertEquals(name, vector["documentId"]!!.jsonPrimitive.content, ReaderCore.documentId(canonical))
      assertEquals(name, vector["words"]!!.jsonPrimitive.int, ReaderCore.wordCount(canonical))
    }
    for (element in fixture["escapes"]!!.jsonArray) {
      val text = element.jsonObject["text"]!!.jsonPrimitive.content
      assertEquals(element.jsonObject["markdown"]!!.jsonPrimitive.content, ReaderCore.escapePlainText(text))
    }
  }

  @Test
  fun escapedTextIsShownExactlyAsItWasWritten() {
    val pieces = listOf("a", "Z", "ä", "7", "12", " ", " ", "\\", "`", "*", "_", "~", "[", "]", "(", ")", "<", ">", "&", ";", "#", "-", "+",
      "=", ".", "!", "/", "|", ":", "^", "\"", "'", "lt", "http", "b", "div", "你", "\u00A0")
    val random = java.util.Random(20261222)
    repeat(20_000) {
      val text = buildString { repeat(1 + random.nextInt(14)) { append(pieces[random.nextInt(pieces.size)]) } }.trim(' ', '\u00A0')
      if (text.isEmpty()) return@repeat
      val shown = ArticleParser.parse(ReaderCore.escapePlainText(text)).joinToString("¶") { block ->
        (block as? ArticleBlock.Paragraph)?.inlines?.joinToString("") { (it as? Inline.Text)?.text ?: "{$it}" } ?: "{$block}"
      }
      assertEquals(text, shown)
    }
  }

  @Test
  fun wordCountSkipsCodeAndUrls() {
    assertEquals(13, ReaderCore.wordCount(golden))
    assertEquals(1, ReaderCore.readingMinutes(13))
    assertEquals(2, ReaderCore.readingMinutes(226))
    assertEquals("1h 47m", ReaderCore.formatAttention(107))
    assertEquals("42m", ReaderCore.formatAttention(42))
  }

  @Test
  fun syncWindowIsRollingTenDays() {
    assertEquals(1725400000L - 864000L, ReaderCore.syncSince(1725400000L))
  }

  @Test
  fun rsvpPolicyMirrors() {
    assertEquals(0, ReaderCore.Rsvp.focalIndex(1))
    assertEquals(1, ReaderCore.Rsvp.focalIndex(4))
    assertEquals(2, ReaderCore.Rsvp.focalIndex(8))
    assertEquals(3, ReaderCore.Rsvp.focalIndex(12))
    assertEquals(1.0, ReaderCore.Rsvp.factor("word", false, false), 1e-9)
    assertEquals(2.2, ReaderCore.Rsvp.factor("end.", false, false), 1e-9)
    assertEquals(2.7, ReaderCore.Rsvp.factor("x", true, false), 1e-9)
    assertEquals(200L, ReaderCore.Rsvp.intervalMs(300, "word", false, false))
  }

  @Test
  fun limitsRejectAbuse() {
    try {
      ReaderCore.checkLimits(6 * 1024 * 1024, 1, 1, 1, 1)
      fail("expected")
    } catch (e: IllegalArgumentException) {
    }
    try {
      ReaderCore.checkLimits(10, 1, 1, 1, 513)
      fail("expected")
    } catch (e: IllegalArgumentException) {
    }
  }

  @Test
  fun escapePreventsMarkdownInjection() {
    val out = ReaderCore.escapePlainText("# not a heading *x*")
    assertTrue(out.startsWith("\\#"))
  }

  @Test
  fun formatAgeBands() {
    val now = 1_700_000_000_000L
    assertEquals("Just now", ReaderCore.formatAge(now, now))
    assertEquals("Just now", ReaderCore.formatAge(now + 60_000L, now))
    assertEquals("Just now", ReaderCore.formatAge(now - 30_000L, now))
    assertEquals("5m ago", ReaderCore.formatAge(now - 5 * 60_000L, now))
    assertEquals("1m ago", ReaderCore.formatAge(now - 60_000L, now))
    assertEquals("3h ago", ReaderCore.formatAge(now - 3 * 3_600_000L, now))
    assertEquals("3d ago", ReaderCore.formatAge(now - 3 * 86_400_000L, now))
    assertTrue(ReaderCore.formatAge(now - 40 * 86_400_000L, now).matches(Regex("[A-Z][a-z]{2} \\d{1,2}")))
    assertTrue(ReaderCore.formatAge(now - 400 * 86_400_000L, now).matches(Regex("[A-Z][a-z]{2} \\d{1,2}, \\d{4}")))
  }

  @Test
  fun shortDisplaySourcePrefersNameThenHost() {    assertEquals("Example", ReaderCore.shortDisplaySource("url", "Example", "https://example.com/x"))
    assertEquals("wikipedia.org", ReaderCore.shortDisplaySource("url", null, "https://en.wikipedia.org/wiki/X"))
    assertEquals("wikipedia.org", ReaderCore.shortDisplaySource("url", "  ", "https://www.wikipedia.org/"))
    assertEquals("ChatGPT", ReaderCore.shortDisplaySource("chatgpt", null, null))
    assertEquals("Shared", ReaderCore.shortDisplaySource("android-share", null, null))
    assertEquals("Paste", ReaderCore.shortDisplaySource("paste", null, null))
    assertEquals("Link", ReaderCore.shortDisplaySource("link", null, "not a url"))
    assertEquals("Saved", ReaderCore.shortDisplaySource("", null, null))
    assertEquals("norvig.com", ReaderCore.shortDisplaySource("url", "www.norvig.com", "https://www.norvig.com/x"))
    assertEquals("wikipedia.org", ReaderCore.shortDisplaySource("url", "en.wikipedia.org", null))
    assertEquals("substack.com", ReaderCore.shortDisplaySource("url", "marius.substack.com", null))
    assertEquals("bbc.co.uk", ReaderCore.shortDisplaySource("url", "bbc.co.uk", null))
    assertEquals("The Verge", ReaderCore.shortDisplaySource("url", "The Verge", "https://theverge.com/x"))
  }

  @Test
  fun registrableHostShortensKnownPrefixesOnly() {
    assertEquals("wikipedia.org", ReaderCore.registrableHost("en.wikipedia.org"))
    assertEquals("wikipedia.org", ReaderCore.registrableHost("m.wikipedia.org"))
    assertEquals("x.com", ReaderCore.registrableHost("www.x.com"))
    assertEquals("substack.com", ReaderCore.registrableHost("marius.substack.com"))
    assertEquals("bbc.co.uk", ReaderCore.registrableHost("bbc.co.uk"))
    assertEquals("example.co.uk", ReaderCore.registrableHost("example.co.uk"))
    assertEquals("example.com", ReaderCore.registrableHost("example.com"))
    assertEquals("1.2.3.4", ReaderCore.registrableHost("1.2.3.4"))
    assertEquals("localhost", ReaderCore.registrableHost("localhost"))
    assertEquals("", ReaderCore.registrableHost(""))
  }

  @Test
  fun timeLeftWindowsAndArithmetic() {
    // Outside the in-progress window rows show total minutes, not "left".
    assertEquals(null, ReaderCore.timeLeft(40, 0f))
    assertEquals(null, ReaderCore.timeLeft(40, 0.005f))
    assertEquals(null, ReaderCore.timeLeft(40, 0.999f))
    assertEquals(null, ReaderCore.timeLeft(40, 1f))
    // In progress: proportional remainder, always at least one minute.
    assertEquals(12, ReaderCore.timeLeft(40, 0.7f))
    assertEquals(20, ReaderCore.timeLeft(40, 0.5f))
    assertEquals(1, ReaderCore.timeLeft(40, 0.99f))
  }

  @Test
  fun siteHueIsStableAndHostDerived() {
    // Same site, same hue — forever, offline.
    assertEquals(ReaderCore.siteHue("en.wikipedia.org", null), ReaderCore.siteHue(null, "https://en.wikipedia.org/wiki/X"))
    assertEquals(ReaderCore.siteHue("www.norvig.com", null), ReaderCore.siteHue("norvig.com", null))
    // Hue lives in [0, 360).
    val hue = ReaderCore.siteHue("example.com", null)!!
    assertTrue(hue in 0f..360f)
    // No host at all: no mark.
    assertEquals(null, ReaderCore.siteHue(null, null))
    assertEquals(null, ReaderCore.siteHue("The Verge", null))
  }
}
