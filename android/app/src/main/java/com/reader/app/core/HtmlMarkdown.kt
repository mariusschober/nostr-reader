package com.reader.app.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Semantic HTML import. No scripts, CSS, network loads, or executable URLs survive.
 *
 * Every element is either a block (it stands on its own) or part of a line. The two are never mixed
 * in one string: text beside a list, a picture inside a link or a paragraph inside bold text each
 * end up as proper Markdown blocks instead of markup that runs together.
 */
object HtmlMarkdown {
  fun looksLikeHtml(text: String): Boolean = Regex(
    "(?is)<(?:!doctype\\s+html|html|body|article|section|div|p|h[1-6]|table|ul|ol|blockquote|pre|strong|em|a)(?:\\s|>)"
  ).containsMatchIn(text)

  fun convert(html: String, baseUri: String = ""): String = convert(Jsoup.parseBodyFragment(html, baseUri).body())

  /** Changes [root]: hand in a clone if the page is still needed. */
  fun convert(root: Element): String {
    root.select(DROPPED).remove()
    HtmlStructure.normalize(root)
    return dropInvisible(Writer(root).blocks(root).joinToString("\n\n")) + "\n"
  }

  /** Soft hyphens, byte order marks and control characters are never text; they split words when searched or spoken. */
  private fun dropInvisible(text: String): String =
    text.filterNot { it == '\u00ad' || it == '\ufeff' || (it.isISOControl() && it != '\n' && it != '\t') }

  private const val DROPPED = "script,style,noscript,template,iframe,object,embed,nav,svg,canvas,video,audio,map," +
    "button,select,textarea,input,progress,meter,dialog"
  private const val BLOCKS = "address,article,aside,blockquote,body,caption,center,dd,details,div,dl,dt,fieldset,figcaption,figure," +
    "footer,form,h1,h2,h3,h4,h5,h6,header,hr,legend,li,main,menu,ol,p,pre,section,summary,table,ul"
  private val spaces = Regex("""\s+""")
  private val backticks = Regex("`+")
  private const val BREAK = "\\\n"

  private val candidate = Regex("""([^\s,]\S*[^\s,])\s+(\d{2,5})w""")

  private class Writer(root: Element) {
    /** Blocks, and everything around one: `<span><p>` is a container although a span is not a block. */
    private val containers: MutableSet<Element> = Collections.newSetFromMap(IdentityHashMap())

    init {
      for (block in root.select(BLOCKS)) {
        var element: Element? = block
        while (element != null && containers.add(element) && element !== root) element = element.parent()
      }
    }

    private fun isBlock(node: Node) = node is Element && node in containers

    fun blocks(container: Node): List<String> {
      val out = mutableListOf<String>()
      var line = mutableListOf<Node>()
      fun endLine() {
        lines(line).forEach { out += it }
        line = mutableListOf()
      }
      for (child in container.childNodes()) {
        if (isBlock(child)) {
          endLine()
          out += block(child as Element)
        } else line += child
      }
      endLine()
      return out
    }

    /** Neighbouring inline nodes as paragraphs. Two breaks in a row were a paragraph on the page. */
    private fun lines(nodes: List<Node>): List<String> {
      if (nodes.isEmpty()) return emptyList()
      return inline(nodes).split(Regex("""(?:\\\n\s*){2,}""")).map { part ->
        part.split(BREAK).joinToString(BREAK) { ReaderCore.escapeLineStart(it.trim()) }.trim()
          .removePrefix(BREAK).removeSuffix("\\").trim()
      }.filter { it.isNotEmpty() }
    }

    private fun block(element: Element): List<String> = when (element.normalName()) {
      "h1", "h2", "h3", "h4", "h5", "h6" -> {
        val text = oneLine(element)
        if (text.isEmpty()) emptyList() else listOf("${"#".repeat(element.normalName()[1].digitToInt())} $text")
      }
      "hr" -> listOf("---")
      "pre" -> codeBlock(element)
      "blockquote" -> indented(blocks(element), "> ", "> ")
      "ul", "menu" -> list(element) { "- " }
      "ol" -> {
        var number = element.attr("start").toIntOrNull()?.takeIf { it in 0..999_999_999 } ?: 1
        list(element) { "${number++}. " }
      }
      "table" -> table(element)
      "dt", "summary", "legend" -> oneLine(element).let { if (it.isEmpty()) emptyList() else listOf("**$it**") }
      // A caption follows its picture as one emphasised line.
      "figcaption" -> oneLine(element).let {
        if (it.isEmpty()) emptyList() else listOf(if ('*' in it || '_' in it) it else "*$it*")
      }
      else -> blocks(element)
    }

    private fun oneLine(element: Element): String = inline(element.childNodes()).replace(BREAK, " ").replace(spaces, " ").trim()

    private fun indented(blocks: List<String>, first: String, rest: String): List<String> {
      if (blocks.isEmpty()) return emptyList()
      return listOf(blocks.joinToString("\n\n").lines()
        .mapIndexed { index, line -> (if (index == 0) first else rest) + line }.joinToString("\n") { it.trimEnd() })
    }

    private fun list(element: Element, marker: () -> String): List<String> {
      val items = element.childNodes().filter { it !is TextNode || !it.isBlank }.flatMap { child ->
        val content = if (child is Element && child.normalName() == "li") blocks(child) else blocksOf(child)
        if (content.isEmpty()) emptyList() else marker().let { indented(content, it, " ".repeat(it.length)) }
      }
      // One item per line; an item with several paragraphs keeps its own blank lines.
      return if (items.isEmpty()) emptyList() else listOf(items.joinToString("\n"))
    }

    private fun blocksOf(node: Node): List<String> = if (isBlock(node)) block(node as Element) else lines(listOf(node))

    private fun codeBlock(element: Element): List<String> {
      val code = element.wholeText().trimEnd()
      if (code.isBlank()) return emptyList()
      val language = element.selectFirst("code")?.className().orEmpty().removePrefix("language-")
      val fence = "`".repeat(maxOf(3, (backticks.findAll(code).maxOfOrNull { it.value.length } ?: 0) + 1))
      return listOf("$fence$language\n$code\n$fence")
    }

    private fun table(table: Element): List<String> {
      val rows = table.select("tr").filter { it.closest("table") === table }
        .map { row -> row.children().filter { it.normalName() == "th" || it.normalName() == "td" } }
        .filter { it.isNotEmpty() }
      if (rows.isEmpty()) return blocks(table)
      if (isLayout(table, rows)) return rows.flatten().flatMap(::blocks)
      val columns = rows.maxOf { it.size }
      fun line(cells: List<String>) = (0 until columns).joinToString(" | ", "| ", " |") { cells.getOrElse(it) { "" } }
      val caption = table.children().firstOrNull { it.normalName() == "caption" }?.let(::oneLine).orEmpty()
      val text = rows.map { row -> line(row.map(::cell)) }
      val body = (listOf(text.first(), line(List(columns) { "---" })) + text.drop(1)).joinToString("\n")
      return if (caption.isEmpty()) listOf(body) else listOf("**$caption**", body)
    }

    /** Old pages arrange a whole essay with one table; it is text, not data. */
    private fun isLayout(table: Element, rows: List<List<Element>>): Boolean {
      if (table.attr("role").lowercase() in setOf("presentation", "none")) return true
      if (table.selectFirst("th") != null) return false
      return rows.maxOf { it.size } < 2 || rows.flatten().any { cell ->
        cell.selectFirst("table, h1, h2, h3, h4") != null || cell.select("p").size > 2 || cell.text().length > 600
      }
    }

    /** One line that keeps the parts of a cell apart: the phone turns `<br>` back into lines. */
    private fun cell(cell: Element): String = blocks(cell).joinToString("\n\n")
      .replace("|", "\\|")
      .replace(Regex("""(?m)^\s*- """), "• ")
      .replace(Regex("""\\?\n(?:\s*\n)*\s*"""), "<br>")

    // ---- One line -------------------------------------------------------------------------

    private fun inline(nodes: List<Node>): String {
      val out = StringBuilder()
      for (node in nodes) appendCollapsed(out, inline(node))
      return out.toString()
    }

    /** One space between two pieces, however the page spread its white space over the tags. */
    private fun appendCollapsed(out: StringBuilder, piece: String) {
      val spaced = out.isNotEmpty() && out.last().isWhitespace()
      out.append(if (spaced) piece.trimStart(' ') else piece)
    }

    private fun inline(node: Node): String {
      if (node is TextNode) return ReaderCore.escapeInline(node.text())
      if (node !is Element) return ""
      return when (node.normalName()) {
        "br" -> BREAK
        "strong", "b" -> marked(node, "**")
        "em", "i", "cite", "dfn", "var" -> marked(node, "*")
        "s", "del", "strike" -> marked(node, "~~")
        "q" -> "“${inline(node.childNodes()).trim()}”"
        "code", "kbd", "samp", "tt" -> codeSpan(node)
        "a" -> link(node)
        "img" -> image(node)
        else -> inline(node.childNodes())
      }
    }

    private fun codeSpan(node: Element): String {
      val code = node.wholeText().replace(spaces, " ").trim()
      if (code.isEmpty()) return ""
      val fence = "`".repeat((backticks.findAll(code).maxOfOrNull { it.value.length } ?: 0) + 1)
      val gap = if (code.startsWith('`') || code.endsWith('`')) " " else ""
      return "$fence$gap$code$gap$fence"
    }

    /**
     * `**Note:**text` is no emphasis in Markdown: a mark next to punctuation on the inside must have
     * a space or punctuation on the outside. The punctuation moves out of the mark, which looks the
     * same; the stars would not.
     */
    private fun marked(node: Element, mark: String): String {
      val raw = inline(node.childNodes())
      val text = raw.trim(' ')
      if (text.isBlank() || node.parents().any { it.normalName() == node.normalName() }) return raw
      // A mark cannot reach across a line break.
      if (BREAK in text) return raw.split(BREAK).joinToString(BREAK) { part ->
        part.trim().let { if (it.isEmpty()) it else "$mark$it$mark" }
      }
      var start = raw.length - raw.trimStart(' ').length
      var end = raw.trimEnd(' ').length
      if (start == 0 && neighbour(node, Node::previousSibling, String::lastOrNull)?.isLetterOrDigit() == true)
        while (start < end && isMovable(raw, start)) start++
      if (end == raw.length && neighbour(node, Node::nextSibling, String::firstOrNull)?.isLetterOrDigit() == true)
        while (end > start && isMovable(raw, end - 1)) end--
      return if (start == end) raw else raw.take(start) + mark + raw.substring(start, end) + mark + raw.substring(end)
    }

    /** Punctuation that is not part of a link, a code span or an escape. */
    private fun isMovable(text: String, at: Int): Boolean =
      !text[at].isLetterOrDigit() && !text[at].isWhitespace() && text[at] !in "[]()<>`*_~\\" && (at == 0 || text[at - 1] != '\\')

    private fun neighbour(node: Element, step: (Node) -> Node?, edge: (String) -> Char?): Char? {
      var from: Node = node
      while (true) {
        var beside = step(from)
        while (beside != null) {
          if (isBlock(beside) || (beside is Element && beside.normalName() == "br")) return null
          val text = when (beside) { is TextNode -> beside.wholeText; is Element -> beside.wholeText(); else -> "" }
          edge(text)?.let { return it }
          beside = step(beside)
        }
        from = from.parent() ?: return null
        if (isBlock(from)) return null
      }
    }

    private fun link(node: Element): String {
      val raw = inline(node.childNodes())
      val address = ArticleParser.sanitizeUrl(node.attr("href")) ?: return raw
      val text = raw.replace(BREAK, " ").trim()
      if (text.isEmpty()) return raw
      val before = raw.takeWhile { it == ' ' }
      val after = raw.takeLastWhile { it == ' ' }
      return "$before[$text](${if (address.any { it in "()<> " }) "<${address.replace("<", "%3C").replace(">", "%3E")}>" else address})$after"
    }

    /** Pictures that stand for a character are that character; decoration without a name is left out. */
    private fun image(node: Element): String {
      val alt = node.attr("alt").replace(spaces, " ").trim().take(300)
      if (alt.isNotEmpty() && alt.length <= 8 && alt.none { it.isLetterOrDigit() || it.isWhitespace() }) return ReaderCore.escapeInline(alt)
      val address = pictureAddress(node)
      val content = node.closest("figure") != null || (node.attr("width").toIntOrNull() ?: 0) >= 200
      return when {
        address != null && (alt.isNotEmpty() || content) ->
          "![${ReaderCore.escapeInline(alt)}](${if (address.any { it in "()<> " }) "<${address.replace("<", "%3C").replace(">", "%3E")}>" else address})"
        alt.isEmpty() -> ""
        else -> "[${ReaderCore.escapeInline(alt)}]"
      }
    }

    /** The smallest version that still fills a phone's width, or whatever the page names. */
    private fun pictureAddress(node: Element): String? {
      val sets = listOf(node.attr("srcset"), node.attr("data-srcset")) +
        (node.parent()?.takeIf { it.normalName() == "picture" }?.select("> source")?.map { it.attr("srcset") }.orEmpty())
      val sized = sets.flatMap { set -> candidate.findAll(set).map { it.groupValues[1] to it.groupValues[2].toInt() } }.sortedBy { it.second }
      val chosen = sized.firstOrNull { it.second >= 960 } ?: sized.lastOrNull()
      return listOfNotNull(chosen?.first, node.attr("data-src"), node.attr("data-original"), node.attr("src")).firstNotNullOfOrNull { value ->
        if (value.isBlank() || value.startsWith("data:", true)) null
        else org.jsoup.internal.StringUtil.resolve(node.baseUri(), value.trim()).replace(" ", "%20").takeIf { it.startsWith("https://") && it.length <= 2000 && it.none(Char::isWhitespace) }
      }
    }
  }
}
