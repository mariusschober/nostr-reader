package com.reader.app.capture

import com.reader.app.core.HtmlMarkdown
import com.reader.app.core.HtmlStructure
import com.reader.app.core.ReaderCore
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Static article extraction on the existing Jsoup + HtmlMarkdown foundation.
 *
 * Deliberately NOT [com.reader.app.sync.Ingest.importHtml] (which converts the
 * whole page including nav/ads). [PageFurniture] first finds where the article
 * is and then removes what surrounds it, never the other way round. The text is
 * converted with the safe text-only [HtmlMarkdown] converter, and empty / login /
 * paywall / interstitial / JS-only pages are rejected so they become
 * honestly-labeled link fallbacks instead of fake articles.
 *
 * No JavaScript is executed. No subresources are fetched.
 */
object ArticleExtractor {
  data class ExtractedArticle(
    val title: String,
    val markdown: String,
    val author: String?,
    val language: String?,
    val wordCount: Int,
  )

  /** Thrown when static extraction cannot produce a usable article. */
  class ExtractionFailed(code: String, message: String, val title: String? = null) : Exception("$code: $message") {
    val errorCode: String = code
  }

  // Parser-complexity guards.
  const val MAX_ELEMENTS = 60_000

  /** A page that shows this much of its article is not a login wall, whatever else is on it. */
  private const val WHOLE_ARTICLE_CHARS = 1_200

  /**
   * Exact names of encyclopedia/CMS chrome, stripped even inside `<main>` and
   * `<article>`. Words inside a class name are [PageFurniture]'s business. Every selector below was grounded against the live
   * `en.wikipedia.org/wiki/Reading` Parsoid HTML (2026-09-09): the toolbar
   * with Article/Talk tabs, revision dialog, tagline, hatnotes, TOC, edit
   * links, citations, reference lists, navboxes, category footer and print
   * footer all live inside `<main id="content">` and all survived v1.
   */
  private val chromeSelectors = listOf(
    // Page toolbar with namespace/view tabs (inside <main> on MediaWiki).
    ".vector-page-toolbar", "#p-associated-pages", "#p-views", "#p-cactions",
    ".vector-menu-tabs",
    // Revision/version dialogs and indicators.
    "#mw-fr-revision-details", "[class*=\"mw-fr-\"]",
    // Tagline, jump links, table of contents.
    "#siteSub", ".mw-jump-link", ".toc", "#toc",
    "nav.vector-toc-landmark", "#mw-panel-toc-list", ".vector-toc",
    // Notices, disambiguation previews, print-only content.
    ".hatnote", ".shortdescription", ".noprint", ".ambox", ".sistersitebox",
    ".printfooter",
    // Reference data boxes (not article prose; decided: drop, not condense).
    "table.infobox", ".portalbox", ".authority-control",
    // Navigation boxes and sidebars.
    "table.navbox", "div.navbox", ".navbox", "table.sidebar",
    // Category footer link dump.
    "#catlinks", "#mw-normal-catlinks", "#mw-hidden-catlinks", ".catlinks",
    // Per-section edit controls.
    "span.mw-editsection",
    // Inline citation markers and their backlinks (decided: drop from prose;
    // the reference list itself is dropped below, not kept as endnotes).
    "sup.mw-ref", "sup.reference",
    "span.cite-bracket", ".mw-cite-backlink",
    // Reference lists (bibliography tails, not the argument).
    "div.mw-references-wrap", "ol.mw-references", "ol.references",
    // Post footers (tag/category lines) and post-navigation wrappers that
    // are not <nav> elements (those already die in conversion).
    ".entry-footer", ".wp-block-post-navigation-link",
    // Gutenberg post-meta blocks: date, category/tag term lines (the title
    // block itself is never touched).
    ".wp-block-post-date", ".wp-block-post-terms",
    "div.taxonomy-category", "div.taxonomy-post_tag",
    // WordPress/blog chrome (grounded on a live WordPress post whose v1
    // payload ended in a tag cloud plus Like/related/comment widgets):
    // header meta (date/category/read-time live here, not in the prose),
    // tag clouds and tag footers, share/like widgets, related-posts
    // carousels, prev/next navigation, comment threads and reply forms,
    // author bio boxes.
    ".entry-meta", ".post-meta", ".entry-header-meta",
    ".tagcloud", ".wp-block-tag-cloud", ".tags-links",
    ".sharedaddy", ".sd-like", ".sd-sharing",
    ".jp-relatedposts", ".related-posts", "#related-posts",
    ".post-navigation", ".nav-links",
    "#respond", ".comment-respond", "#comments", ".comments-area",
    ".author-box", ".author-bio", ".author-info",
    // Observed on web.dev: publisher controls nested inside the article/H1.
    // Remove these identified widgets before extracting the title and prose.
    ".devsite-banner", ".devsite-article-meta", ".devsite-page-title-meta",
    "devsite-actions", "devsite-toc", "devsite-feedback",
  ).joinToString(", ")
  private const val CITATION_LINKS = "a[href*=cite_note], a[href*=cite_ref]"

  /**
   * Appendix sections pruned from the chosen candidate: link dumps and
   * metadata that follow the article proper. Matched on heading text,
   * English and German.
   */
  private val appendixHeading = Regex(
    """^(see also|further reading|external links?|references?|notes?|footnotes?|bibliography|sources?|cited works|works cited|gallery|further literature)$""",
    RegexOption.IGNORE_CASE,
  )
  private val appendixHeadingDe = Regex(
    """^(siehe auch|weblinks?|einzelnachweise|literatur|quellen?|anmerkungen|fußnoten|fussnoten|bilder|galerie)$""",
    RegexOption.IGNORE_CASE,
  )

  fun extract(htmlBytes: ByteArray, pageUrl: String, charset: String? = null): ExtractedArticle {
    if (htmlBytes.isEmpty()) throw ExtractionFailed("empty_page", "This page has no readable content")
    // A null HTTP charset lets Jsoup detect a BOM or an HTML charset declaration.
    val doc = htmlBytes.inputStream().use { Jsoup.parse(it, charset, pageUrl) }
    val elements = doc.allElements.size
    if (elements > MAX_ELEMENTS) throw ExtractionFailed("page_too_complex", "This page is too complex to capture; open the original instead")
    // JS-shell signals must be captured before noise stripping removes scripts.
    val preStripScripts = doc.select("script").size
    val preStripMounts = doc.select("#root, #app, [id*=__next], [ng-app], [data-reactroot]").size
    // A formula's readable copy is usually hidden, so it is read before hidden elements go.
    HtmlStructure.replaceMath(doc)
    val shape = PageFurniture.readShape(doc)
    PageFurniture.strip(doc, shape)
    stripChrome(doc, shape)
    val title = extractTitle(doc, pageUrl, shape)
    return try {
      read(doc, shape, title, pageUrl, isShell = preStripScripts >= 2 && preStripMounts >= 1)
    } catch (e: ExtractionFailed) {
      throw ExtractionFailed(e.errorCode, e.message.orEmpty().substringAfter(": "), title.takeIf { it != pageUrl })
    }
  }

  private fun read(doc: Document, shape: PageFurniture.Shape, title: String, pageUrl: String, isShell: Boolean): ExtractedArticle {
    val candidate = pickCandidate(doc, shape)
    detectBlockedPage(doc, shape, candidate)
    val author = extractAuthor(doc)
    val language = doc.selectFirst("html")?.attr("lang")?.trim()?.take(16)?.ifBlank { null }
      ?: doc.selectFirst("meta[property='og:locale']")?.attr("content")?.trim()?.take(16)?.ifBlank { null }

    pruneAppendix(candidate, shape.title)
    pruneNewsletterBlocks(candidate)
    val markdown = HtmlMarkdown.convert(candidate)
    val canonical = ReaderCore.canonicalize(markdown)
    // Script-aware floor: spaceless CJK/Thai prose counts characters, not
    // whitespace words (a whole Chinese article otherwise reads as ~1 word).
    if (!ReaderCore.hasEnoughText(canonical)) {
      // Distinguish JS-only shells from thin-but-real pages for guidance.
      if (isShell && !ReaderCore.hasEnoughText(doc.body().text())) {
        throw ExtractionFailed("js_only", "This page needs JavaScript to show its article; Reader kept the link — open the original or share selected text")
      }
      throw ExtractionFailed("too_short", "No confident article text was found; Reader kept the link instead")
    }
    // Interstitial/login text that survived stripping but dominates the top
    // must not pass as an article.
    if (looksLikeLoginWall(canonical) && ReaderCore.effectiveWords(canonical) < 120) {
      throw ExtractionFailed("login_wall", "This page looks like a login or paywall; Reader kept the link instead")
    }
    val withTitle = if (title == pageUrl || comparable(canonical.take(1_200)).contains(comparable(title))) canonical
    else "# ${ReaderCore.escapePlainText(title)}\n\n$canonical"
    val finalCanonical = ReaderCore.canonicalize(withTitle)
    return ExtractedArticle(
      title = title,
      markdown = finalCanonical,
      author = author,
      language = language,
      wordCount = ReaderCore.effectiveWords(finalCanonical),
    )
  }

  private fun stripChrome(doc: Document, shape: PageFurniture.Shape) {
    fun removeAll(selector: String, which: (Element) -> Boolean = { true }) {
      for (el in doc.select(selector)) if (which(el) && shape.removable(el, PageFurniture.Kind.LAYER)) el.remove()
    }
    removeAll(chromeSelectors)
    // "[1]" and "^"; a sentence that links to a note is still a sentence.
    removeAll(CITATION_LINKS) { it.text().length <= 8 }
  }

  /**
   * Remove appendix sections (references, see-also, external links, …) from
   * the chosen candidate. A matching `h2` removes its enclosing `section`
   * when that section lies inside the candidate; otherwise the heading and
   * everything up to the next `h1`/`h2` is removed. A section that holds more
   * than a third of the reading is the article ("Notes" can be a whole essay).
   */
  internal fun pruneAppendix(candidate: Element, title: Element? = null) {
    val prose = PageFurniture.measureProse(candidate)
    val affordable = (prose[candidate] ?: 0) / 3
    fun drop(parts: List<Element>) {
      if (parts.sumOf { prose[it] ?: 0 } <= affordable) parts.forEach { it.remove() }
    }
    fun isHeading(el: Element) = el.normalName() == "h1" || el.normalName() == "h2" ||
      (el.normalName() in setOf("div", "header") && el.children().firstOrNull()?.normalName() in setOf("h1", "h2"))
    for (heading in candidate.select("h1, h2")) {
      if (heading === title) continue
      val label = heading.text().trim().trimEnd(':')
      if (!appendixHeading.matches(label) && !appendixHeadingDe.matches(label)) continue
      val section = heading.parents().takeWhile { it !== candidate }.firstOrNull { it.normalName() == "section" }
      if (section != null) {
        if (title == null || title !in section.allElements) drop(listOf(section))
        continue
      }
      // Wikipedia puts every heading into a box of its own beside the text.
      var start = heading
      while (true) start = start.parent()?.takeIf { it !== candidate && it.childrenSize() == 1 } ?: break
      drop(listOf(start) + generateSequence(start.nextElementSibling()) { it.nextElementSibling() }.takeWhile { !isHeading(it) })
    }
    // Paragraph-style section labels ("See also" / "Discover More Subjects"
    // as bold lines, not headings) plus immediately following tag lists.
    for (label in candidate.select("p")) {
      val text = label.text().trim()
      val strong = label.selectFirst("strong")?.text()?.trim().orEmpty()
      val key = if (strong.isNotEmpty() && strong.length >= text.length - 2) strong else text
      if (!appendixHeading.matches(key) && !appendixHeadingDe.matches(key) &&
        !key.equals("discover more subjects", ignoreCase = true)
      ) continue
      drop(listOf(label) + generateSequence(label.nextElementSibling()) { it.nextElementSibling() }.takeWhile { it.normalName() in setOf("ul", "ol") })
    }
    // Micro-chrome paragraphs: read-time lines and lone separator bullets.
    // Never prose: a paragraph whose entire text is "4 min read" or "•".
    val readTime = Regex("""^\d+\s*(min(ute)?s?\s*read|minuten\s*lesezeit)$""", RegexOption.IGNORE_CASE)
    for (p in candidate.select("p")) {
      val text = p.text().trim()
      if (readTime.matches(text) || text in setOf("•", "·", "|")) p.remove()
    }
  }

  /**
   * Remove newsletter/subscribe CTA cards whose containers carry only generic
   * block classes (e.g. WordPress.com `wp-block-group` cards with
   * "Discover more from X / Subscribe to get the latest posts / Type your
   * email"). Two conjunction-guarded rules, both requiring an email-capture
   * form or explicit subscribe copy inside the same card, so a genuine
   * article section about newsletters is never cut:
   * 1. any card containing an email input is removed entirely;
   * 2. a "discover more from …" heading removes its enclosing card when that
   *    card carries subscribe/email/unsubscribe/no-spam copy.
   */
  private val newsletterHeading = Regex("""^discover more from\b.*""", RegexOption.IGNORE_CASE)
  private val newsletterCopy = Regex("""unsubscribe|no spam|type your email|get the latest posts""", RegexOption.IGNORE_CASE)

  internal fun pruneNewsletterBlocks(candidate: Element) {
    val candidateLen = candidate.text().length.coerceAtLeast(1)
    // Innermost small card around [el]: at most two div/section levels, and
    // never a container holding most of the article. (Climbing to the
    // outermost match gutted a live post whose CTA card shared nested
    // content wrappers with the prose.)
    fun smallBox(el: Element): Element? {
      var box: Element = el
      repeat(2) {
        val parent = box.parent() ?: return@repeat
        if (parent == candidate) return@repeat
        if (parent.tagName() != "div" && parent.tagName() != "section") return@repeat
        if (parent.text().length > candidateLen * 0.5) return@repeat
        box = parent
      }
      return box.takeIf { it != candidate }
    }
    // A following sibling is CTA ballast (not article prose) while it is a
    // list, a form container, a short line, or link-dense. Long prose
    // stops the sweep so a mid-article card can never eat the article.
    fun isBallast(el: Element): Boolean {
      if (el.tagName() in setOf("ul", "ol", "form")) return true
      if (el.select("form").isNotEmpty()) return true
      val text = el.text()
      if (text.split(Regex("\\s+")).count { it.isNotBlank() } < 40) return true
      return linkDensity(el) >= 0.3
    }
    fun removeSectionFrom(heading: Element) {
      var next = heading.nextElementSibling()
      heading.remove()
      while (next != null && next.tagName() !in setOf("h1", "h2", "h3", "h4") && isBallast(next)) {
        val following = next.nextElementSibling()
        next.remove()
        next = following
      }
    }
    // Rule 1: email-capture forms take their innermost small card when that
    // card carries a heading or subscribe copy; otherwise just the form.
    for (form in candidate.select("form").toList()) {
      if (form.select("input[type=email], input[name=email]").isEmpty()) continue
      val box = smallBox(form)
      if (box != null && box != form &&
        (box.select("h1, h2, h3, h4").isNotEmpty() || newsletterCopy.containsMatchIn(box.text()))
      ) {
        box.remove()
      } else {
        form.remove()
      }
    }
    // Rule 2: "Discover more from X" headings drop their following ballast.
    // Never climbs into shared wrappers: only following siblings go.
    for (heading in candidate.select("h1, h2, h3, h4").toList()) {
      if (!newsletterHeading.matches(heading.text().trim())) continue
      removeSectionFrom(heading)
    }
  }

  private fun detectBlockedPage(doc: Document, shape: PageFurniture.Shape, candidate: Element) {
    val bodyText = doc.body()?.text().orEmpty()
    val lower = bodyText.lowercase()
    val hasPassword = doc.select("input[type='password']").isNotEmpty()
    val hasPaywallMarker = doc.select(
      "[class*=paywall], [id*=paywall], [class*=subscription-required], [class*=metered]",
    ).isNotEmpty()
    val loginPhrases = listOf(
      "sign in to continue reading", "log in to continue reading",
      "sign in to read", "subscribe to continue reading",
      "subscribe to read", "to continue reading, please sign in",
      "this content is for subscribers", "please sign in",
      "bitte melden sie sich an", "bitte loggen sie sich ein",
      "weiterlesen nur mit abo", "nur für abonnenten",
    )
    val loginHits = loginPhrases.count { it in lower }
    // A password field is the strong signal: with a login phrase it was
    // already decisive, and with a login-titled page (h1/title like
    // "Sign in to GitHub") it is decisive regardless of how much footer
    // chrome surrounds the form. This labels precisely; it never bypasses —
    // the outcome is always the honest link fallback.
    val titleText = ((doc.title() ?: "") + " " + (doc.selectFirst("h1")?.text() ?: "")).lowercase()
    val loginTitle = listOf(
      "sign in", "log in", "login", "sign-in",
      "anmelden", "einloggen", "anmeldung",
      "se connecter", "connexion", "iniciar sesión",
    ).any { it in titleText }
    // A login box beside the comments does not hide an article that is there in full.
    val chars = PageFurniture.measureProse(candidate)[candidate] ?: 0
    if (chars >= WHOLE_ARTICLE_CHARS && (!loginTitle || candidate === shape.article)) return
    if (hasPassword && (loginHits >= 1 || loginTitle)) {
      throw ExtractionFailed("login_wall", "This page needs a login; Reader does not bypass access controls")
    }
    if (hasPaywallMarker && bodyText.split(Regex("\\s+")).size < 120) {
      throw ExtractionFailed("paywall", "This page is behind a paywall; Reader kept the link instead")
    }
    if (loginHits >= 2 && bodyText.split(Regex("\\s+")).size < 150) {
      throw ExtractionFailed("login_wall", "This page needs a login; Reader does not bypass access controls")
    }
  }

  private fun looksLikeLoginWall(canonical: String): Boolean {
    val head = canonical.take(800).lowercase()
    return Regex("""sign in|log in|subscribe|paywall|\babo\b|anmelden""").containsMatchIn(head) &&
      Regex("""captcha|verif""").containsMatchIn(head)
  }

  private fun clean(value: String?): String = value.orEmpty().replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()

  /** Compare what a reader sees: no Markdown escapes, straight quotes, one dash, one case. */
  private fun comparable(value: String): String = clean(
    value.replace(Regex("""\\([\\`*_{}\[\]()#+\-.!|>~<&=])"""), "$1").replace(Regex("[*_`#]"), ""),
  ).replace(Regex("[\u2018\u2019\u201b]"), "'").replace(Regex("[\u201c\u201d]"), "\"").replace(Regex("[\u2010-\u2015]"), "-").lowercase()

  /** As `chooseTitle` in chrome/src/extraction/pipeline.ts. */
  private fun extractTitle(doc: Document, pageUrl: String, shape: PageFurniture.Shape): String {
    val heading = clean(shape.title?.text())
    val declared = clean(doc.selectFirst("meta[property=og:title]")?.attr("content"))
    // "Reading - Wikipedia" above a page headed "Reading": the heading is the title.
    if (heading.length >= 4 && declared.startsWith(heading, ignoreCase = true)) {
      val rest = declared.substring(heading.length)
      if (rest.isEmpty() || Regex("""^\s+[-\u2013\u2014|:\u00b7]\s+\S.*""").matches(rest)) return heading.take(500)
    }
    return declared.ifEmpty { heading }.ifEmpty { clean(doc.title()) }.ifEmpty { pageUrl }.take(500)
  }

  internal fun extractAuthor(doc: Document): String? = sequenceOf(
    doc.selectFirst("meta[name=author]")?.attr("content"),
    doc.selectFirst("meta[property=article:author]")?.attr("content"),
    doc.selectFirst("[rel=author]")?.text(),
  ).map(::clean).firstOrNull { it.isNotEmpty() && !it.startsWith("http://", true) && !it.startsWith("https://", true) }?.take(300)

  private const val CONTAINERS = "main, [role=main], .entry-content, .post-content, .article-body, " +
    "[itemprop~=\\barticleBody\\b], .mw-parser-output, .post-body, .markdown-body"
  private val readingBlocks = setOf("p", "ul", "ol", "dl", "table", "blockquote", "pre")

  /** The element to read, chosen by how much of the page's prose it holds. */
  internal fun pickCandidate(doc: Document, shape: PageFurniture.Shape): Element {
    val body = doc.body()
    val prose = PageFurniture.measureProse(body)
    val total = prose[body] ?: 0
    fun chars(el: Element) = prose[el] ?: 0
    shape.article?.let { if (it.ownerDocument() != null && chars(it) > 0 && chars(it) >= total * 0.25) return it }
    doc.select(CONTAINERS).filter { chars(it) >= maxOf(150.0, total * 0.5) }.minByOrNull(::chars)?.let { return it }
    var best: Element = body
    while (true) {
      val child = best.children().maxByOrNull(::chars) ?: break
      if (chars(child) == 0 || chars(child) < chars(best) * 0.7 || child.normalName() in readingBlocks) break
      best = child
    }
    return best
  }

  /** Share of visible characters that live inside links (0..1). */
  private fun linkDensity(el: Element): Double {
    val text = el.text()
    if (text.isEmpty()) return 0.0
    val linkChars = el.select("a").sumOf { it.text().length }
    return (linkChars.toDouble() / text.length).coerceIn(0.0, 1.0)
  }
}
