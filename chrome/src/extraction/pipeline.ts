// Extraction: selection -> provider adapter -> Defuddle -> Readability.
// Never an LLM, never a server; operates on a cloned DOM only.
import DOMPurify from "dompurify";
import Defuddle from "defuddle";
import { Readability } from "@mozilla/readability";
import TurndownService from "turndown";
import { escapePlainText, escapeText } from "../protocol/core.js";
import { HIDDEN_FIGURE, focusOnArticle, readPageShape, stripFurniture, type PageShape } from "./furniture.js";
import { choosePictures, dropInvisible, normalizeStructure } from "./normalize.js";
import type { SelectionSnapshot } from "./selection.js";

export interface CapturedDocument {
  title: string;
  markdown: string;
  sourceUrl: string;
  confidence: "high" | "low";
  reason?: string;
  /** False when nothing but a title was found: there is nothing to save. */
  hasBody?: boolean;
  author?: string;
  siteName?: string;
  /** Seconds since the epoch, as the publisher states it. */
  publishedAt?: number;
  language?: string;
}

// Lines end with a backslash, not two spaces: the canonical form strips
// trailing spaces, which silently joined every hard-broken line.
const turndown = new TurndownService({ headingStyle: "atx", codeBlockStyle: "fenced", bulletListMarker: "-", br: "\\" });
turndown.escape = escapeText;
turndown.addRule("reader-code", {
  filter: "pre",
  replacement: (_content, node) => {
    const text = node.textContent ?? "";
    const language = /language-([a-z0-9+#.-]+)/.exec((node as Element).querySelector?.("code")?.className ?? "")?.[1] ?? "";
    const longest = Math.max(0, ...(text.match(/`+/g) ?? []).map(value => value.length));
    const fence = "`".repeat(Math.max(3, longest + 1));
    return `\n\n${fence}${language}\n${text.replace(/\n$/, "")}\n${fence}\n\n`;
  },
});
turndown.addRule("reader-strike", {
  filter: ["del", "s"],
  replacement: content => content.trim() ? `~~${content}~~` : content,
});
turndown.addRule("reader-term", {
  filter: node => node.nodeName === "DT",
  replacement: content => content.trim() ? `\n\n**${content.trim()}**\n\n` : "",
});
turndown.addRule("reader-caption", {
  // A caption follows its picture as one emphasised line.
  filter: "figcaption",
  replacement: content => {
    const text = content.trim();
    if (!text) return "";
    return /[*_\n]/.test(text) ? `\n\n${text}\n\n` : `\n\n*${text}*\n\n`;
  },
});
turndown.addRule("reader-image", {
  filter: "img",
  replacement: (_content, node) => {
    const image = node as Element;
    const alt = (image.getAttribute("alt") ?? "").replace(/\s+/g, " ").trim().slice(0, 300).replace(/([\\[\]])/g, "\\$1");
    const src = image.getAttribute("src") ?? "";
    // Inline data would put megabytes of base64 into the article text.
    if (!/^https?:\/\//i.test(src)) return alt ? `![${alt}]()` : "";
    return `![${alt}](${/[()\s<>]/.test(src) ? `<${src.replace(/[<>\s]/g, encodeURIComponent)}>` : src})`;
  },
});
turndown.addRule("reader-table", {
  filter: "table",
  replacement: (_content, node) => {
    const rows = [...(node as HTMLTableElement).rows].map(row => [...row.cells].map(cell =>
      turndown.turndown(cell.innerHTML).trim().replace(/\|/g, "\\|").replace(/^\s*[-*+]\s+/gm, "• ")
        .replace(/\\?\r?\n(?:\s*\n)*/g, "<br>")));
    if (!rows.length) return "";
    const width = Math.max(...rows.map(row => row.length));
    const render = (row: string[]) => `| ${Array.from({ length: width }, (_, index) => row[index] ?? "").join(" | ")} |`;
    return `\n\n${render(rows[0])}\n${render(Array(width).fill("---"))}\n${rows.slice(1).map(render).join("\n")}\n\n`;
  },
});

export function meaningfulSelection(text: string): boolean {
  const t = text.trim();
  return t.length > 0;
}

// Inline tags the page can lay out as block-level boxes with CSS.
const INLINE_TAG_SELECTOR = "span,a,b,strong,i,em,small,sub,sup,label,u,s,code,time";
const BLOCK_DISPLAYS = new Set([
  "block", "flex", "grid", "list-item", "flow-root",
  "table", "table-row", "table-cell", "table-caption",
]);
const WORD = /[\p{L}\p{N}]/u;

export const VISUAL_BLOCK_MARKER = "data-reader-visual-block";

/** Explicit inline display that is block-level without needing computed style. */
function inlineStyleIsBlock(el: Element): boolean {
  const display = (el as HTMLElement).style?.display?.toLowerCase?.() ?? "";
  return BLOCK_DISPLAYS.has(display);
}

/**
 * Per-element block identity from the live DOM to the extraction clone.
 * Read computed display once per candidate node on the live document and mark
 * only that node's clone(s). Never infer layout from shared class tokens:
 * the same class can be block in a legend and inline within prose.
 * Never mutates the live page; the clone-only marker is stripped by sanitize.
 */
export function markVisualBlocks(live: Document, cloneRoot: ParentNode): void {
  const liveEls = [...live.querySelectorAll(INLINE_TAG_SELECTOR)];
  const cloneEls = [...(cloneRoot as Document | Element).querySelectorAll(INLINE_TAG_SELECTOR)];
  const view = live.defaultView;
  const n = Math.min(liveEls.length, cloneEls.length);
  for (let i = 0; i < n; i++) {
    const liveEl = liveEls[i] as Element;
    const cloneEl = cloneEls[i] as Element;
    try {
      let isBlock = false;
      if (view?.getComputedStyle) {
        try {
          isBlock = BLOCK_DISPLAYS.has(view.getComputedStyle(liveEl).display);
        } catch { isBlock = false; }
      }
      // Classless `style="display:block"` and explicit inline display survive
      // even when computed style is unavailable.
      if (!isBlock) isBlock = inlineStyleIsBlock(liveEl);
      if (isBlock) cloneEl.setAttribute(VISUAL_BLOCK_MARKER, "1");
    } catch { /* next node */ }
  }
}

/**
 * @deprecated Use markVisualBlocks per-element correspondence instead.
 * Kept for compatibility; returns class tokens only as a fallback.
 */
export function collectVisualBlockClasses(doc: Document): Set<string> {
  const classes = new Set<string>();
  const view = doc.defaultView;
  if (!view?.getComputedStyle) return classes;
  for (const el of doc.querySelectorAll(INLINE_TAG_SELECTOR)) {
    try {
      if (BLOCK_DISPLAYS.has(view.getComputedStyle(el).display)) el.classList.forEach(c => classes.add(c));
    } catch { /* detached or unsupported node */ }
  }
  return classes;
}

/** Clone-side predicate: per-element marker or explicit inline display. */
export function isVisualBlockElement(el: Element): boolean {
  try {
    if ((el as Element).hasAttribute?.(VISUAL_BLOCK_MARKER)) return true;
  } catch { /* ignore */ }
  return inlineStyleIsBlock(el);
}

/**
 * A CSS-blind Markdown converter fuses text from two visually separate boxes
 * (e.g. `Knowledge workers` + `All other workers`) into one word when the
 * source has no whitespace between the tags. Insert a single joining space at
 * those boundaries only; genuine inline formatting is left untouched.
 */
export function separateVisuallyBlockInline(root: ParentNode, isBlock: (el: Element) => boolean): number {
  let inserted = 0;
  for (const el of [...root.querySelectorAll(INLINE_TAG_SELECTOR)]) {
    if (!isBlock(el)) continue;
    // Never touch fenced code: its whitespace is semantically meaningful.
    if (el.closest("pre")) continue;
    if (joinBoundary(el, "before")) inserted++;
    if (joinBoundary(el, "after")) inserted++;
  }
  return inserted;
}

function edgeChar(node: Node | null, edge: "start" | "end"): string | null {
  if (!node) return null;
  const text = node.nodeType === 3 ? node.nodeValue ?? "" : node.textContent ?? "";
  return edge === "start" ? text.slice(0, 1) : text.slice(-1);
}

function joinBoundary(el: Element, side: "before" | "after"): boolean {
  const neighbour = side === "before" ? el.previousSibling : el.nextSibling;
  if (!neighbour) return false;
  if (neighbour.nodeType === 3 && (side === "before" ? /\s$/ : /^\s/).test(neighbour.nodeValue ?? "")) return false;
  const outside = side === "before" ? edgeChar(neighbour, "end") : edgeChar(neighbour, "start");
  const inside = side === "before" ? edgeChar(el, "start") : edgeChar(el, "end");
  if (!outside || !inside || !WORD.test(outside) || !WORD.test(inside)) return false;
  const parent = el.parentNode;
  const doc = el.ownerDocument;
  if (!parent || !doc) return false;
  parent.insertBefore(doc.createTextNode(" "), side === "before" ? el : neighbour);
  return true;
}

function sanitizeHtml(html: string): string {
  const clean = DOMPurify.sanitize(html, {
    // Every block tag that is dropped here glues the text of its neighbours
    // together, so the harmless ones stay until Markdown has seen them.
    ALLOWED_TAGS: ["p", "h1", "h2", "h3", "h4", "h5", "h6", "br", "strong", "em", "b", "i", "a", "ul", "ol", "li", "blockquote", "pre", "code",
      "table", "caption", "thead", "tbody", "tfoot", "tr", "th", "td", "img", "hr", "div", "section", "article", "main", "header", "footer",
      "figure", "figcaption", "dl", "dt", "dd", "del", "s", "address"],
    ALLOWED_ATTR: ["href", "src", "alt", "title", "start", "class"],
  }) as unknown as string;
  return String(clean);
}

export function mdFromHtml(html: string): string {
  return dropInvisible(turndown.turndown(sanitizeHtml(html)))
    .replace(/[ \t]+$/gm, "")
    // Two breaks in a row were a paragraph on the page.
    .replace(/(?:\\\n[ \t]*){2,}/g, "\n\n")
    .replace(/\\\n(?=\n|$)/g, "\n")
    .replace(/\n{3,}/g, "\n\n")
    .trim() + "\n";
}

function score(md: string, sourceText: string): number {
  const words = md.split(/\s+/).filter(Boolean).length;
  const ratio = sourceText.length > 0 ? md.length / sourceText.length : 0;
  let s = 0;
  if (words > 120) s += 2; else if (words > 40) s += 1; else s -= 2;
  if (ratio > 0.08 && ratio < 0.9) s += 1; else s -= 1;
  if (/menu|cookie|subscribe|newsletter/i.test(md.slice(0, 400))) s -= 1;
  return s;
}

const cleanText = (value: string | null | undefined): string => (value ?? "").normalize("NFC").replace(/\s+/g, " ").trim();

/** Compare what a reader sees: no Markdown escapes, straight quotes, one case. */
function comparable(value: string): string {
  return cleanText(value.replace(/\\([\\`*_{}[\]()#+\-.!|>~])/g, "$1").replace(/[*_`#]/g, ""))
    .replace(/[\u2018\u2019\u201b]/g, "'").replace(/[\u201c\u201d]/g, '"').replace(/[\u2010-\u2015]/g, "-")
    .toLowerCase();
}

function meta(doc: Document, selector: string): string {
  return cleanText(doc.querySelector(selector)?.getAttribute("content"));
}

function chooseTitle(doc: Document, shape: PageShape, extracted: string, url: string): string {
  const heading = cleanText(shape.title?.textContent);
  const declared = meta(doc, "meta[property='og:title']");
  // "Reading - Wikipedia" above a page headed "Reading": the heading is the title.
  if (declared && heading.length >= 4) {
    const rest = declared.toLowerCase().startsWith(heading.toLowerCase()) ? declared.slice(heading.length) : null;
    if (rest !== null && (!rest || /^\s+[-\u2013\u2014|:\u00b7]\s+\S/.test(rest))) return heading.slice(0, 500);
  }
  return (declared || (extracted && extracted !== doc.title ? extracted : "") || heading || cleanText(doc.title) || url).slice(0, 500) || url;
}

function withTitle(markdown: string, title: string): string {
  if (!markdown.trim() || comparable(markdown.slice(0, 1200)).includes(comparable(title))) return markdown;
  return `# ${escapePlainText(title)}\n\n${markdown}`;
}

function publishedSeconds(value: string): number | undefined {
  const time = Date.parse(value);
  // A manifest holds whole seconds; anything before the web or in the future
  // is a template default, not a date.
  if (!Number.isFinite(time) || time < Date.UTC(1990, 0, 1) || time > Date.now() + 86_400_000) return undefined;
  return Math.floor(time / 1000);
}

/** The notes themselves were moved to the end of the text; their headings stayed behind, with nothing below. */
function dropEmptyNotes(markdown: string): string {
  const heading = /^(#{1,6}) (?:notes|references|citations|footnotes|notes and references|references and notes|einzelnachweise|anmerkungen|r[eé]f[eé]rences|notes et r[eé]f[eé]rences|referencias|note)[ \t]*\n+(?=(#{1,6}) |$(?![\s\S]))/gim;
  for (let round = 0; round < 3; round++) {
    markdown = markdown.replace(heading, (all, own: string, next?: string) => next && next.length > own.length ? all : "");
  }
  return markdown;
}

/** What only the live page knows about its pictures. Must run while [clean] still is an exact copy. */
function readShownPictures(live: Document, clean: Document): void {
  const both = (selector: string): [Element, Element | undefined][] => {
    const copies = clean.querySelectorAll(selector);
    return [...live.querySelectorAll(selector)].map((el, index) => [el, copies[index]]);
  };
  for (const [figure, copy] of both("aside figure")) if (figure.checkVisibility?.() === false) copy?.setAttribute(HIDDEN_FIGURE, "");
  const counters: Element[] = [];
  for (const [image, copy] of both("img")) {
    if (!copy) continue;
    const { naturalWidth, naturalHeight } = image as HTMLImageElement;
    const declared = [image.getAttribute("width"), image.getAttribute("height")].every(size => size !== null && Number(size) <= 2);
    // One dot that was really loaded, not one that stands in for a picture still to come, only counts readers.
    const dot = naturalWidth > 0 && naturalWidth <= 2 && naturalHeight <= 2 && !image.closest("picture") &&
      ![...image.attributes].some(({ name }) => /srcset|^data-/.test(name));
    // A blocker stops the counter instead, and nothing is left of it on the page.
    const box = image.getBoundingClientRect?.();
    const blocked = !naturalWidth && !!box && box.width <= 2 && box.height <= 2 &&
      /(?:^|[/._-])(?:count|counter|pixel|beacon|track|tracker|tracking)(?=[/._-])/i.test(image.getAttribute("src")?.replace(/^https?:\/\//i, "") ?? "");
    if (declared || dot || blocked) { counters.push(copy); continue; }
    if (image.checkVisibility?.() !== true) continue;
    // "s:hidden" means hidden on small screens. The extractor takes it for hidden, but here it is shown.
    for (let node: Element | null = copy; node && node !== clean.body; node = node.parentElement) {
      const names = [...node.classList].filter(name => /:(?:hidden|invisible)$/.test(name));
      if (names.length) node.classList.remove(...names);
    }
  }
  for (const copy of counters) copy.remove();
}

export async function extractGeneric(doc: Document, url: string): Promise<CapturedDocument> {
  const sourceText = doc.body?.innerText ?? doc.body?.textContent ?? "";
  const base = doc.baseURI && /^https?:/i.test(doc.baseURI) ? doc.baseURI : url;
  // Read the real computed display from the live page once per node and carry
  // per-element identity to the clone before stripping. Clones are detached
  // and cannot resolve styles themselves.
  const clean = doc.cloneNode(true) as Document;
  markVisualBlocks(doc, clean);
  readShownPictures(doc, clean);
  choosePictures(clean); // while <noscript> is still there
  const shape = readPageShape(clean);
  stripFurniture(clean, shape);
  focusOnArticle(clean, shape);
  normalizeStructure(clean, base);
  separateVisuallyBlockInline(clean, isVisualBlockElement);

  let best = "";
  let bestScore = -Infinity;
  const consider = (markdown: string) => {
    const value = score(markdown, sourceText);
    if (value > bestScore) { best = markdown; bestScore = value; }
  };
  // 1. Defuddle (primary). It lifts the article H1 into its title field, so
  // keep it for the title fallback below.
  let extracted = "";
  let details: Pick<CapturedDocument, "author" | "siteName" | "publishedAt" | "language"> = {};
  try {
    const parsed = new Defuddle(clean.cloneNode(true) as Document, { markdown: false, url }).parse();
    consider(mdFromHtml(String(parsed.content ?? "")));
    extracted = cleanText(parsed.title);
    details = {
      author: cleanText(parsed.author).slice(0, 300) || undefined,
      siteName: cleanText(parsed.site).slice(0, 200) || undefined,
      publishedAt: publishedSeconds(String(parsed.published ?? "")),
      language: cleanText((parsed as { language?: string }).language).slice(0, 16) || undefined,
    };
  } catch { /* Readability below */ }
  // 2. Readability only when Defuddle did not produce a confident extraction.
  if (bestScore < 1) {
    try {
      const parsed = new Readability(clean.cloneNode(true) as never).parse();
      if (parsed?.content) consider(mdFromHtml(parsed.content));
      details.author ??= cleanText(parsed?.byline).slice(0, 300) || undefined;
      details.siteName ??= cleanText(parsed?.siteName).slice(0, 200) || undefined;
    } catch { /* the page's own article element below */ }
  }
  // 3. The page marks its article itself: never end with a title and no text
  // because two heuristics disagreed with it.
  if (bestScore < 1 && shape.article) consider(mdFromHtml(shape.article.innerHTML));

  const title = chooseTitle(doc, shape, extracted, url);
  const language = details.language ?? (cleanText(doc.documentElement?.getAttribute("lang")).slice(0, 16) || undefined);
  details = {
    ...details,
    language,
    author: details.author ?? (meta(doc, "meta[name='author']").slice(0, 300) || undefined),
    siteName: details.siteName ?? (meta(doc, "meta[property='og:site_name']").slice(0, 200) || undefined),
    publishedAt: details.publishedAt ?? publishedSeconds(meta(doc, "meta[property='article:published_time']")),
  };
  const heading = comparable(title);
  const body = best.split("\n").filter(line => !(line.startsWith("#") && comparable(line) === heading)).join("\n").trim();
  best = dropEmptyNotes(best);
  const confident = bestScore >= 1 && body.split(/\s+/).length >= 30;
  return {
    title,
    markdown: withTitle(best, title),
    sourceUrl: url,
    confidence: confident ? "high" : "low",
    ...(confident ? {} : { reason: body ? "Article extraction is uncertain" : "No article text found on this page" }),
    hasBody: body.length > 0,
    ...details,
  };
}

const letters = (value: string): string => value.normalize("NFKC").replace(/[^\p{L}\p{N}]+/gu, "");

/** Selected markup as Markdown, or null when it is not what the person saw. */
function selectedMarkdown(selected: SelectionSnapshot, url: string): string | null {
  if (!selected.html) return null;
  const page = new DOMParser().parseFromString(selected.html, "text/html");
  const formulas = page.querySelector(".katex, math, mjx-container, .MathJax") !== null;
  normalizeStructure(page.body, url);
  // Hidden menus and duplicate labels are part of the markup but were never
  // visible, so the shown text decides whether the markup may be used.
  const shown = letters(selected.text).length;
  const carried = letters(page.body.textContent ?? "").length;
  if (!formulas && Math.abs(carried - shown) > Math.max(2, shown * 0.03)) return null;
  const markdown = mdFromHtml(page.body.innerHTML);
  return markdown.trim() ? markdown : null;
}

export function selectionDocument(selected: string | SelectionSnapshot, url: string, title: string): CapturedDocument {
  const snapshot = typeof selected === "string" ? { text: selected, html: "" } : selected;
  let markdown: string | null = null;
  try { markdown = selectedMarkdown(snapshot, url); } catch { /* the exact text below */ }
  // Literal user selection: escape so it is never parsed as markdown source.
  return {
    title: title.trim() || "Selection", markdown: markdown ?? escapePlainText(snapshot.text.trim()) + "\n",
    sourceUrl: url, confidence: "high", hasBody: true,
  };
}
