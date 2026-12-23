package com.reader.app

import com.reader.app.capture.ArticleExtractor
import com.reader.app.capture.PageFurniture
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same fixtures that chrome/tests/furniture.test.ts reads. */
class PageFurnitureTest {
  private fun bytes(path: String) = checkNotNull(javaClass.classLoader!!.getResourceAsStream(path)) { path }.use { it.readBytes() }
  private fun json(path: String): JsonObject = Json.parseToJsonElement(bytes(path).decodeToString()).jsonObject
  private fun JsonObject.strings(key: String) = getValue(key).jsonArray.map { it.jsonPrimitive.content }

  @Test fun namesMeanTheSameAsInChrome() {
    val names = json("furniture/names.json")
    for (kind in PageFurniture.Kind.entries) {
      val wrong = names.strings(kind.name.lowercase()).filter { PageFurniture.nameKind(it) != kind }
      assertEquals("$kind", emptyList<String>(), wrong)
    }
    assertEquals(emptyList<String>(), names.strings("innocent").filter { PageFurniture.nameKind(it) != null })
  }

  @Test fun articlesOnCommonPublishingSystemsKeepTheirText() {
    val problems = mutableListOf<String>()
    for (entry in json("pages/expected.json").getValue("pages").jsonArray.map { it.jsonObject }) {
      val file = entry.getValue("file").jsonPrimitive.content
      val out = runCatching { ArticleExtractor.extract(bytes("pages/$file"), entry.getValue("url").jsonPrimitive.content, "UTF-8") }
        .getOrElse { problems += "$file: $it"; null } ?: continue
      if (out.title != entry.getValue("title").jsonPrimitive.content) problems += "$file: title ${out.title}"
      entry.strings("keep").filterNot { it in out.markdown }.forEach { problems += "$file lost: $it" }
      entry.strings("drop").filter { it in out.markdown }.forEach { problems += "$file kept: $it" }
      if (Regex("(?m)^#+ " + Regex.escape(out.title)).findAll(out.markdown).count() > 1) problems += "$file: title twice"
    }
    assertEquals(emptyList<String>(), problems)
  }

  private val sentence = "The keeper counted the ships that did not come, because those were the ones the town would ask about in the morning. "
  private fun stripped(html: String): String {
    val doc = Jsoup.parse(html, "https://example.org/x")
    PageFurniture.strip(doc, PageFurniture.readShape(doc))
    return doc.body().text()
  }

  @Test fun articleIsFoundBeforeAnythingIsRemoved() {
    val opinion = stripped("""<body><article class="comment"><h1>Why I still write letters</h1><p>${sentence.repeat(6)}</p></article><div class="comments"><p>First!</p></div></body>""")
    assertTrue("ships that did not come" in opinion)
    assertFalse("First!" in opinion)
    val hidden = stripped("""<body><div id="app" hidden><h1>Why I still write letters</h1><p>${sentence.repeat(6)}</p></div><div class="cookie-banner"><p>Accept?</p></div></body>""")
    assertTrue("ships that did not come" in hidden)
    assertFalse("Accept?" in hidden)
    val aside = stripped("""<body><main><h1>Installing the pump</h1><p>${sentence.repeat(4)}</p><aside class="callout note"><p>Switch off the water first.</p></aside><aside class="promo"><p>Buy our hose.</p></aside></main></body>""")
    assertTrue("Switch off the water first." in aside)
    assertFalse("Buy our hose." in aside)
  }

  @Test fun discussionPageKeepsItsReplies() {
    val doc = Jsoup.parse("""<title>Ask: which pump do you use?</title><body><h1>Ask: which pump do you use?</h1>
      <div class="comment"><p>${sentence.repeat(5)}</p></div><div class="comment"><p>${sentence.repeat(4)}</p></div></body>""")
    PageFurniture.strip(doc, PageFurniture.readShape(doc))
    assertEquals(2, doc.select(".comment").size)
  }
}
