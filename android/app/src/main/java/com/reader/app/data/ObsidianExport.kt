package com.reader.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports highlights grouped by article into Obsidian-compatible Markdown notes
 * with YAML frontmatter, color tags, and importance markers.
 */
object ObsidianExport {
  private val isoFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(ZoneOffset.UTC)

  fun safeFilename(title: String, fallbackId: String): String {
    val cleaned = title
      .replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()
      .take(80)
    return if (cleaned.isNotEmpty()) "$cleaned.md" else "${fallbackId.take(12)}.md"
  }

  private fun yamlEscape(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

  fun sanitizeTag(label: String): String? {
    val cleaned = label.trim().lowercase(java.util.Locale.ROOT)
      .replace(Regex("[\\s/]+"), "-")
      .replace(Regex("[^a-z0-9_-]"), "")
      .trim('-')
    return cleaned.takeIf { it.isNotEmpty() }
  }

  fun renderArticleNote(
    sourceTitle: String,
    sourceUrl: String?,
    highlights: List<HighlightEntity>,
    exportedAtMillis: Long = System.currentTimeMillis(),
    labels: List<String> = emptyList(),
  ): String {
    val sb = StringBuilder()
    sb.append("---\n")
    sb.append("title: ").append(yamlEscape(sourceTitle)).append('\n')
    if (!sourceUrl.isNullOrBlank()) {
      sb.append("source: ").append(yamlEscape(sourceUrl)).append('\n')
    }
    sb.append("exported_at: ").append(isoFormatter.format(Instant.ofEpochMilli(exportedAtMillis))).append('\n')
    sb.append("highlights: ").append(highlights.size).append('\n')
    val tags = buildList {
      add("reader")
      add("highlights")
      labels.mapNotNull(::sanitizeTag).forEach { if (it !in this) add(it) }
    }
    sb.append("tags:\n")
    tags.forEach { sb.append("  - ").append(it).append('\n') }
    sb.append("---\n\n")
    sb.append("# ").append(sourceTitle).append("\n\n")
    if (!sourceUrl.isNullOrBlank()) {
      sb.append("[Original source](").append(sourceUrl).append(")\n\n")
    }
    for (quote in highlights.sortedBy { it.createdAt }) {
      val badge = buildList {
        add(quote.color.lowercase())
        if (quote.important) add("important")
      }.joinToString(" · ")
      quote.quote.trim().lineSequence().forEach { line ->
        sb.append("> ").append(line).append('\n')
      }
      sb.append("\n_").append(badge).append(" — ")
        .append(isoFormatter.format(Instant.ofEpochMilli(quote.createdAt)).substring(0, 10))
        .append("_\n\n")
    }
    return sb.toString()
  }

  fun buildZip(
    highlights: List<HighlightEntity>,
    exportedAtMillis: Long = System.currentTimeMillis(),
    labelsByDoc: Map<String, List<String>> = emptyMap(),
  ): ByteArray {
    val grouped = highlights.groupBy { it.documentId }
    val out = ByteArrayOutputStream()
    val usedNames = mutableSetOf<String>()
    ZipOutputStream(out).use { zip ->
      for ((docId, quotes) in grouped) {
        val first = quotes.first()
        var name = safeFilename(first.sourceTitle, docId)
        if (!usedNames.add(name.lowercase())) {
          name = name.removeSuffix(".md") + " (${docId.take(6)}).md"
          usedNames.add(name.lowercase())
        }
        val content = renderArticleNote(
          first.sourceTitle,
          first.sourceUrl,
          quotes,
          exportedAtMillis,
          labels = labelsByDoc[docId].orEmpty(),
        )
        zip.putNextEntry(ZipEntry("Reader Highlights/$name"))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
      }
    }
    return out.toByteArray()
  }

  suspend fun exportZip(db: ReaderDb): Pair<Int, ByteArray> = withContext(Dispatchers.IO) {
    val all = mutableListOf<HighlightEntity>()
    var offset = 0
    while (true) {
      val page = db.highlights().exportPage(100, offset)
      if (page.isEmpty()) break
      all += page
      offset += page.size
    }
    val labelNameById = db.labels().allLabels().associate { it.labelId to it.name }
    val labelsByDoc = db.labels().allPairs()
      .groupBy({ it.documentId }, { labelNameById[it.labelId] })
      .mapValues { (_, names) -> names.filterNotNull() }
    all.size to buildZip(all, labelsByDoc = labelsByDoc)
  }
}
