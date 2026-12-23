package com.reader.app.data

import android.content.Context
import android.content.SharedPreferences
import com.reader.app.cursor.SemanticCursor

/** Resolved “open at match” target. All offsets are rendered-text UTF-16. */
data class SearchHit(
  val documentId: String,
  val part: Int,
  val cursor: SemanticCursor,
  val endRendered: Int,
  val term: String,
)

/** Local-only recent searches. Never leaves the device. */
class RecentsStore(context: Context) {
  private val prefs: SharedPreferences =
    context.getSharedPreferences("reader_search", Context.MODE_PRIVATE)

  fun recents(): List<String> =
    prefs.getString(KEY_RECENTS, "").orEmpty().split(UNIT_SEP).filter { it.isNotBlank() }.take(MAX_RECENTS)

  fun record(raw: String) {
    val q = raw.trim().take(100).replace("\u001F", "")
    if (q.length < 2) return
    val rest = recents().filterNot { it.equals(q, ignoreCase = true) }.take(MAX_RECENTS - 1)
    prefs.edit().putString(KEY_RECENTS, (listOf(q) + rest).joinToString(UNIT_SEP.toString())).apply()
  }

  fun remove(raw: String) {
    prefs.edit().putString(KEY_RECENTS, recents().filterNot { it == raw }.joinToString(UNIT_SEP.toString())).apply()
  }

  fun clear() {
    prefs.edit().remove(KEY_RECENTS).apply()
  }

  companion object {
    const val MAX_RECENTS = 8
    private const val KEY_RECENTS = "recent_queries"
    private const val UNIT_SEP = "\u001F"
  }
}

class SearchRepository(
  private val db: ReaderDb,
  private val articles: ArticleRepository,
) {
  /**
   * Resolve a document hit to a rendered reader position. Returns null when
   * anything is missing — callers open at the article start instead.
   */
  suspend fun matchOffset(documentId: String, queryText: String): SearchHit? {
    val terms = com.reader.app.core.SearchTerms.parse(queryText)
    for (term in terms) {
      val hit = ArticleNavigation(articles, db).matchPage(documentId, term, firstOnly = true).matches.firstOrNull() ?: continue
      return SearchHit(documentId, hit.part, hit.cursor, hit.textEnd ?: 0, term)
    }
    return null
  }
}
