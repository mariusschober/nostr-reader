package com.reader.app.core

import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

/**
 * Turns what a page draws into structure Markdown can carry: formulas, code, links, raised
 * numbers. Changes the element it is given. Mirrors chrome/src/extraction/normalize.ts, so that a
 * page shared to the phone and the same page saved in Chrome read alike.
 */
internal object HtmlStructure {
  private const val FORMULAS = ".katex-display, .katex, .math-block, .math-inline, [data-math], [data-latex], [data-tex], " +
    "mjx-container, .MathJax_Display, .MathJax, math"
  private const val BLOCK_FORMULAS = ".katex-display, .math-block, .MathJax_Display, math[display=block], mjx-container[display=true]"
  private const val BLOCK_INSIDE_LINK = "h1,h2,h3,h4,h5,h6,p,div,section,article,ul,ol,li,figure,blockquote,pre,table"
  private const val LINE_NUMBERS = ".lineno, .linenos, .line-number, .line-numbers, .line-numbers-rows, .gutter, .rouge-gutter, " +
    ".hljs-ln-numbers, button, svg, style, script"
  private val codeBlocks = setOf("div", "p", "li", "tr", "ol", "ul", "table", "section")
  private val displayStyle = Regex("""^\{\\displaystyle\s*([\s\S]*)\}$""")
  private val space = Regex("""\s+""")
  private val languageClass = Regex("""(?:^|\s)(?:language-|lang-|highlight-source-|brush:\s*)([A-Za-z0-9+#.-]{1,24})""")
  private val languageName = Regex("""[A-Za-z0-9+#.-]{1,24}""")
  private val noLanguage = setOf("none", "text", "plaintext", "plain")

  fun normalize(root: Element) {
    replaceMath(root)
    normalizeCode(root)
    joinMarks(root)
    raiseNumbers(root)
    resolveReferences(root)
  }

  private fun texOf(element: Element): String? {
    val raw = element.select("annotation").firstOrNull { it.attr("encoding").contains("tex", ignoreCase = true) }?.wholeText()
      ?: sequenceOf("data-tex", "data-latex", "data-math").map(element::attr).firstOrNull { it.isNotBlank() }
      ?: element.selectFirst("math[alttext]")?.attr("alttext")
      ?: element.attr("alttext")
    return raw.trim().replace(displayStyle, "$1").replace(space, " ").trim().ifEmpty { null }
  }

  /**
   * A formula is drawn as hundreds of positioned spans next to a hidden copy, and all of it came
   * through as text. Keep the author's own TeX instead.
   */
  private fun replaceMath(root: Element) {
    for (element in root.select(FORMULAS)) {
      if (element === root || !element.isInside(root)) continue // an outer formula already replaced it
      val tex = texOf(element)
      val block = element.`is`(BLOCK_FORMULAS) || element.closest(".katex-display, .math-block") != null
      val text = when {
        tex != null -> if (block) "$$$tex$$" else "$$tex$"
        element.normalName() == "math" -> element.text().trim().ifEmpty { null }
        else -> null
      } ?: continue
      element.replaceWith(if (block) Element("p").appendText(text) else TextNode(text))
    }
  }

  private fun Element.isInside(root: Element): Boolean {
    var node: Node? = this
    while (node != null && node !== root) node = node.parent()
    return node === root
  }

  private fun languageOf(pre: Element): String {
    for (element in listOfNotNull(pre.selectFirst("code"), pre, pre.parent(), pre.parent()?.parent())) {
      val name = element.attr("data-lang").ifEmpty { element.attr("data-language") }
        .ifEmpty { languageClass.find(element.className())?.groupValues?.get(1).orEmpty() }
      if (languageName.matches(name) && name.lowercase() !in noLanguage) return name.lowercase()
    }
    return ""
  }

  /** Source text of a code block: one line per drawn line, no labels and no line numbers. */
  private fun codeText(element: Element): String = buildString {
    fun visit(node: Node) {
      if (node is TextNode) { append(node.wholeText); return }
      if (node !is Element || node.`is`(LINE_NUMBERS)) return
      if (node.normalName() == "br") { append('\n'); return }
      val block = node.normalName() in codeBlocks
      if (block && isNotEmpty() && !endsWith('\n')) append('\n')
      node.childNodes().forEach(::visit)
      if (block && isNotEmpty() && !endsWith('\n')) append('\n')
    }
    element.childNodes().forEach(::visit)
  }

  /** Reduce every code block to plain `<pre><code class="language-x">`. */
  private fun normalizeCode(root: Element) {
    for (pre in root.select("pre")) {
      if (pre.parent()?.closest("pre") != null) continue
      val parts = pre.select("code").filter { it.parent()?.closest("code") == null }
      // The label row ("python", "Copy code") sits inside <pre>, beside <code>.
      val text = if (parts.isEmpty()) codeText(pre) else parts.joinToString("\n") { codeText(it).removeSuffix("\n") }
      val code = Element("code")
      languageOf(pre).takeIf { it.isNotEmpty() }?.let { code.addClass("language-$it") }
      code.appendText(text.trimStart('\n').trimEnd())
      pre.empty().appendChild(code)
    }
  }

  /** Editors split one bold passage into neighbours; `**a****b**` would show the stars. */
  private fun joinMarks(root: Element) {
    for (element in root.select("strong, b, em, i, del, s, strike")) {
      if (element.parent() == null) continue
      while (true) {
        val next = element.nextSibling() as? Element ?: break
        if (next.normalName() != element.normalName()) break
        next.childNodes().toList().forEach(element::appendChild)
        next.remove()
      }
    }
  }

  private val raised = mapOf('0' to '⁰', '1' to '¹', '2' to '²', '3' to '³', '4' to '⁴', '5' to '⁵', '6' to '⁶', '7' to '⁷',
    '8' to '⁸', '9' to '⁹', '+' to '⁺', '-' to '⁻', '−' to '⁻', '=' to '⁼', '(' to '⁽', ')' to '⁾', 'n' to 'ⁿ')
  private val lowered = mapOf('0' to '₀', '1' to '₁', '2' to '₂', '3' to '₃', '4' to '₄', '5' to '₅', '6' to '₆', '7' to '₇',
    '8' to '₈', '9' to '₉', '+' to '₊', '-' to '₋', '−' to '₋', '=' to '₌', '(' to '₍', ')' to '₎')

  /** "x2" for x² and "H2O" for H₂O change the meaning; other raised text stays as it is. */
  private fun raiseNumbers(root: Element) {
    for (element in root.select("sup, sub")) {
      if (element.closest("pre, code") != null) continue
      val signs = if (element.normalName() == "sup") raised else lowered
      val target = element.select("a").singleOrNull() ?: element
      val text = target.text().trim()
      if (text.length !in 1..6 || text != element.text().trim() || text.any { it !in signs }) continue
      target.empty().appendText(text.map(signs::getValue).joinToString(""))
    }
  }

  /** Links must still work away from the page they came from. */
  private fun resolveReferences(root: Element) {
    for (link in root.select("a")) {
      // A card or heading wrapped in one big link is content, not a link text.
      if (link.selectFirst(BLOCK_INSIDE_LINK) != null || (link.selectFirst("img") != null && link.text().isBlank())) {
        link.unwrap()
        continue
      }
      val address = link.absUrl("href")
      if (address.startsWith("http://", true) || address.startsWith("https://", true)) link.attr("href", address)
      else if (!link.attr("href").startsWith("#")) link.removeAttr("href")
    }
    for (image in root.select("img")) image.absUrl("src").takeIf { it.isNotEmpty() }?.let { image.attr("src", it) }
  }
}
