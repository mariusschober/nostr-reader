// Turn what a page draws into structure Markdown can carry: formulas, code,
// links and line breaks. Works on clones only.

const BLOCK_INSIDE_LINK = "h1,h2,h3,h4,h5,h6,p,div,section,article,ul,ol,li,figure,blockquote,pre,table";

function texOf(el: Element): string | null {
  const annotation = [...el.querySelectorAll("annotation")].find(node => /tex/i.test(node.getAttribute("encoding") ?? ""));
  const raw = annotation?.textContent
    ?? el.getAttribute("data-tex") ?? el.getAttribute("data-latex") ?? el.getAttribute("data-math")
    ?? el.querySelector("math[alttext]")?.getAttribute("alttext") ?? el.getAttribute("alttext");
  const tex = raw?.trim().replace(/^\{\\displaystyle\s*([\s\S]*)\}$/, "$1").replace(/\s+/g, " ").trim();
  return tex || null;
}

/**
 * Formulas are drawn as hundreds of positioned spans next to a hidden copy.
 * Keep the author's own TeX, which stays readable everywhere, instead of
 * dropping both copies.
 */
export function replaceMath(root: ParentNode): number {
  let replaced = 0;
  const hosts = ".katex-display, .katex, .math-block, .math-inline, [data-math], [data-latex], [data-tex], mjx-container, .MathJax_Display, .MathJax, math";
  for (const el of [...root.querySelectorAll(hosts)]) {
    if (!root.contains(el)) continue; // an outer formula already replaced it
    const doc = el.ownerDocument;
    if (!doc || !el.parentNode) continue;
    const tex = texOf(el);
    const block = el.matches(".katex-display, .math-block, .MathJax_Display, math[display='block'], mjx-container[display='true']") ||
      !!el.closest(".katex-display, .math-block");
    const text = tex ? (block ? `$$${tex}$$` : `$${tex}$`) : (el.tagName.toLowerCase() === "math" ? el.textContent?.replace(/\s+/g, " ").trim() : null);
    if (!text) continue;
    const node: Node = block ? Object.assign(doc.createElement("p"), { textContent: text }) : doc.createTextNode(text);
    el.replaceWith(node);
    replaced++;
  }
  return replaced;
}

const LANGUAGE = /(?:^|\s)(?:language-|lang-|highlight-source-|brush:\s*)([A-Za-z0-9+#.-]{1,24})/;

function languageOf(pre: Element): string {
  for (const el of [pre.querySelector("code"), pre, pre.parentElement, pre.parentElement?.parentElement]) {
    if (!el) continue;
    const named = el.getAttribute("data-lang") ?? el.getAttribute("data-language") ?? LANGUAGE.exec(el.getAttribute("class") ?? "")?.[1];
    if (named && /^[A-Za-z0-9+#.-]{1,24}$/.test(named) && !/^(?:none|text|plaintext|plain)$/i.test(named)) return named.toLowerCase();
  }
  return "";
}

const LINE_NUMBERS = ".lineno, .linenos, .line-number, .line-numbers, .line-numbers-rows, .gutter, .rouge-gutter, .hljs-ln-numbers, [data-reader-ui], button, svg, style, script";
const CODE_BLOCKS = new Set(["DIV", "P", "LI", "TR", "OL", "UL", "TABLE", "SECTION"]);

/** Source text of a code block: one line per drawn line, no labels or numbers. */
function codeText(el: Element): string {
  let out = "";
  const visit = (node: Node) => {
    if (node.nodeType === 3) { out += node.nodeValue ?? ""; return; }
    if (node.nodeType !== 1) return;
    const child = node as Element;
    if (child.matches(LINE_NUMBERS)) return;
    if (child.tagName === "BR") { out += "\n"; return; }
    const block = CODE_BLOCKS.has(child.tagName) || child.hasAttribute("data-reader-visual-block");
    if (block && out && !out.endsWith("\n")) out += "\n";
    child.childNodes.forEach(visit);
    if (block && out && !out.endsWith("\n")) out += "\n";
  };
  el.childNodes.forEach(visit);
  return out;
}

/** Reduce every code block to plain `<pre><code class="language-x">`. */
export function normalizeCode(root: ParentNode): void {
  for (const pre of [...root.querySelectorAll("pre")]) {
    const doc = pre.ownerDocument;
    if (!doc || pre.parentElement?.closest("pre")) continue;
    const parts = [...pre.querySelectorAll("code")].filter(code => !code.parentElement?.closest("code"));
    // The label row ("python", "Copy code") sits inside <pre>, beside <code>.
    const text = parts.length ? parts.map(codeText).map(part => part.replace(/\n$/, "")).join("\n") : codeText(pre);
    const code = doc.createElement("code");
    const language = languageOf(pre);
    if (language) code.className = `language-${language}`;
    code.textContent = text.replace(/^\n+/, "").replace(/\s+$/, "");
    pre.replaceChildren(code);
  }
}

const RAISED: Record<string, string> = { 0: "⁰", 1: "¹", 2: "²", 3: "³", 4: "⁴", 5: "⁵", 6: "⁶", 7: "⁷", 8: "⁸", 9: "⁹",
  "+": "⁺", "-": "⁻", "−": "⁻", "=": "⁼", "(": "⁽", ")": "⁾", n: "ⁿ" };
const LOWERED: Record<string, string> = { 0: "₀", 1: "₁", 2: "₂", 3: "₃", 4: "₄", 5: "₅", 6: "₆", 7: "₇", 8: "₈", 9: "₉",
  "+": "₊", "-": "₋", "−": "₋", "=": "₌", "(": "₍", ")": "₎" };

/** "x2" for x² and "H2O" for H₂O change the meaning; other raised text stays as it is. */
export function raiseNumbers(root: ParentNode): void {
  for (const el of [...root.querySelectorAll("sup, sub")]) {
    if (el.closest("pre, code")) continue;
    const signs = el.tagName.toLowerCase() === "sup" ? RAISED : LOWERED;
    const links = el.querySelectorAll("a");
    const target = links.length === 1 ? links[0]! : el;
    const text = target.textContent?.trim() ?? "";
    if (!text || text.length > 6 || text !== el.textContent?.trim() || [...text].some(sign => !(sign in signs))) continue;
    target.textContent = [...text].map(sign => signs[sign]).join("");
  }
}

/** Soft hyphens, byte order marks and control characters are never text; they split words when searched or spoken. */
export function dropInvisible(text: string): string {
  return text.replace(/[\u00ad\ufeff\u0000-\u0008\u000b-\u001f\u007f-\u009f]/g, "");
}

function absolute(value: string | null, base: string): string | null {
  if (!value) return null;
  try { return new URL(value, base).href; } catch { return null; }
}

const PLACEHOLDER = /^data:|(?:^|[/_.-])(?:blank|placeholder|spacer|transparent|1x1|pixel|lazy|loading)[_.-]/i;
/** Wide enough for a phone and small enough to load quickly. */
const PICTURE_WIDTH = 960;

function fromSrcset(value: string | null | undefined): string | null {
  let best: { address: string; width: number } | null = null;
  // An address may itself contain commas, so only a comma after a size or a space separates entries.
  for (const match of (value ?? "").matchAll(/\s*(\S*[^\s,])(?:\s+([\d.]+)([wx]))?\s*(?:,|$)/g)) {
    if (PLACEHOLDER.test(match[1]!)) continue;
    const width = match[3] === "w" ? Number(match[2]) : 480 * Number(match[2] ?? 1);
    const better = !best || (best.width < PICTURE_WIDTH ? width > best.width : width >= PICTURE_WIDTH && width < best.width);
    if (better) best = { address: match[1]!, width };
  }
  return best?.address ?? null;
}

/** Pages show a grey dot until a picture scrolls into view. Take the picture they would have loaded. */
export function choosePictures(root: ParentNode): void {
  for (const image of [...root.querySelectorAll("img")]) {
    const own = image.getAttribute("src");
    const sources = [...(image.closest("picture")?.querySelectorAll("source") ?? [])].filter(source => !source.getAttribute("media"));
    const later = image.closest("picture") ?? image;
    const spare = later.nextElementSibling?.tagName === "NOSCRIPT" ? /<img[^>]+\bsrc=["']([^"']+)/i.exec(later.nextElementSibling.textContent || later.nextElementSibling.innerHTML)?.[1] : undefined;
    const chosen = [image, ...sources].map(el => fromSrcset(el.getAttribute("srcset") ?? el.getAttribute("data-srcset"))).find(Boolean)
      ?? (own && !PLACEHOLDER.test(own) ? own : null)
      ?? ["data-src", "data-original", "data-lazy-src", "data-url"].map(name => image.getAttribute(name)).find(Boolean)
      ?? spare?.replace(/&amp;/g, "&");
    if (chosen && chosen !== own) image.setAttribute("src", chosen);
  }
}

/** Links and pictures must still work away from the page they came from. */
export function resolveReferences(root: ParentNode, base: string): void {
  for (const link of [...root.querySelectorAll("a")]) {
    // A card or heading wrapped in one big link is content, not a link text.
    if (link.querySelector(BLOCK_INSIDE_LINK) || (link.querySelector("img") && !link.textContent?.trim())) {
      link.replaceWith(...link.childNodes);
      continue;
    }
    const href = link.getAttribute("href");
    if (!href) continue;
    const resolved = absolute(href, base);
    if (!resolved || !/^(?:https?|mailto):/i.test(resolved)) link.removeAttribute("href");
    else link.setAttribute("href", resolved);
  }
  choosePictures(root);
  for (const image of [...root.querySelectorAll("img")]) {
    const resolved = absolute(image.getAttribute("src"), base);
    if (!resolved) continue;
    image.setAttribute("src", resolved);
    // The choice is made. Extractors take any other attribute that looks like the address of a picture
    // for the better one: on Wikipedia that is the page about the picture.
    for (const { name, value } of [...image.attributes]) {
      if (name !== "src" && name !== "alt" && name !== "title" && (name === "loading" || /srcset|^data-src/.test(name) || /\.(?:jpe?g|png|webp|gif|avif|svg)\b|^https?:/i.test(value))) image.removeAttribute(name);
    }
  }
}

/** Text drawn with preserved line breaks (posts, captions) keeps them. */
export function keepLineBreaks(root: Element): void {
  const doc = root.ownerDocument;
  const walker = doc.createTreeWalker(root, 4 /* SHOW_TEXT */);
  const nodes: Text[] = [];
  for (let node = walker.nextNode(); node; node = walker.nextNode()) nodes.push(node as Text);
  for (const node of nodes) {
    if (!node.data.includes("\n") || node.parentElement?.closest("pre, code")) continue;
    const pieces = node.data.split(/\r?\n/);
    const fragment = doc.createDocumentFragment();
    pieces.forEach((piece, index) => {
      if (index) fragment.append(doc.createElement("br"));
      if (piece) fragment.append(piece);
    });
    node.replaceWith(fragment);
  }
}

/** A gallery on a wiki is a list of pictures with a text below each: figures, or the text is taken for two. */
function openGalleries(root: ParentNode): void {
  for (const gallery of [...root.querySelectorAll("ul.gallery")]) {
    const doc = gallery.ownerDocument;
    const figures = [...gallery.querySelectorAll("li.gallerybox")].flatMap(box => {
      const image = box.querySelector("img");
      if (!image) return [];
      const figure = doc.createElement("figure");
      figure.append(image);
      const text = box.querySelector(".gallerytext");
      if (text?.textContent?.trim()) {
        const caption = doc.createElement("figcaption");
        caption.append(...text.childNodes);
        figure.append(caption);
      }
      return [figure];
    });
    if (figures.length) gallery.replaceWith(...figures);
  }
}

/** A comma alone in italics looks the same without them, and its marks would stand in the text. */
function dropEmptyEmphasis(root: ParentNode): void {
  for (const el of [...root.querySelectorAll("em, i, strong, b")]) {
    const text = el.textContent ?? "";
    if (text && !/[\p{L}\p{N}]/u.test(text) && !el.querySelector("img, svg") && !el.closest("pre, code")) el.replaceWith(...el.childNodes);
  }
}

export function normalizeStructure(root: ParentNode, base: string): void {
  openGalleries(root);
  dropEmptyEmphasis(root);
  replaceMath(root);
  normalizeCode(root);
  raiseNumbers(root);
  resolveReferences(root, base);
}
