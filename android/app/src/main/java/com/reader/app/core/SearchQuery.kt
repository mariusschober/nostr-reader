package com.reader.app.core

/**
 * The spellings one search word is looked for in. SQLite's LIKE ignores case only for
 * a to z and knows nothing of umlauts, so the other spellings are tried by name.
 */
object SearchQuery {
  private const val MAX_CHARS = 60
  private const val MAX_VARIANTS = 6

  private val umlauts = mapOf('a' to 'ä', 'A' to 'Ä', 'o' to 'ö', 'O' to 'Ö', 'u' to 'ü', 'U' to 'Ü')
  private val digraphs = Regex("[aou]e", RegexOption.IGNORE_CASE)

  /** Muller and Mueller find Müller, strasse finds Straße, über finds Über. As typed comes first. */
  fun umlautVariants(raw: String): List<String> {
    val base = raw.trim().take(MAX_CHARS)
    if (base.isBlank()) return emptyList()
    val out = linkedSetOf(base)
    out += digraphs.replace(base) { umlauts.getValue(it.value[0]).toString() }
    out += base.map { umlauts[it] ?: it }.joinToString("")
    for (src in out.toList()) {
      val at = src.lowercase().indexOf("ss")
      if (at >= 0) out += src.substring(0, at) + "ß" + src.substring(at + 2)
    }
    for (src in out.toList()) if (src[0].code > 127) {
      val other = if (src[0].isLowerCase()) src[0].uppercaseChar() else src[0].lowercaseChar()
      out += other + src.substring(1)
    }
    return out.take(MAX_VARIANTS)
  }
}
