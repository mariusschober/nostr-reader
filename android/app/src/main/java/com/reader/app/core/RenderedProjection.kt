package com.reader.app.core

import com.reader.app.cursor.SemanticCursor
import java.text.BreakIterator
import java.util.Locale

const val RENDERED_PROJECTION_VERSION = 2

enum class TextKind { PARAGRAPH, HEADING, CODE, TABLE, FOOTNOTE, DIVIDER }
enum class TextStyle { BOLD, ITALIC, STRIKE, CODE, LINK, FOOTNOTE_REF }
data class TableCell(val start: Int, val end: Int)
data class ProjectedTable(val rows: List<List<TableCell>>)
/** Where the text of a picture stands, and the address the picture had. */
data class ProjectedPicture(val start: Int, val end: Int, val url: String, val depth: Int)
data class ProjectedStyle(val start: Int, val end: Int, val style: TextStyle, val value: String? = null)
data class ProjectedBlock(
  val id: String, val start: Int, val end: Int, val bodyStart: Int, val bodyEnd: Int,
  val kind: TextKind, val depth: Int = 0, val level: Int = 0, val quote: Boolean = false,
  val canonical: CanonicalRange? = null,
)

/** All offsets are UTF-16 in rendered text. Markdown source ranges are separate. */
data class RenderedProjection(
  val text: String,
  val blocks: List<ProjectedBlock>,
  val styles: List<ProjectedStyle>,
  val sourceRanges: Map<String, CanonicalRange>,
  val tables: List<ProjectedTable> = emptyList(),
  val pictures: List<ProjectedPicture> = emptyList(),
) {
  private val byId = blocks.associateBy { it.id }
  val graphemes by lazy(LazyThreadSafetyMode.NONE) { Graphemes(text) }

  fun block(id: String): ProjectedBlock? = byId[id]

  fun offset(blockId: String?, localOffset: Int): Int {
    var block = byId[blockId]
    if (block == null) sourceRanges[blockId]?.let { range ->
      block = blocks.firstOrNull { it.canonical?.startUtf16?.let { start -> start >= range.startUtf16 && start <= range.endUtf16 } == true }
    }
    return block?.let { it.start + localOffset.coerceIn(0, it.end - it.start) } ?: 0
  }

  fun cursor(documentId: String, at: Int): SemanticCursor {
    if (blocks.isEmpty()) return SemanticCursor.start(documentId)
    val offset = at.coerceIn(0, text.length)
    var lo = 0; var hi = blocks.lastIndex
    while (lo < hi) {
      val mid = (lo + hi + 1) / 2
      if (blocks[mid].start <= offset) lo = mid else hi = mid - 1
    }
    val block = blocks[lo]
    return SemanticCursor(documentId, block.id, (offset - block.start).coerceIn(0, block.end - block.start))
  }

  fun range(start: Int, end: Int): IntRange? {
    val a = graphemes.floor(minOf(start, end).coerceIn(0, text.length))
    val b = graphemes.ceil(maxOf(start, end).coerceIn(0, text.length))
    return if (a < b && (a until b).any { !text[it].isWhitespace() }) a until b else null
  }
}

object RenderedText {
  fun project(article: ParsedArticle): RenderedProjection = project(article.blocks, article.canonicalRanges)

  fun project(blocks: List<ArticleBlock>, sourceRanges: Map<String, CanonicalRange> = emptyMap()): RenderedProjection {
    val text = StringBuilder()
    val projected = mutableListOf<ProjectedBlock>()
    val styles = mutableListOf<ProjectedStyle>()
    val tables = mutableListOf<ProjectedTable>()
    val pictures = mutableListOf<ProjectedPicture>()
    fun inlines(items: List<Inline>, depth: Int) {
      for (item in items) {
        val start = text.length
        when (item) {
          is Inline.Text -> text.append(item.text)
          is Inline.Strong -> { inlines(item.inlines, depth); styles += ProjectedStyle(start, text.length, TextStyle.BOLD) }
          is Inline.Emphasis -> { inlines(item.inlines, depth); styles += ProjectedStyle(start, text.length, TextStyle.ITALIC) }
          is Inline.Strike -> { inlines(item.inlines, depth); styles += ProjectedStyle(start, text.length, TextStyle.STRIKE) }
          is Inline.InlineCode -> { text.append(item.code); styles += ProjectedStyle(start, text.length, TextStyle.CODE) }
          is Inline.Link -> { inlines(item.inlines, depth); styles += ProjectedStyle(start, text.length, TextStyle.LINK, item.url) }
          is Inline.Image -> { text.append(item.text); pictures += ProjectedPicture(start, text.length, item.url, depth) }
          is Inline.FootnoteRef -> {
            text.append("[${item.label}]")
            styles += ProjectedStyle(start, text.length, TextStyle.FOOTNOTE_REF, "#^" + item.label)
          }
        }
      }
    }
    fun walk(items: List<ArticleBlock>, depth: Int = 0, quoted: Boolean = false, marker: String = "") {
      for ((index, block) in items.withIndex()) {
        val prefix = if (index == 0) marker else ""
        when (block) {
          is ArticleBlock.BulletList -> block.items.forEach { walk(it.blocks, depth + 1, quoted, "•  ") }
          is ArticleBlock.OrderedList -> block.items.forEachIndexed { i, item -> walk(item.blocks, depth + 1, quoted, "${block.start + i}.  ") }
          is ArticleBlock.Quote -> walk(block.blocks, depth + 1, true, prefix)
          else -> {
            val start = text.length
            text.append(prefix)
            val bodyStart = text.length
            val kind = when (block) {
              is ArticleBlock.Paragraph -> { inlines(block.inlines, depth); TextKind.PARAGRAPH }
              is ArticleBlock.Heading -> { inlines(block.inlines, depth); TextKind.HEADING }
              is ArticleBlock.CodeBlock -> { text.append(block.code.trimEnd('\n')); TextKind.CODE }
              is ArticleBlock.Table -> {
                val cells = mutableListOf<List<TableCell>>()
                for ((rowIndex, row) in (listOf(block.header) + block.rows).withIndex()) {
                  if (rowIndex > 0) text.append('\n')
                  val rowStart = text.length
                  cells += row.mapIndexed { column, cell ->
                    if (column > 0) text.append("  │  ")
                    val cellStart = text.length
                    // Columns stand side by side, so one row stays one line.
                    text.append(if ('\n' in cell) cell.trim().replace("\n• ", "  • ").replace("\n", " · ") else cell)
                    TableCell(cellStart, text.length)
                  }
                  if (rowIndex == 0) styles += ProjectedStyle(rowStart, text.length, TextStyle.BOLD)
                }
                tables += ProjectedTable(cells)
                TextKind.TABLE
              }
              is ArticleBlock.Image -> {
                // Honest offline placeholder: describe the image, and where a
                // source URL exists make the caption a real link — "tap to
                // view" routes through the standard link pipeline instead of
                // reading like an error.
                text.append(block.alt.ifBlank { "Image" })
                if (block.url.isNotBlank()) {
                  val labelStart = text.length
                  text.append("\n[Image — tap to view]")
                  styles += ProjectedStyle(labelStart, text.length, TextStyle.LINK, block.url)
                }
                TextKind.PARAGRAPH
              }
              is ArticleBlock.Footnotes -> { text.append(block.items.mapIndexed { i, value -> "[${i + 1}] $value" }.joinToString("\n")); TextKind.FOOTNOTE }
              is ArticleBlock.Divider -> { text.append('—'); TextKind.DIVIDER }
              else -> error("Container handled above")
            }
            val bodyEnd = text.length
            text.append("\n\n")
            projected += ProjectedBlock(block.id, start, text.length, bodyStart, bodyEnd, kind, depth,
              (block as? ArticleBlock.Heading)?.level ?: 0, quoted, sourceRanges[block.id])
          }
        }
      }
    }
    walk(blocks)
    return RenderedProjection(text.toString(), projected, styles.filter { it.end > it.start }, sourceRanges, tables, pictures)
  }
}

/** Platform character boundaries plus emoji sequences older BreakIterators split. */
class Graphemes(private val text: String) {
  // Plain ASCII (apart from CRLF) needs no boundary table. A Unicode section
  // uses one bit per UTF-16 offset and a single forward pass over the iterator.
  private val boundaries: java.util.BitSet? = if (text.all { it.code < 128 } && !text.contains("\r\n")) null else buildBoundaries()

  private fun buildBoundaries(): java.util.BitSet {
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    val out = java.util.BitSet(text.length + 1)
    out.set(0)
    var boundary = iterator.next()
    var at = 0; var regionalRun = 0
    while (at < text.length) {
      val cp = text.codePointAt(at)
      regionalRun = if (cp in 0x1F1E6..0x1F1FF) regionalRun + 1 else 0
      at += Character.charCount(cp)
      if (at >= text.length) break
      val next = text.codePointAt(at)
      val type = Character.getType(next)
      val joins = cp == 0x200D || next == 0x200D ||
        next in 0x1F3FB..0x1F3FF || next in 0xFE00..0xFE0F || next in 0xE0100..0xE01EF ||
        next in 0xE0020..0xE007F || type == Character.NON_SPACING_MARK.toInt() ||
        type == Character.COMBINING_SPACING_MARK.toInt() || type == Character.ENCLOSING_MARK.toInt() ||
        (regionalRun % 2 == 1 && next in 0x1F1E6..0x1F1FF) || (cp == 13 && next == 10)
      while (boundary != BreakIterator.DONE && boundary < at) boundary = iterator.next()
      if (!joins && boundary == at) out.set(at)
    }
    out.set(text.length)
    return out
  }

  fun floor(offset: Int): Int {
    val at = offset.coerceIn(0, text.length)
    return boundaries?.previousSetBit(at) ?: at
  }

  fun ceil(offset: Int): Int {
    val at = offset.coerceIn(0, text.length)
    return boundaries?.nextSetBit(at) ?: at
  }
}
