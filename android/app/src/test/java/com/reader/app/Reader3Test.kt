package com.reader.app

import com.reader.app.nostr.Reader3
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The same messages as chrome/tests: shared/test-vectors/reader-v3.json. */
class Reader3Test {
  private val vectors = Json.parseToJsonElement(javaClass.getResource("/reader-v3.json")!!.readText()).jsonObject
  private val now = vectors["nowMillis"]!!.jsonPrimitive.long
  private val relays = vectors["relays"]!!.jsonArray.map { it.jsonPrimitive.content }

  private fun changed(value: JsonElement, path: List<JsonElement>, to: JsonElement): JsonElement {
    if (path.isEmpty()) return to
    val key = path.first().jsonPrimitive
    return if (value is JsonArray) JsonArray(value.mapIndexed { i, item -> if (i == key.int) changed(item, path.drop(1), to) else item })
    else JsonObject(value.jsonObject + (key.content to changed(value.jsonObject[key.content] ?: JsonNull, path.drop(1), to)))
  }
  private fun refusesEach(message: String, bad: String, read: (JsonElement) -> Unit) {
    read(vectors[message]!!)
    for (case in vectors[bad]!!.jsonArray) {
      val broken = changed(vectors[message]!!, case.jsonObject["path"]!!.jsonArray, case.jsonObject["value"]!!)
      try { read(broken); fail("accepted $case") } catch (_: IllegalArgumentException) { }
    }
  }

  @Test fun introductions() {
    refusesEach("hello", "badHello") { Reader3.hello(it, now) }
    val hello = Reader3.hello(vectors["hello"]!!, now)
    assertEquals(vectors["hello"], Json.parseToJsonElement(Reader3.helloJson(hello)))
  }

  @Test fun pictures() = refusesEach("pictures", "badPictures") { Reader3.pictures(it, relays, now / 1000) }

  @Test fun addressesInTheText() {
    val case = vectors["pictureAddresses"]!!.jsonObject
    assertEquals(case["addresses"]!!.jsonArray.map { it.jsonPrimitive.content }, Reader3.pictureAddresses(case["markdown"]!!.jsonPrimitive.content))
  }

  @Test fun changes() {
    val good = vectors["goodEntries"]!!.jsonArray
    val bad = vectors["badEntries"]!!.jsonArray
    val message = buildJsonObject { put("protocol", "reader/3"); put("type", "state"); put("entries", JsonArray(bad + good)) }
    val read = Reader3.state(message, now)
    assertEquals(good.toList(), read.map { Reader3.entryJson(it) })
    for (pair in vectors["newer"]!!.jsonArray) {
      val (a, b, newer) = pair.jsonArray
      fun at(value: JsonElement) = value.jsonObject["at"]!!.jsonPrimitive.long
      fun by(value: JsonElement) = value.jsonObject["by"]!!.jsonPrimitive.content
      assertEquals(newer.jsonPrimitive.boolean, Reader3.isNewer(at(a), by(a), at(b), by(b)))
    }
  }
}
