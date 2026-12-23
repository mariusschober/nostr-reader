package com.reader.app.nostr

import com.reader.app.core.ReaderCore
import kotlinx.serialization.json.*

/**
 * Messages of reader/3: what two connected devices tell each other besides articles and receipts.
 * The same rules as chrome/src/protocol/reader3.ts, pinned by shared/test-vectors/reader-v3.json.
 * Seal, wrap and sender check are those of reader/2. Nobody sends any of this but `hello` to a
 * device that has not said hello itself, so an older version never has to understand it.
 */
/** Puts changes into as few messages as relays take: a limited number of entries and of bytes in each. */
internal class StateMessages(private val say: suspend (String) -> Unit) {
  private val entries = mutableListOf<Reader3.Entry>()
  private var bytes = 0

  suspend fun add(entry: Reader3.Entry) {
    val size = Reader3.entryJson(entry).toString().toByteArray(Charsets.UTF_8).size
    if (entries.size == Reader3.MAX_STATE_ENTRIES || entries.isNotEmpty() && bytes + size > MESSAGE_BYTES) close()
    entries += entry
    bytes += size
  }
  suspend fun close() {
    if (entries.isNotEmpty()) say(Reader3.stateJson(entries))
    entries.clear(); bytes = 0
  }

  private companion object { const val MESSAGE_BYTES = 12_000 }
}

object Reader3 {
  const val PROTOCOL = "reader/3"
  const val PICTURES_MIME = "application/x-reader-pictures"
  const val PICTURE_KIND = 30078
  const val SLICE_BYTES = 45_000
  const val MAX_PICTURES = 40
  const val MAX_PACK_BYTES = 1_500_000
  const val MAX_STATE_ENTRIES = 100

  data class Hello(val device: String, val name: String, val kind: String, val version: String, val can: Set<String>, val at: Long)
  data class PictureItem(val src: String, val mime: String, val width: Int, val height: Int, val offset: Int, val bytes: Int)
  data class Pictures(
    val documentId: String, val packId: String, val author: String, val relays: List<String>, val slices: Int,
    val blob: EncryptedBlobDescriptor, val items: List<PictureItem>, val createdAt: Long, val expiresAt: Long,
  )
  data class Entry(val kind: String, val id: String, val value: JsonElement, val at: Long, val by: String)

  private val hex16 = Regex("[0-9a-f]{32}")
  private val hex32 = Regex("[0-9a-f]{64}")
  private val nonce = Regex("[0-9a-f]{24}")
  private val device = Regex("[0-9a-f]{16}")
  private val capability = Regex("[a-z][a-z0-9-]{0,31}")
  private val labelId = Regex("[0-9a-f]{64}/.{1,50}", RegexOption.DOT_MATCHES_ALL)
  private val highlightId = Regex("[0-9a-zA-Z-]{8,64}")
  private val webAddress = Regex("https?://.*", RegexOption.DOT_MATCHES_ALL)
  private const val YEAR_2020 = 1_577_836_800_000L
  private const val DAY = 86_400_000L
  private const val MAX_WHOLE = 9_007_199_254_740_991L

  private fun exact(value: JsonElement?, keys: Set<String>, what: String): JsonObject {
    require(value is JsonObject && value.keys == keys) { "invalid $what fields" }
    return value
  }
  private fun text(value: JsonElement?, max: Int): String {
    require(value is JsonPrimitive && value.isString && value.content.length <= max) { "invalid text" }
    return value.content
  }
  private fun match(value: JsonElement?, pattern: Regex): String = text(value, 4096).also { require(pattern.matches(it)) { "invalid text" } }
  private fun whole(value: JsonElement?, min: Long, max: Long): Long {
    require(value is JsonPrimitive && !value.isString && value !is JsonNull) { "invalid number" }
    // 3 and 3.0 are one number in JSON; the browser cannot tell them apart.
    val number = value.longOrNull ?: value.content.toBigDecimalOrNull()?.let { runCatching { it.longValueExact() }.getOrNull() }
    require(number != null && number in -MAX_WHOLE..MAX_WHOLE && number in min..max) { "invalid number" }
    return number
  }
  private fun header(value: JsonElement?, type: String, vararg keys: String): JsonObject {
    val message = exact(value, setOf("protocol", "type", *keys), type)
    require(text(message["protocol"], 32) == PROTOCOL && text(message["type"], 32) == type) { "invalid $type type" }
    return message
  }

  fun hello(value: JsonElement, nowMillis: Long): Hello {
    val message = header(value, "hello", "device", "name", "kind", "version", "can", "at")
    val can = message["can"]
    require(can is JsonArray && can.size <= 16) { "invalid capabilities" }
    return Hello(match(message["device"], device), text(message["name"], 80),
      text(message["kind"], 16).also { require(it == "chrome" || it == "android") { "invalid device kind" } },
      text(message["version"], 32), can.mapTo(linkedSetOf()) { match(it, capability) }, whole(message["at"], YEAR_2020, nowMillis + DAY))
  }

  fun helloJson(value: Hello): String = buildJsonObject {
    put("protocol", PROTOCOL); put("type", "hello"); put("device", value.device); put("name", value.name.take(80)); put("kind", value.kind)
    put("version", value.version.take(32)); put("can", buildJsonArray { value.can.forEach { add(it) } }); put("at", value.at)
  }.toString()

  /** [connectionRelays] are those of this connection: a message never makes the phone call a stranger. */
  fun pictures(value: JsonElement, connectionRelays: Collection<String>, nowSecs: Long): Pictures {
    val message = header(value, "pictures", "documentId", "packId", "author", "relays", "slices", "blob", "items", "createdAt", "expiresAt")
    val relays = (message["relays"] as? JsonArray)?.map { text(it, 512) }
    require(relays != null && relays.size in 1..3 && relays.distinct().size == relays.size && relays.all { it in connectionRelays }) { "invalid picture relays" }
    val createdAt = whole(message["createdAt"], 1, nowSecs + 600)
    val expiresAt = whole(message["expiresAt"], nowSecs + 1, createdAt + 7 * 86400 + 600)
    val blob = exact(message["blob"], setOf("protocol", "sha256", "keyHex", "nonceHex", "mime", "ciphertextBytes", "plaintextBytes"), "picture blob")
    require(text(blob["protocol"], 64) == BlossomBlob.PROTOCOL && text(blob["mime"], 64) == PICTURES_MIME) { "invalid picture blob" }
    val plain = whole(blob["plaintextBytes"], 1, MAX_PACK_BYTES.toLong()).toInt()
    val cipher = whole(blob["ciphertextBytes"], plain + 16L, plain + 16L).toInt()
    val expected = (cipher + SLICE_BYTES - 1L) / SLICE_BYTES
    val slices = whole(message["slices"], expected, expected).toInt()
    val list = message["items"]
    require(list is JsonArray && list.size in 1..MAX_PICTURES) { "invalid pictures" }
    var offset = 0L
    val items = list.map {
      val item = exact(it, setOf("src", "mime", "width", "height", "offset", "bytes"), "picture")
      val found = PictureItem(match(item["src"], hex16),
        text(item["mime"], 16).also { mime -> require(mime == "image/avif" || mime == "image/webp") { "invalid picture type" } },
        whole(item["width"], 1, 4096).toInt(), whole(item["height"], 1, 8192).toInt(),
        whole(item["offset"], offset, offset).toInt(), whole(item["bytes"], 1, MAX_PACK_BYTES.toLong()).toInt())
      offset += found.bytes
      found
    }
    require(offset == plain.toLong() && items.distinctBy { it.src }.size == items.size) { "invalid picture size" }
    return Pictures(match(message["documentId"], hex32), match(message["packId"], hex16), match(message["author"], hex32), relays, slices,
      EncryptedBlobDescriptor(sha256 = match(blob["sha256"], hex32), keyHex = match(blob["keyHex"], hex32), nonceHex = match(blob["nonceHex"], nonce),
        mime = PICTURES_MIME, ciphertextBytes = cipher, plaintextBytes = plain), items, createdAt, expiresAt)
  }

  private val places = setOf("inbox", "priority", "later", "archived", "deleted")

  private fun checkValue(kind: String, id: String, value: JsonElement) {
    if (kind in setOf("article", "place", "progress", "marks")) require(hex32.matches(id)) { "invalid document" }
    when (kind) {
      "article" -> exact(value, setOf("title", "url"), "article").let {
        text(it["title"], 500)
        if (it["url"] !is JsonNull) require(webAddress.matches(text(it["url"], 2000))) { "invalid address" }
      }
      "place" -> require(text(value, 16) in places) { "invalid place" }
      // Thousandths, and the letter in the article the reading had reached.
      "progress" -> exact(value, setOf("share", "block", "offset"), "progress").let {
        whole(it["share"], 0, 1000); text(it["block"], 40); whole(it["offset"], 0, 1L shl 26)
      }
      "marks" -> whole(value, 0, 100_000)
      "label" -> { require(labelId.matches(id)) { "invalid label" }; if (value !is JsonNull) require(text(value, 50).isNotEmpty()) { "invalid label" } }
      "highlight" -> require(highlightId.matches(id) && (value is JsonNull || value is JsonObject)) { "invalid highlight" }
      else -> throw IllegalArgumentException("unknown kind")
    }
  }

  /** One bad entry never spoils its neighbours, and a kind that came later is left out, not refused. */
  fun state(value: JsonElement, nowMillis: Long): List<Entry> {
    val entries = header(value, "state", "entries")["entries"]
    require(entries is JsonArray && entries.size <= MAX_STATE_ENTRIES) { "invalid state entries" }
    return entries.mapNotNull {
      runCatching {
        val entry = exact(it, setOf("kind", "id", "value", "at", "by"), "state entry")
        val kind = text(entry["kind"], 32)
        val id = text(entry["id"], 200)
        checkValue(kind, id, entry.getValue("value"))
        Entry(kind, id, entry.getValue("value"), whole(entry["at"], YEAR_2020, nowMillis + DAY), match(entry["by"], device))
      }.getOrNull()
    }
  }

  fun entryJson(value: Entry): JsonObject = buildJsonObject {
    put("kind", value.kind); put("id", value.id); put("value", value.value); put("at", value.at); put("by", value.by)
  }

  fun stateJson(entries: List<Entry>): String = buildJsonObject {
    put("protocol", PROTOCOL); put("type", "state"); put("entries", buildJsonArray { entries.forEach { add(entryJson(it)) } })
  }.toString()

  /** The later change wins; of two at the same moment, the one from the greater device id. */
  fun isNewer(at: Long, by: String, thanAt: Long, thanBy: String): Boolean = at > thanAt || (at == thanAt && by > thanBy)

  private val codeBlock = Regex("(?m)^(`{3,})[^\\n]*\\n[\\s\\S]*?^\\1`*$")
  private val picture = Regex("""!\[(?:\\.|[^\]\\])*]\((?:<([^>\n]+)>|([^\s()<>]+))\)""")

  /** Addresses of the pictures in a finished text, in reading order, each once. */
  fun pictureAddresses(markdown: String): List<String> = picture.findAll(codeBlock.replace(markdown, ""))
    .map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.distinct()
    .filter { it.startsWith("https://", true) || it.startsWith("http://", true) }.take(MAX_PICTURES).toList()

  /** A picture is known by its address in the text. */
  fun pictureKey(address: String): String = ReaderCore.sha256Hex(address.toByteArray(Charsets.UTF_8)).take(32)
}
