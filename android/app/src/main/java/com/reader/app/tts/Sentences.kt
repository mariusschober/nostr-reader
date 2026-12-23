package com.reader.app.tts

/**
 * Where one spoken sentence ends and the next begins. A full stop alone says little:
 * "3.5", "Dr. Meyer", "z. B." and "example.com" all have one in the middle. The rule is
 * written out here instead of taken from BreakIterator, which answers differently on
 * every Android version.
 */
internal object Sentences {
  /** Never the last word of a sentence. */
  private val titles = setOf("mr", "mrs", "ms", "dr", "prof", "st", "vs", "cf", "ca", "approx", "bzw", "vgl", "hr", "fr",
    "gen", "sen", "rep", "gov", "capt", "lt", "col", "sgt", "e.g", "i.e", "z.b", "d.h", "u.a", "u.s", "u.k", "v.a", "z.t", "sog", "ggf", "evtl", "inkl", "bspw")
  /** Only an abbreviation in front of a number: "No. 5", "S. 12". */
  private val counted = setOf("no", "nr", "art", "abs", "vol", "fig", "pp", "p", "s", "ch", "sec", "bd", "kap", "abb", "tab")
  private const val STOPS = ".!?…"
  private const val WIDE_STOPS = "。！？"
  private const val CLOSERS = "\"'”’»“‘«)]}›‹」』）】"

  fun ranges(text: CharSequence): List<IntRange> {
    val out = mutableListOf<IntRange>()
    var start = 0
    fun close(end: Int) {
      if ((start until end).any { !text[it].isWhitespace() && text[it] !in STOPS && text[it] !in WIDE_STOPS }) out += start until end
      start = end
    }
    var at = 0
    while (at < text.length) {
      val char = text[at]
      if (char == '\n') { close(at); at++; continue }
      if (char !in STOPS && char !in WIDE_STOPS) { at++; continue }
      var end = at + 1
      while (end < text.length && (text[end] in STOPS || text[end] in WIDE_STOPS)) end++
      val wide = text[end - 1] in WIDE_STOPS
      val dots = end - at
      while (end < text.length && text[end] in CLOSERS) end++
      if (wide || endsHere(text, at, end, single = dots == 1 && char == '.')) close(end)
      at = end
    }
    close(text.length)
    return out
  }

  private fun endsHere(text: CharSequence, stop: Int, end: Int, single: Boolean): Boolean {
    if (end >= text.length) return true
    if (!text[end].isWhitespace()) return false
    var next = end
    while (next < text.length && text[next].isWhitespace()) {
      if (text[next] == '\n') return true
      next++
    }
    if (next >= text.length) return true
    // "approx. five", and also: "Really?" he said.
    if (text[next].isLowerCase()) return false
    if (!single) return true
    var from = stop
    while (from > 0 && (text[from - 1].isLetterOrDigit() || text[from - 1] == '.')) from--
    val word = text.subSequence(from, stop).toString().lowercase()
    return when {
      word in titles -> false
      word in counted && text[next].isDigit() -> false
      // An initial, "z. B.", or a numbered day: "J. S. Bach", "am 3. Oktober".
      word.length == 1 && word[0].isLetter() -> false
      word.length <= 2 && word.isNotEmpty() && word.all { it.isDigit() } && !text[next].isDigit() -> false
      else -> true
    }
  }
}
