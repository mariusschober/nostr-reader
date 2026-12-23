package com.reader.app.sync

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.reader.app.capture.CaptureRepository
import com.reader.app.capture.CaptureUrlPolicy
import com.reader.app.capture.ShareClassification
import com.reader.app.capture.ShareIntentClassifier
import com.reader.app.core.BoundedText
import com.reader.app.core.ReaderCore
import com.reader.app.data.DocumentEntity
import com.reader.app.data.ReaderDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Local ingestion: share / process-text / file. Always ends in rendered state. */
object Ingest {
  /** What became of something the reader added. */
  sealed interface Saved {
    val message: String
    data class Article(val documentId: String, val again: Again?) : Saved {
      override val message: String get() = again?.message ?: "Added to Reader"
    }
    data class Link(val requestId: String) : Saved {
      override val message: String get() = "Link saved — fetching article"
    }
  }

  /** The same article was in the library before. */
  enum class Again(val message: String) {
    MOVED("Already in Reader. Moved back to Inbox."),
    THERE("Already in your Inbox."),
  }

  /** The one way in for shares and pastes: a link is fetched, everything else becomes an article. */
  suspend fun save(ctx: Context, shared: SharedContent, db: ReaderDb = ReaderDb.get(ctx)): Saved {
    val link = withContext(Dispatchers.Default) {
      if (shared.isHtml || com.reader.app.core.HtmlMarkdown.looksLikeHtml(shared.text)) onlyLink(shared.text, shared.subject)
      else when (val kind = ShareIntentClassifier.classify(shared.text, shared.subject, ::looksLikeMarkdown)) {
        is ShareClassification.SingleUrl -> kind.url to kind.titleHint
        is ShareClassification.SubjectPlusUrl -> kind.url to kind.titleHint
        else -> null
      }
    }
    if (link != null) {
      // Stored before any network use, and before the reader is told that it is saved.
      return Saved.Link(CaptureRepository(db).getOrCreate(link.first, link.second, shared.sourceType).requestId)
    }
    return if (shared.isHtml) importHtml(ctx, shared.text, shared.sourceType, shared.subject, db)
    else importSharedText(ctx, shared.text, shared.sourceType, shared.subject, db)
  }

  /** HTML that holds one link and at most its title, which is how some apps share a page. */
  internal fun onlyLink(html: String, subject: String?): Pair<String, String?>? {
    val body = org.jsoup.Jsoup.parse(html).body()
    if (body.select("img[src], table, pre, ul, ol").isNotEmpty()) return null
    val target = body.select("a[href]").map { it.attr("href").trim() }.distinct().singleOrNull() ?: return null
    val words = body.text().trim()
    if (words.length > 200 || !CaptureUrlPolicy.isSupportedHttpUrl(target)) return null
    val beside = words.replace(body.selectFirst("a[href]")!!.text(), "").trim()
    // A sentence around the link is something someone wrote, not the name of a page.
    if (ShareIntentClassifier.sentenceCount(beside) >= 2 || beside.length > 120) return null
    return target to (subject?.trim()?.ifBlank { null } ?: words.takeUnless { it.isBlank() || "://" in it })
  }

  /** Recognize parsed Markdown structure, including compact tables and inline formatting. */
  fun looksLikeMarkdown(raw: String): Boolean {
    if (raw.isBlank()) return false
    return com.reader.app.core.ArticleParser.parse(raw).any { block ->
      when (block) {
        is com.reader.app.core.ArticleBlock.Paragraph -> block.inlines.any { it !is com.reader.app.core.Inline.Text }
        else -> true
      }
    }
  }

  /** Single paste entry: HTML and markdown stay structured, anything else is literal text. */
  suspend fun importPasted(ctx: Context, rawText: String): Saved.Article = withContext(Dispatchers.Default) {
    BoundedText.requireSize(rawText)
    val text = rawText.trim()
    require(text.isNotEmpty()) { "empty paste" }
    if (com.reader.app.core.HtmlMarkdown.looksLikeHtml(text)) {
      importHtml(ctx, text, "paste")
    } else if (looksLikeMarkdown(text)) {
      commit(ctx, text, "paste", null)
    } else {
      importPlainText(ctx, text, "paste", null)
    }
  }

  suspend fun importPlainText(ctx: Context, rawText: String, sourceType: String, title: String? = null, db: ReaderDb = ReaderDb.get(ctx)): Saved.Article = withContext(Dispatchers.Default) {
    BoundedText.requireSize(rawText)
    val escaped = ReaderCore.escapePlainText(rawText.trim())
    // Preserve the sender line structure: single newlines become hard breaks
    // (canonicalize runs first and trims trailing whitespace, so add breaks after).
    val canonical = ReaderCore.canonicalize(escaped + "\n")
    val rebuilt = buildString {
      var previous: String? = null
      for (line in canonical.lineSequence()) {
        previous?.let {
          append(it)
          if (it.isNotBlank() && line.isNotBlank()) append("\\")
          append("\n")
        }
        previous = line
      }
      previous?.let { append(it) }
    }
    commit(ctx, rebuilt, sourceType, title ?: firstLineTitle(rawText), db)
  }

  suspend fun importHtml(ctx: Context, html: String, sourceType: String, title: String? = null, db: ReaderDb = ReaderDb.get(ctx)): Saved.Article = withContext(Dispatchers.Default) {
    BoundedText.requireSize(html)
    commit(ctx, com.reader.app.core.HtmlMarkdown.convert(html), sourceType, title?.trim()?.ifBlank { null }, db)
  }

  suspend fun importFile(ctx: Context, uri: Uri, name: String, db: ReaderDb = ReaderDb.get(ctx)): Saved.Article = withContext(Dispatchers.IO) {
    val text = ctx.contentResolver.openInputStream(uri)?.use { BoundedText.readUtf8(it) }
      ?: throw IllegalArgumentException("Unreadable file")
    val displayName = runCatching {
      ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
      }
    }.getOrNull() ?: name
    val mimeType = ctx.contentResolver.getType(uri)
    if (mimeType == "text/html" || displayName.endsWith(".html", ignoreCase = true) || displayName.endsWith(".htm", ignoreCase = true)) {
      importHtml(ctx, text, "file", null, db)
    } else if (displayName.endsWith(".txt", ignoreCase = true)) {
      importPlainText(ctx, text, "file", displayName.substringAfterLast('/'), db)
    } else {
      commit(ctx, text, "file", displayName.substringAfterLast('/'), db)
    }
  }

  suspend fun importSharedText(ctx: Context, text: String, sourceType: String, title: String? = null, db: ReaderDb = ReaderDb.get(ctx)): Saved.Article = withContext(Dispatchers.Default) {
    BoundedText.requireSize(text)
    when {
      com.reader.app.core.HtmlMarkdown.looksLikeHtml(text) -> importHtml(ctx, text, sourceType, title, db)
      looksLikeMarkdown(text) -> commit(ctx, text, sourceType, title, db)
      else -> importPlainText(ctx, text, sourceType, title, db)
    }
  }

  /** [stream] is a file another app shares; its text is read when the share is stored. */
  data class SharedContent(val text: String, val subject: String?, val isHtml: Boolean, val sourceType: String, val stream: Uri? = null)

  fun handleIntentText(intent: Intent): SharedContent? {
    val selection = intent.action == Intent.ACTION_PROCESS_TEXT
    if (!selection && intent.action != Intent.ACTION_SEND) return null
    val plain = intent.getCharSequenceExtra(if (selection) Intent.EXTRA_PROCESS_TEXT else Intent.EXTRA_TEXT)
    val html = if (selection) null else intent.getStringExtra(Intent.EXTRA_HTML_TEXT)?.takeIf { it.isNotBlank() }
    val useHtml = !selection && (intent.type?.substringBefore(';')?.trim().equals("text/html", true) || (html != null && plain.isNullOrBlank()))
    val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.take(500)
    val text = (if (useHtml) html ?: plain else plain)?.takeIf { it.isNotBlank() }?.toString()
    if (text == null) {
      if (selection) return null
      @Suppress("DEPRECATION")
      val stream = intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri ?: return null
      // Only another app's provider. A file path could point into Reader's own private folder.
      if (stream.scheme != "content") return null
      return SharedContent("", subject, false, "file", stream)
    }
    // Some apps say text/html and send a bare link or plain words.
    return SharedContent(text, subject, useHtml && '<' in text, if (selection) "android-process-text" else "android-share")
  }

  private suspend fun commit(
    ctx: Context,
    markdown: String,
    sourceType: String,
    title: String?,
    db: ReaderDb = ReaderDb.get(ctx),
    sourceName: String? = null,
    sourceUrl: String? = null,
    author: String? = null,
  ): Saved.Article = withContext(Dispatchers.Default) {
    BoundedText.requireSize(markdown)
    val canonical = ReaderCore.canonicalize(markdown)
    BoundedText.requireSize(canonical)
    val id = ReaderCore.documentId(canonical)
    if (db.documents().exists(id)) {
      val now = System.currentTimeMillis()
      val moved = db.documents().returnToInbox(id, now, now) > 0
      return@withContext Saved.Article(id, if (moved) Again.MOVED else Again.THERE)
    }
    val resolvedTitle = title?.take(500)
      ?: canonical.lineSequence().firstOrNull { Regex("^#{1,6}\\s+").containsMatchIn(it) }?.replaceFirst(Regex("^#{1,6}\\s+"), "")?.trim()?.take(500)
      ?: "Untitled"
    val now = System.currentTimeMillis()
    db.insertDocumentIndexed(
      DocumentEntity(
        documentId = id, title = resolvedTitle, sourceType = sourceType,
        sourceName = sourceName?.take(200), sourceUrl = sourceUrl?.take(2048), author = author?.take(300), publishedAt = null,
        capturedAt = now, language = null, canonicalMarkdown = canonical,
        wordCount = ReaderCore.wordCount(canonical), parserVersion = 1,
        state = "unread", progressBlockId = "b0",
        progressCharOffset = 0, progressFraction = 0f,
        lastOpenedAt = 0L, createdAt = now, updatedAt = now,
      ),
    )
    Saved.Article(id, null)
  }

  private fun firstLineTitle(t: String): String =
    t.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(120) ?: "Shared text"
}
