package com.reader.app.sync

import com.reader.app.core.BoundedText
import com.reader.app.nostr.PairingProtocol
import com.reader.app.nostr.RelayDns
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.IOException
import java.net.InetAddress
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class ExtractedArticle(
  val title: String,
  val markdown: String,
  val sourceUrl: String,
  val sourceName: String?,
  val author: String?,
)

/**
 * SSRF-guarded on-device article extractor for URLs shared or pasted on Android.
 * Reuses the same public-IP DNS guard as Nostr relay connections.
 */
object ArticleExtractor {
  private const val MAX_HTML_BYTES = 4 * 1024 * 1024
  private val urlRegex = Regex("https?://[^\\s<>\"'\\])]+", RegexOption.IGNORE_CASE)

  private val guardedHttp: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .dns(object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
          val addresses = RelayDns.lookup(hostname).toList()
          if (addresses.isEmpty() || addresses.any(PairingProtocol::isProhibitedAddress)) {
            throw UnknownHostException("URL resolved to a prohibited network")
          }
          return addresses
        }
      })
      .followRedirects(true)
      .followSslRedirects(true)
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(12, TimeUnit.SECONDS)
      .callTimeout(15, TimeUnit.SECONDS)
      .build()
  }

  /**
   * Detects when shared or pasted text represents a link to fetch (either a bare URL
   * or a short "Title https://..." share string from mobile browsers/apps).
   * Returns null for multi-paragraph articles or prose that merely mention a link.
   */
  fun extractShareUrl(rawText: String): String? {
    val trimmed = rawText.trim()
    if (trimmed.isEmpty() || trimmed.length > 1000) return null
    val matches = urlRegex.findAll(trimmed).toList()
    if (matches.size != 1) return null
    val url = matches.single().value.trimEnd('.', ',', ';', ')')
    val remainder = trimmed.replace(matches.single().value, "").trim()
    // Reject multi-paragraph text or long prose that just contains one link.
    if (remainder.contains("\n\n") || remainder.length > 240) return null
    return validatePublicHttpUrl(url)
  }

  fun validatePublicHttpUrl(raw: String): String? {
    val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    if (!uri.userInfo.isNullOrEmpty()) return null
    val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
    if (host.isEmpty() || host == "localhost" || host.endsWith(".local")) return null
    // Reject literal private/loopback IP literals before any network call.
    if (host.all { it.isDigit() || it == '.' } || host.contains(':')) {
      val parsed = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
      if (PairingProtocol.isProhibitedAddress(parsed)) return null
    }
    return uri.toASCIIString()
  }

  fun fetchAndExtract(
    url: String,
    fallbackTitle: String? = null,
    http: OkHttpClient = guardedHttp,
  ): ExtractedArticle {
    val validUrl = validatePublicHttpUrl(url) ?: throw IllegalArgumentException("Unsupported or private URL")
    val request = Request.Builder()
      .url(validUrl)
      .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Reader/1.0")
      .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.8")
      .build()
    http.newCall(request).execute().use { response ->
      if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
      val finalUrl = response.request.url.toString()
      val contentType = response.header("Content-Type").orEmpty().lowercase()
      val body = response.body ?: throw IOException("Empty response")
      val bytes = body.source().use { source ->
        source.request((MAX_HTML_BYTES + 1).toLong())
        if (source.buffer.size > MAX_HTML_BYTES) throw IOException("Article page exceeds size limit")
        source.readByteArray()
      }
      val rawText = bytes.toString(Charsets.UTF_8)
      BoundedText.requireSize(rawText)
      if (contentType.startsWith("text/plain")) {
        val domain = runCatching { URI(finalUrl).host?.removePrefix("www.") }.getOrNull()
        val title = fallbackTitle?.takeIf { it.isNotBlank() } ?: domain ?: finalUrl
        return ExtractedArticle(title, rawText.trim(), finalUrl, domain, null)
      }
      return extractFromHtml(rawText, finalUrl, fallbackTitle)
    }
  }

  /** Pure HTML -> clean Markdown article extraction (unit-testable offline). */
  fun extractFromHtml(html: String, baseUrl: String, fallbackTitle: String? = null): ExtractedArticle {
    val doc = Jsoup.parse(html, baseUrl)
    val ogTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
    val h1Title = doc.selectFirst("article h1, main h1, h1")?.text()?.trim()
    val docTitle = doc.title().trim()
    val resolvedTitle = listOfNotNull(
      ogTitle?.takeIf { it.isNotBlank() },
      h1Title?.takeIf { it.isNotBlank() },
      fallbackTitle?.trim()?.takeIf { it.isNotBlank() },
      docTitle.takeIf { it.isNotBlank() },
    ).firstOrNull()?.take(500) ?: baseUrl

    val author = listOfNotNull(
      doc.selectFirst("meta[name=author]")?.attr("content")?.trim(),
      doc.selectFirst("meta[property=article:author]")?.attr("content")?.trim(),
      doc.selectFirst("[rel=author]")?.text()?.trim(),
    ).firstOrNull { it.isNotBlank() }?.take(300)

    val domain = runCatching { URI(baseUrl).host?.lowercase()?.removePrefix("www.") }.getOrNull()

    // Remove non-editorial chrome before selecting the main container.
    doc.select(
      "script, style, noscript, template, iframe, svg, canvas, form, button, " +
        "nav, footer, aside, [hidden], [aria-hidden=true], " +
        "[class*=cookie i], [id*=cookie i], [class*=consent i], " +
        "[class*=newsletter i], [class*=subscribe i], [class*=signup i], " +
        "[class*=comment i], [id*=comment i], [class*=sidebar i], " +
        "[class*=related i], [class*=recommend i], [class*=share i], [class*=advert i]",
    ).remove()

    val root = selectContentRoot(doc)
    val md = StringBuilder()
    renderBlockChildren(root, md)
    val bodyMd = md.toString()
      .replace(Regex("[ \\t]+$", RegexOption.MULTILINE), "")
      .replace(Regex("\\n{3,}"), "\n\n")
      .trim()

    if (bodyMd.length < 40) {
      throw IllegalArgumentException("Could not extract readable article content")
    }
    val finalMd = if (bodyMd.lineSequence().firstOrNull()?.trim()?.removePrefix("#")?.trim().equals(resolvedTitle, ignoreCase = true)) {
      bodyMd
    } else {
      "# $resolvedTitle\n\n$bodyMd"
    }
    return ExtractedArticle(
      title = resolvedTitle,
      markdown = finalMd,
      sourceUrl = baseUrl,
      sourceName = domain,
      author = author,
    )
  }

  private fun selectContentRoot(doc: org.jsoup.nodes.Document): Element {
    val semantic = doc.select("article, main, [role=main]")
      .maxByOrNull { scoreElement(it) }
    if (semantic != null && scoreElement(semantic) >= 120) return semantic
    val bestContainer = doc.body()?.select("div, section")
      ?.maxByOrNull { scoreElement(it) }
    if (bestContainer != null && scoreElement(bestContainer) >= 120) return bestContainer
    return doc.body() ?: doc
  }

  private fun scoreElement(el: Element): Int {
    val pChars = el.select("p").sumOf { p ->
      val t = p.text().trim()
      if (t.length >= 25) t.length else 0
    }
    val linkChars = el.select("a").sumOf { it.text().length }
    val totalChars = el.text().length.coerceAtLeast(1)
    val linkPenalty = if (linkChars.toFloat() / totalChars > 0.5f) pChars / 2 else 0
    return pChars - linkPenalty
  }

  private fun renderBlockChildren(parent: Element, out: StringBuilder) {
    for (child in parent.children()) {
      when (val tag = child.tagName().lowercase()) {
        "h1", "h2", "h3", "h4" -> {
          val text = inlineText(child).trim()
          if (text.isNotEmpty()) {
            val level = tag[1].digitToInt().coerceIn(1, 4)
            out.append("#".repeat(level)).append(' ').append(text).append("\n\n")
          }
        }
        "p" -> {
          val text = inlineText(child).trim()
          if (text.isNotEmpty()) out.append(text).append("\n\n")
        }
        "blockquote" -> {
          val text = inlineText(child).trim()
          if (text.isNotEmpty()) {
            text.lineSequence().forEach { line -> out.append("> ").append(line.trim()).append('\n') }
            out.append('\n')
          }
        }
        "pre" -> {
          val code = child.text().trimEnd('\n')
          if (code.isNotBlank()) out.append("```\n").append(code).append("\n```\n\n")
        }
        "ul", "ol" -> {
          val ordered = tag == "ol"
          child.children().filter { it.tagName().equals("li", ignoreCase = true) }.forEachIndexed { idx, li ->
            val text = inlineText(li).trim()
            if (text.isNotEmpty()) {
              out.append(if (ordered) "${idx + 1}. " else "- ").append(text).append('\n')
            }
          }
          out.append('\n')
        }
        "hr" -> out.append("---\n\n")
        "figure" -> {
          val alt = child.selectFirst("img")?.attr("alt")?.trim().orEmpty()
          val cap = child.selectFirst("figcaption")?.text()?.trim().orEmpty()
          val desc = cap.ifEmpty { alt }
          if (desc.isNotEmpty()) out.append("*[").append(desc).append("]*\n\n")
        }
        else -> {
          if (child.children().isEmpty()) {
            val text = inlineText(child).trim()
            if (text.length >= 25) out.append(text).append("\n\n")
          } else {
            renderBlockChildren(child, out)
          }
        }
      }
    }
  }

  private fun inlineText(node: Node): String {
    val sb = StringBuilder()
    fun walk(n: Node) {
      when (n) {
        is TextNode -> sb.append(n.text())
        is Element -> when (n.tagName().lowercase()) {
          "br" -> sb.append("\n")
          "strong", "b" -> {
            val inner = inlineText(n).trim()
            if (inner.isNotEmpty()) sb.append("**").append(inner).append("**")
          }
          "em", "i" -> {
            val inner = inlineText(n).trim()
            if (inner.isNotEmpty()) sb.append("*").append(inner).append("*")
          }
          "code" -> {
            val inner = n.text().trim()
            if (inner.isNotEmpty()) sb.append('`').append(inner.replace("`", "'")).append('`')
          }
          "a" -> {
            val label = inlineText(n).trim()
            val href = n.absUrl("href").trim()
            if (label.isNotEmpty() && (href.startsWith("http://") || href.startsWith("https://"))) {
              sb.append('[').append(label).append("](").append(href).append(')')
            } else if (label.isNotEmpty()) {
              sb.append(label)
            }
          }
          "img" -> {
            val alt = n.attr("alt").trim()
            if (alt.isNotEmpty()) sb.append("[").append(alt).append("]")
          }
          else -> n.childNodes().forEach(::walk)
        }
      }
    }
    node.childNodes().forEach(::walk)
    return sb.toString().replace(Regex("[ \\t]{2,}"), " ")
  }
}
