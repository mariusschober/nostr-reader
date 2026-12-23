// Page furniture: consent layers, newsletter boxes, comment threads, sidebars.
//
// The rule that protects the reader is about what may NEVER be removed. Class
// names describe state and layout as often as they describe a box: Substack's
// article is "newsletter-post", WordPress puts "cookies-not-set" and
// "comments-open" on the page itself, themes put "right-sidebar" on <body>.
// Matching words anywhere in a class deleted whole articles on those sites.
//
// So a name counts only when EVERY word in it belongs to the vocabulary of
// such boxes, and an element that is or holds the article is kept whatever it
// is called. A missed box costs a stray line; a wrong removal costs the text.
//
// Android mirrors this file in capture/PageFurniture.kt. Both are pinned by
// shared/fixtures/furniture/names.json.

export type FurnitureKind = "layer" | "thread" | "box" | "side";

const words = (list: string): Set<string> => new Set(list.split(/\s+/).filter(Boolean));

const LAYER = words(`cookie cookies cookiebot cookielaw cookieyes cookiebanner cookieconsent cookienotice consent gdpr ccpa cmp
  onetrust usercentrics didomi trustarc truste iubenda cmplz borlabs cybot`);
const THREAD = words("comment comments commentlist commentform kommentar kommentare disqus");
const BOX = words(`newsletter newsletters signup subscribe subscription subscriptions advert adverts advertisement advertisements
  advertising ad ads adsbygoogle anzeige anzeigen werbung sponsored related relatedposts recommended recommendation
  recommendations sharedaddy share sharing addtoany`);
const SIDE = words("sidebar sidebars widget widgets");

/** Words that may stand beside a topic word without changing what the box is. */
const PLAIN = words(`banner bar notice popup pop up modal dialog overlay layer message box container wrapper wrap section sections
  area list lists thread form forms cta card cards block blocks prompt embed inline footer header module component root host holder
  panel region respond reply replies title heading count counter link links button buttons btn icon icons input field email inner
  outer top bottom left right side primary secondary unit slot placement placeholder label text info law policy preferences
  settings manager management sdk group grid row rows column col item items services save like likes social wp jetpack jp sd sc ui
  fc qc google dfp gpt mobile desktop native display styles moove`);
/** "post-comments" is a thread; "newsletter-post" is a post. Position decides. */
const OWNER = words("article post entry story site blog content main page");
const RELATED = words("related recommended");
const COMPANION = words("posts articles stories content news reading topics products");
const THREAD_PARTS = words("body content author meta date avatar metadata reply");

/** Lower-case words of one class name or id; build hashes and numbers dropped. */
function nameWords(name: string): string[] {
  return name
    .replace(/__(?=[^_]*[0-9A-Z])[A-Za-z0-9+/_-]{4,}$/, "")
    .replace(/([a-z0-9])([A-Z])/g, "$1 $2")
    .toLowerCase()
    .replace(/[^\p{L}\p{N}]+/gu, " ")
    .replace(/\bsign up\b/g, "signup")
    .split(" ")
    .map(word => word.replace(/\d+$/, ""))
    .filter(word => word && !/\d/.test(word));
}

/** What kind of box one class name or id describes, or null. */
export function furnitureName(name: string): FurnitureKind | null {
  const parts = nameWords(name);
  if (!parts.length) return null;
  if (parts[0] === "widget" || parts[0] === "widgets") return "side";
  let kind: FurnitureKind | null = null;
  let related = false;
  for (const part of parts) {
    const topic: FurnitureKind | null =
      LAYER.has(part) ? "layer" : THREAD.has(part) ? "thread" : BOX.has(part) ? "box" : SIDE.has(part) ? "side" : null;
    if (topic) {
      if (!kind || rank(topic) < rank(kind)) kind = topic;
      if (RELATED.has(part)) related = true;
      continue;
    }
    if (PLAIN.has(part)) continue;
    if (!kind && OWNER.has(part)) continue;
    if (related && COMPANION.has(part)) continue;
    if (kind === "thread" && THREAD_PARTS.has(part)) continue;
    return null;
  }
  return kind;
}

function rank(kind: FurnitureKind): number {
  return kind === "layer" ? 0 : kind === "thread" ? 1 : kind === "box" ? 2 : 3;
}

/** The strongest box any of the element's own names describes, or null. */
export function furnitureKind(el: Element): FurnitureKind | null {
  let found: FurnitureKind | null = null;
  const names = [...el.classList, el.id].filter(Boolean);
  for (const name of names) {
    const kind = furnitureName(name);
    if (kind && (!found || rank(kind) < rank(found))) found = kind;
  }
  return found;
}

/** Visible characters that are not links or controls: where the reading is. */
function measureProse(root: Element): Map<Element, number> {
  const silent = words("SCRIPT STYLE NOSCRIPT TEMPLATE A BUTTON SELECT TEXTAREA NAV SVG");
  const muted = new Map<Element, boolean>();
  const isMuted = (el: Element | null): boolean => {
    if (!el) return false;
    const known = muted.get(el);
    if (known !== undefined) return known;
    const value = silent.has(el.tagName.toUpperCase()) || isMuted(el.parentElement);
    muted.set(el, value);
    return value;
  };
  const prose = new Map<Element, number>();
  const walker = root.ownerDocument.createTreeWalker(root, 4 /* SHOW_TEXT */);
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    const length = (node.nodeValue ?? "").replace(/\s+/g, "").length;
    if (!length || isMuted(node.parentElement)) continue;
    for (let el = node.parentElement; el; el = el.parentElement) prose.set(el, (prose.get(el) ?? 0) + length);
  }
  return prose;
}

export interface PageShape {
  /** Elements that are or hold the article, its title or the page itself. */
  keep: Set<Element>;
  prose: Map<Element, number>;
  total: number;
  /** The article element, where the page marks one. */
  article: Element | null;
  title: Element | null;
}

const plainText = (value: string | null | undefined): string => (value ?? "").normalize("NFC").replace(/\s+/g, " ").trim().toLowerCase();

function insideBox(el: Element): boolean {
  for (let node = el.parentElement; node; node = node.parentElement) {
    const kind = furnitureKind(node);
    if (kind && kind !== "side") return true;
  }
  return false;
}

/** Find the article before removing anything, from structure rather than names. */
export function readPageShape(doc: Document): PageShape {
  const body = doc.body ?? doc.documentElement;
  const prose = measureProse(body);
  const total = prose.get(body) ?? 0;
  const chars = (el: Element) => prose.get(el) ?? 0;

  const declared = [
    doc.querySelector("meta[property='og:title']")?.getAttribute("content"),
    doc.querySelector("meta[name='twitter:title']")?.getAttribute("content"),
    doc.title,
  ].map(plainText).filter(value => value.length >= 8);
  const headings = [...doc.querySelectorAll("h1, h2, h3")].slice(0, 200);
  const title =
    headings.find(el => {
      const text = plainText(el.textContent);
      return text.length >= 8 && declared.some(value => value.includes(text)) && !insideBox(el);
    }) ??
    [...doc.querySelectorAll("article h1, main h1")].find(el => !insideBox(el)) ??
    headings.find(el => el.tagName === "H1" && !insideBox(el)) ??
    null;

  const articles = [...doc.querySelectorAll("article, [itemprop~='articleBody']")];
  const largest = (list: Element[]): Element | null =>
    list.reduce<Element | null>((best, el) => (!best || chars(el) > chars(best) ? el : best), null);
  let article = largest(articles.filter(el => title && el.contains(title)));
  if (!article || chars(article) < total * 0.25) {
    const other = largest(articles.filter(el => {
      const kind = furnitureKind(el);
      return (!kind || kind === "side") && !insideBox(el);
    }));
    if (other && chars(other) >= total * 0.25 && chars(other) > (article ? chars(article) * 2 : 0)) article = other;
  }

  const keep = new Set<Element>([doc.documentElement, body]);
  const hold = (el: Element | null) => {
    for (let node = el; node && !keep.has(node); node = node.parentElement) keep.add(node);
  };
  hold(title);
  hold(article);
  for (const el of doc.querySelectorAll("main, [role='main']")) hold(el);
  for (const el of articles) if (chars(el) >= total * 0.25) hold(el);
  return { keep, prose, total, article, title };
}

/** Enough reading left elsewhere to be sure the article is not in the box. */
const REMAINING_PROSE = 400;

function removable(shape: PageShape, el: Element, kind: FurnitureKind | null): boolean {
  if (shape.keep.has(el)) return false;
  const chars = shape.prose.get(el) ?? 0;
  if (chars * 2 < shape.total) return true;
  // Long comment threads and vendor lists really can outweigh a short article.
  return (kind === "layer" || kind === "thread") && shape.total - chars >= REMAINING_PROSE;
}

const CALLOUT = /(?:^|[\s_-])(?:note|callout|admonition|tip|warning|caution|important|info|alert|starlight-aside)(?:$|[\s_-])/i;

/** A forum or discussion page: the thread is what the reader came for. */
function threadIsThePage(doc: Document, shape: PageShape): boolean {
  let inThreads = 0;
  for (const el of doc.querySelectorAll("[class], [id]")) {
    if (furnitureKind(el) !== "thread" || shape.keep.has(el)) continue;
    let nested = false;
    for (let node = el.parentElement; node && !nested; node = node.parentElement) {
      nested = !shape.keep.has(node) && furnitureKind(node) === "thread";
    }
    if (!nested) inThreads += shape.prose.get(el) ?? 0;
  }
  return inThreads > shape.total * 0.8 && shape.total - inThreads < REMAINING_PROSE;
}

export const HIDDEN_FIGURE = "data-reader-hidden";

/**
 * Some magazines set the pictures of the article itself into <aside>. Such an aside holds nothing but
 * figures that lead nowhere; a box with links, a form or text of its own is not one. The figures move
 * out of it, because every extractor throws an aside away.
 */
function freeFigures(doc: Document, shape: PageShape): void {
  const seen = new Set<string>();
  for (const aside of [...doc.querySelectorAll("aside")]) {
    const figures = [...aside.querySelectorAll("figure")].filter(figure => figure.querySelector("img") && !figure.parentElement?.closest("figure"));
    if (!figures.length || aside.querySelector("a img, form, nav") || furnitureKind(aside)) continue;
    const own = (shape.prose.get(aside) ?? 0) - figures.reduce((sum, figure) => sum + (shape.prose.get(figure) ?? 0), 0);
    if (own > 40) continue;
    // The same picture again for narrow screens: not shown here, or with the same description.
    aside.replaceWith(...figures.filter(figure => {
      const name = figure.querySelector("img")?.getAttribute("alt")?.trim() ?? "";
      if (figure.hasAttribute(HIDDEN_FIGURE) || (name && seen.has(name))) return false;
      seen.add(name);
      return true;
    }));
  }
}

/** Remove page furniture from a clone. Never touches the live page. */
export function stripFurniture(doc: Document, shape: PageShape = readPageShape(doc)): PageShape {
  const discussion = threadIsThePage(doc, shape);
  for (const el of [...doc.querySelectorAll("script, style, noscript, template")]) el.remove();
  freeFigures(doc, shape);
  for (const el of [...doc.querySelectorAll("[hidden]")]) if (removable(shape, el, null)) el.remove();
  for (const el of [...doc.querySelectorAll("nav, footer, aside")]) {
    if (!el.isConnected || el.parentElement?.closest("article")) continue;
    if (el.tagName === "ASIDE" && CALLOUT.test(el.className?.toString?.() ?? "")) continue;
    if (removable(shape, el, null)) el.remove();
  }
  for (const el of [...doc.querySelectorAll("[class], [id]")]) {
    if (!el.isConnected || shape.keep.has(el)) continue;
    const kind = furnitureKind(el);
    if (!kind || (kind === "side" && el.closest("article")) || (kind === "thread" && discussion)) continue;
    if (removable(shape, el, kind)) el.remove();
  }
  return shape;
}

/**
 * Leave only the container that holds both the title and most of the reading.
 * Related stories above or below it otherwise reach the extractors as text.
 */
export function focusOnArticle(doc: Document, shape: PageShape): boolean {
  if (!shape.title) return false;
  const prose = measureProse(doc.body);
  const total = prose.get(doc.body) ?? 0;
  const holders = [shape.article, ...doc.querySelectorAll("main, [role='main']")]
    .filter((el): el is Element => !!el && el.isConnected && el.contains(shape.title))
    .filter(el => (prose.get(el) ?? 0) >= Math.max(REMAINING_PROSE, total * 0.6))
    .sort((a, b) => (prose.get(a) ?? 0) - (prose.get(b) ?? 0));
  const holder = holders[0];
  if (!holder) return false;
  for (let node: Element | null = holder; node && node !== doc.body; node = node.parentElement) {
    for (const sibling of [...(node.parentElement?.children ?? [])]) if (sibling !== node) sibling.remove();
  }
  return true;
}
