package com.reader.app.capture

import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Page furniture: consent layers, newsletter boxes, comment threads, sidebars.
 *
 * The rule that protects the reader is about what may NEVER be removed. Class names describe state
 * and layout as often as they describe a box: Substack's article is "newsletter-post", WordPress
 * puts "cookies-not-set" and "comments-open" on the page itself, themes put "right-sidebar" on
 * `<body>`. Matching words anywhere in a class deleted whole articles on those sites.
 *
 * So a name counts only when EVERY word in it belongs to the vocabulary of such boxes, and an
 * element that is or holds the article is kept whatever it is called. A missed box costs a stray
 * line; a wrong removal costs the text.
 *
 * Mirrors chrome/src/extraction/furniture.ts. Both are pinned by shared/fixtures/furniture/names.json.
 */
internal object PageFurniture {
  /** Strongest first: a box that is both is treated as the earlier kind. */
  enum class Kind { LAYER, THREAD, BOX, SIDE }

  private fun words(list: String): Set<String> = list.split(Regex("\\s+")).filterTo(HashSet()) { it.isNotEmpty() }

  private val layer = words("""cookie cookies cookiebot cookielaw cookieyes cookiebanner cookieconsent cookienotice consent gdpr
    ccpa cmp onetrust usercentrics didomi trustarc truste iubenda cmplz borlabs cybot""")
  private val thread = words("comment comments commentlist commentform kommentar kommentare disqus")
  private val box = words("""newsletter newsletters signup subscribe subscription subscriptions advert adverts advertisement
    advertisements advertising ad ads adsbygoogle anzeige anzeigen werbung sponsored related relatedposts recommended
    recommendation recommendations sharedaddy share sharing addtoany""")
  private val side = words("sidebar sidebars widget widgets")

  /** Words that may stand beside a topic word without changing what the box is. */
  private val plain = words("""banner bar notice popup pop up modal dialog overlay layer message box container wrapper wrap section
    sections area list lists thread form forms cta card cards block blocks prompt embed inline footer header module component root
    host holder panel region respond reply replies title heading count counter link links button buttons btn icon icons input field
    email inner outer top bottom left right side primary secondary unit slot placement placeholder label text info law policy
    preferences settings manager management sdk group grid row rows column col item items services save like likes social wp jetpack
    jp sd sc ui fc qc google dfp gpt mobile desktop native display styles moove""")

  /** "post-comments" is a thread; "newsletter-post" is a post. Position decides. */
  private val owner = words("article post entry story site blog content main page")
  private val related = words("related recommended")
  private val companion = words("posts articles stories content news reading topics products")
  private val threadParts = words("body content author meta date avatar metadata reply")

  private val buildHash = Regex("__(?=[^_]*[0-9A-Z])[A-Za-z0-9+/_-]{4,}$")
  private val camelCase = Regex("([a-z0-9])([A-Z])")
  private val notWord = Regex("[^\\p{L}\\p{N}]+")

  /** Lower-case words of one class name or id; build hashes and numbers dropped. */
  private fun nameWords(name: String): List<String> = name
    .replace(buildHash, "").replace(camelCase, "$1 $2").lowercase().replace(notWord, " ")
    .replace(Regex("\\bsign up\\b"), "signup")
    .split(' ')
    .map { word -> word.trimEnd { it in '0'..'9' } }
    .filter { word -> word.isNotEmpty() && word.none { it in '0'..'9' } }

  /** What kind of box one class name or id describes, or null. */
  fun nameKind(name: String): Kind? {
    val parts = nameWords(name)
    if (parts.isEmpty()) return null
    if (parts[0] == "widget" || parts[0] == "widgets") return Kind.SIDE
    var kind: Kind? = null
    var isRelated = false
    for (part in parts) {
      val topic = when (part) {
        in layer -> Kind.LAYER
        in thread -> Kind.THREAD
        in box -> Kind.BOX
        in side -> Kind.SIDE
        else -> null
      }
      when {
        topic != null -> {
          if (kind == null || topic < kind) kind = topic
          if (part in related) isRelated = true
        }
        part in plain -> Unit
        kind == null && part in owner -> Unit
        isRelated && part in companion -> Unit
        kind == Kind.THREAD && part in threadParts -> Unit
        else -> return null
      }
    }
    return kind
  }

  /** Visible characters that are not links or controls, for [root] and everything inside it. */
  fun measureProse(root: Element): IdentityHashMap<Element, Int> {
    val prose = IdentityHashMap<Element, Int>()
    var counts = IntArray(64)
    var depth = -1
    var muted = 0
    NodeTraversor.traverse(object : NodeVisitor {
      override fun head(node: Node, at: Int) {
        if (node is Element) {
          if (++depth == counts.size) counts = counts.copyOf(depth * 2)
          counts[depth] = 0
          if (node.normalName() in silent) muted++
        } else if (node is TextNode && muted == 0 && depth >= 0) {
          counts[depth] += node.wholeText.count { !it.isWhitespace() }
        }
      }

      override fun tail(node: Node, at: Int) {
        if (node !is Element) return
        if (node.normalName() in silent) muted--
        val count = counts[depth--]
        if (count == 0) return
        prose[node] = count
        if (depth >= 0) counts[depth] += count
      }
    }, root)
    return prose
  }

  private val silent = setOf("script", "style", "noscript", "template", "a", "button", "select", "textarea", "nav", "svg")

  /** Where the article is, read from structure before anything is removed. */
  class Shape internal constructor(
    /** Elements that are or hold the article, its title or the page itself. */
    val keep: Set<Element>,
    val prose: Map<Element, Int>,
    val total: Int,
    /** The article element, where the page marks one. */
    val article: Element?,
    val title: Element?,
    private val names: MutableMap<String, Kind?>,
  ) {
    /** The strongest box any of the element's own names describes, or null. */
    internal fun kindOf(element: Element): Kind? {
      var found: Kind? = null
      fun consider(name: String) {
        if (name.isEmpty()) return
        val kind = if (names.containsKey(name)) names[name] else nameKind(name).also { names[name] = it }
        if (kind != null && (found == null || kind < found!!)) found = kind
      }
      if (element.hasAttr("class")) element.attr("class").split(' ', '\t', '\n', '\r', '\u000c').forEach(::consider)
      consider(element.id())
      return found
    }

    internal fun insideBox(element: Element): Boolean = element.parents().any { kindOf(it).let { kind -> kind != null && kind != Kind.SIDE } }

    /**
     * Whether removing [element] cannot cost the article. Long comment threads and vendor lists
     * really can outweigh a short article, so for those it is enough that reading remains.
     */
    internal fun removable(element: Element, kind: Kind?): Boolean {
      if (element in keep) return false
      val chars = prose[element] ?: 0
      return chars * 2 < total || ((kind == Kind.LAYER || kind == Kind.THREAD) && total - chars >= REMAINING_PROSE)
    }
  }

  /** Enough reading left elsewhere to be sure the article is not in the box. */
  private const val REMAINING_PROSE = 400

  private val space = Regex("\\s+")
  private fun plainText(value: String): String = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
    .replace('\u00a0', ' ').replace(space, " ").trim().lowercase()

  /** Titles the page declares about itself, long enough to recognise a heading by. */
  private fun declaredTitles(doc: Document): List<String> = listOf(
    doc.selectFirst("meta[property=og:title]")?.attr("content").orEmpty(),
    doc.selectFirst("meta[name=twitter:title]")?.attr("content").orEmpty(),
    doc.title(),
  ).map(::plainText).filter { it.length >= 8 }

  fun readShape(doc: Document): Shape {
    val body = doc.body()
    val prose = measureProse(body)
    val total = prose[body] ?: 0
    fun chars(element: Element) = prose[element] ?: 0
    val keep: MutableSet<Element> = Collections.newSetFromMap(IdentityHashMap())
    val names = HashMap<String, Kind?>()
    val probe = Shape(keep, prose, total, null, null, names)

    val declared = declaredTitles(doc)
    val headings = doc.select("h1, h2, h3").take(200)
    val title = headings.firstOrNull { heading ->
      val text = plainText(heading.text())
      text.length >= 8 && declared.any { text in it } && !probe.insideBox(heading)
    } ?: doc.select("article h1, main h1").firstOrNull { !probe.insideBox(it) }
      ?: headings.firstOrNull { it.normalName() == "h1" && !probe.insideBox(it) }

    val articles = doc.select("article, [itemprop~=\\barticleBody\\b]")
    var article = title?.let { heading ->
      val above = Collections.newSetFromMap(IdentityHashMap<Element, Boolean>()).apply { add(heading); addAll(heading.parents()) }
      articles.filter { it in above }.maxByOrNull(::chars)
    }
    if (article == null || chars(article) < total * 0.25) {
      val other = articles.filter { probe.kindOf(it).let { kind -> kind == null || kind == Kind.SIDE } && !probe.insideBox(it) }.maxByOrNull(::chars)
      if (other != null && chars(other) >= total * 0.25 && chars(other) > (article?.let { chars(it) * 2 } ?: 0)) article = other
    }

    fun hold(element: Element?) {
      var node = element
      while (node != null && keep.add(node)) node = node.parent()
    }
    hold(body)
    hold(title)
    hold(article)
    doc.select("main, [role=main]").forEach(::hold)
    articles.filter { chars(it) >= total * 0.25 }.forEach(::hold)
    return Shape(keep, prose, total, article, title, names)
  }

  private val callout = Regex("""(?:^|[\s_-])(?:note|callout|admonition|tip|warning|caution|important|info|alert|starlight-aside)(?:$|[\s_-])""", RegexOption.IGNORE_CASE)

  /** A forum or discussion page: the thread is what the reader came for. */
  private fun threadIsThePage(doc: Document, shape: Shape): Boolean {
    fun isThread(element: Element) = element !in shape.keep && shape.kindOf(element) == Kind.THREAD
    val inThreads = doc.select("[class], [id]").filter { isThread(it) && it.parents().none(::isThread) }.sumOf { shape.prose[it] ?: 0 }
    return inThreads > shape.total * 0.8 && shape.total - inThreads < REMAINING_PROSE
  }

  private fun Element.isAttached() = ownerDocument() != null
  private fun Element.isInArticle() = parents().any { it.normalName() == "article" }

  /**
   * Some magazines set the pictures of the article itself into an aside, which every extractor throws
   * away. Such an aside holds nothing but figures that lead nowhere. They move out of it.
   */
  private fun freeFigures(doc: Document, shape: Shape) {
    val seen = HashSet<String>()
    for (aside in doc.select("aside")) {
      val figures = aside.select("figure:has(img)").filter { figure -> figure.parents().none { it.normalName() == "figure" } }
      if (figures.isEmpty() || aside.selectFirst("a img, form, nav") != null || shape.kindOf(aside) != null) continue
      if ((shape.prose[aside] ?: 0) - figures.sumOf { shape.prose[it] ?: 0 } > 40) continue
      // The same picture again for narrow screens has the same description.
      for (figure in figures) {
        val name = figure.selectFirst("img")!!.attr("alt").trim()
        if (seen.add(name) || name.isEmpty()) aside.before(figure)
      }
      aside.remove()
    }
  }

  /** Remove the furniture from [doc]. Elements the page itself hides go with it. */
  fun strip(doc: Document, shape: Shape) {
    val discussion = threadIsThePage(doc, shape)
    doc.select("script, style, noscript, template").remove()
    freeFigures(doc, shape)
    for (element in doc.select("[hidden], [aria-hidden=true], iframe, object, embed")) if (shape.removable(element, null)) element.remove()
    for (element in doc.select("nav, footer, aside, [role=banner], [role=contentinfo], [role=complementary]")) {
      if (!element.isAttached() || element.isInArticle()) continue
      if (element.normalName() == "aside" && callout.containsMatchIn(element.className())) continue
      if (shape.removable(element, null)) element.remove()
    }
    for (element in doc.select("[class], [id]")) {
      if (element in shape.keep) continue
      val kind = shape.kindOf(element) ?: continue
      if (!element.isAttached() || (kind == Kind.SIDE && element.isInArticle()) || (kind == Kind.THREAD && discussion)) continue
      if (shape.removable(element, kind)) element.remove()
    }
  }
}
