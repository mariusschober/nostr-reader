/** @vitest-environment jsdom */
import { describe, it, expect } from "vitest";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { JSDOM } from "jsdom";
import { extractGeneric, meaningfulSelection } from "../src/extraction/pipeline.js";
import { adapterFor } from "../src/providers/adapters.js";

function load(rel: string): string {
  return readFileSync(join(process.cwd(), "..", "shared", "fixtures", rel), "utf8");
}

describe("generic extraction", () => {
  it("shows a wiki gallery as pictures with one caption each, and no headings without their notes", async () => {
    const words = "The painter spent whole nights at his desk, looking for the vanishing point, and his wife called him to bed in vain. ".repeat(6);
    const page = `<html><head><title>Paolo the Painter</title></head><body><article><h1>Paolo the Painter</h1><p>${words}</p>
      <ul class="gallery"><li class="gallerybox"><div class="thumb"><span typeof="mw:File"><a href="/wiki/File:A.jpg" title="A battle"><img src="/a.jpg" alt="A battle"></a></span></div><div class="gallerytext">A battle, tempera</div></li></ul>
      <h2>Works</h2><p>${words}</p><h2>Notes and references</h2><h3>Notes</h3><h3>References</h3><h2>Sources</h2><p>${words}</p></article></body></html>`;
    const dom = new JSDOM(page, { url: "https://wiki.example.org/wiki/Paolo" });
    const { markdown } = await extractGeneric(dom.window.document, "https://wiki.example.org/wiki/Paolo");
    expect(markdown).toContain("![A battle](https://wiki.example.org/a.jpg)\n\n*A battle, tempera*");
    expect(markdown.match(/A battle, tempera/g)).toHaveLength(1);
    expect(markdown.match(/^#+ .*$/gm)?.slice(1)).toEqual(["## Works", "## Sources"]);
  });

  it("keeps article, drops nav/ads/footer/comments", async () => {
    const dom = new JSDOM(load("generic/article-noise.html"), { url: "https://example.com/a" });
    const doc = await extractGeneric(dom.window.document, "https://example.com/a");
    expect(doc.confidence).toBe("high");
    expect(doc.markdown).toMatch(/Quiet Cost of Speed/);
    expect(doc.markdown).toMatch(/First real paragraph/);
    expect(doc.markdown).not.toMatch(/Buy now/);
    expect(doc.markdown).not.toMatch(/We use cookies/);
    expect(doc.markdown).not.toMatch(/Copyright/);
    expect(doc.markdown).not.toMatch(/User123/);
  });

  // §3D: a CSS-blind converter fuses text from two visually separate boxes when
  // the source has no whitespace between the tags (chart legends, block eyebrows).
  it("keeps a word boundary between visually-block inline boxes", async () => {
    const html = `<!doctype html><html><head><style>
        .eyebrow { display: block; }
        .legend { display: flex; }
      </style></head><body><main><article>
      <h1>Report on merged labels</h1>
      <h2><span class="eyebrow">Finding 4: Labor vs. capital share</span>The pie will grow, but a larger share might go to capital</h2>
      <p>Body paragraph one has enough words that the extractor treats this document as a real article rather than a fragment of navigation chrome or an empty shell. It keeps talking so the word count and the text ratio both clear the confidence thresholds used by the generic extractor scoring function that decides between the primary and fallback candidates for the page.</p>
      <p><span class="legend">Knowledge workers</span><span class="legend">All other workers</span></p>
      </article></main></body></html>`;
    const dom = new JSDOM(html, { url: "https://example.com/report" });
    const doc = await extractGeneric(dom.window.document, "https://example.com/report");
    expect(doc.markdown).not.toMatch(/workersAll/);
    expect(doc.markdown).toMatch(/Knowledge workers\s+All other workers/);
    expect(doc.markdown).not.toMatch(/shareThe/);
    expect(doc.markdown).toMatch(/capital share\s+The pie/);
  });

  it("keeps shared classes inline in prose while blocking them in legends", async () => {
    const html = `<!doctype html><html><head><style>.legend .shared{display:block} p .shared{display:inline}</style></head><body><main><article>
      <h1>Shared class contexts</h1>
      <div class="legend"><span class="shared">Legend</span></div>
      <p>micro<span class="shared">scope</span>s and enough body text here to clear the extractor confidence thresholds comfortably for this focused boundary test of shared class handling.</p>
      <p>Second body paragraph adds enough words that the extractor treats this document as a real article rather than a fragment of navigation chrome or an empty shell for scoring.</p>
      </article></main></body></html>`;
    const dom = new JSDOM(html, { url: "https://example.com/shared" });
    const doc = await extractGeneric(dom.window.document, "https://example.com/shared");
    expect(doc.markdown).toMatch(/microscopes/);
    expect(doc.markdown).not.toMatch(/micro scope/);
  });

  it("separates classless block spans without touching live DOM or leaking markers", async () => {
    const html = `<!doctype html><html><body><main><article>
      <h1>Classless blocks</h1>
      <p><span style="display:block">Knowledge workers</span><span style="display:block">All other workers</span></p>
      <p>Body paragraph adds enough words that the extractor treats this document as a real article rather than a fragment for scoring and confidence thresholds.</p>
      </article></main></body></html>`;
    const dom = new JSDOM(html, { url: "https://example.com/classless" });
    const live = dom.window.document;
    const before = live.body.textContent;
    const doc = await extractGeneric(live, "https://example.com/classless");
    expect(doc.markdown).toMatch(/Knowledge workers\s+All other workers/);
    expect(live.body.textContent).toBe(before);
    expect(doc.markdown).not.toMatch(/data-reader-visual-block/);
  });

  it("leaves genuine inline formatting and punctuation untouched", async () => {
    const html = `<!doctype html><html><head><style>.plain { display: inline; }</style></head><body><main><article>
      <h1>Inline boundaries</h1>
      <p>This has <strong>bold</strong> and <em>quiet</em> words inline, plus a <span class="plain">plain</span> word and 12<sup>th</sup> and (parens) intact across enough text to clear the extractor confidence thresholds comfortably and reliably for the generic path here today without any visual block spaces being inserted anywhere in the output.</p>
      </article></main></body></html>`;
    const dom = new JSDOM(html, { url: "https://example.com/inline" });
    const doc = await extractGeneric(dom.window.document, "https://example.com/inline");
    expect(doc.markdown).toMatch(/This has \*\*bold\*\* and (?:\*quiet\*|_quiet_) words inline/);
    expect(doc.markdown).toContain("12th");
    expect(doc.markdown).toContain("(parens)");
  });
});

describe("provider adapters", () => {
  it("chatgpt: finds response and preserves structure", () => {
    const dom = new JSDOM(load("chatgpt/response.html"), { url: "https://chatgpt.com/c/1" });
    const a = adapterFor("https://chatgpt.com/c/1")!;
    expect(a.id).toBe("chatgpt");
    const resps = a.findAssistantResponses(dom.window.document);
    expect(resps.length).toBeGreaterThan(0);
    const doc = a.extractResponse(resps[0], "T", "https://chatgpt.com/c/1");
    expect(doc.markdown).toMatch(/batch the writes/);
    expect(doc.markdown).toMatch(/the docs/);
  });
  it("claude/gemini/perplexity match their hosts", () => {
    expect(adapterFor("https://claude.ai/chat/1")?.id).toBe("claude");
    expect(adapterFor("https://gemini.google.com/app/1")?.id).toBe("gemini");
    expect(adapterFor("https://www.perplexity.ai/search/1")?.id).toBe("perplexity");
  });
});

describe("selection", () => {
  it("honors every nonblank deliberate selection", () => {
    expect(meaningfulSelection("hi")).toBe(true);
    expect(meaningfulSelection(" \n\t")).toBe(false);
    expect(meaningfulSelection("word ".repeat(12))).toBe(true);
    expect(meaningfulSelection("x".repeat(80))).toBe(true);
  });
});

describe("structured response capture", () => {
  it("preserves emphasis, fenced code, nested lists, and table cells without button text", () => {
    const dom = new JSDOM(`<div data-message-author-role="assistant"><p><strong>Bold</strong> and <em>quiet</em></p><pre><code>line one\nline two</code></pre><ol><li>First<ul><li>Nested</li></ul></li></ol><table><tr><th>Name</th><th>Value</th></tr><tr><td>A</td><td>1 | 2</td></tr></table><button data-reader-ui="capture">Reader</button></div>`);
    const adapter = adapterFor("https://chatgpt.com/c/1")!;
    const captured = adapter.extractResponse(adapter.findAssistantResponses(dom.window.document)[0], "T", "https://chatgpt.com/c/1");
    expect(captured.markdown).toContain("**Bold**");
    expect(captured.markdown).toMatch(/(?:\*quiet\*|_quiet_)/);
    expect(captured.markdown).toContain("```\nline one\nline two\n```");
    expect(captured.markdown).toContain("Nested");
    expect(captured.markdown).toContain("| Name | Value |");
    expect(captured.markdown).toContain("1 \\| 2");
    expect(captured.markdown).not.toContain("Reader");
  });
  it("rejects provider-lookalike hosts and malformed URLs", () => {
    expect(adapterFor("https://chatgpt.com.attacker.example/")).toBeNull();
    expect(adapterFor("https://notclaude.ai/")).toBeNull();
    expect(adapterFor("not a URL")).toBeNull();
  });
});

it("raises numbers and drops characters nobody can see", async () => {
  const { raiseNumbers, dropInvisible } = await import("../src/extraction/normalize.js");
  const box = document.createElement("div");
  box.innerHTML = "x<sup>2</sup> H<sub>2</sub>O 4<sup>th</sup> <a href='#1'>note</a><sup><a href='#2'>12</a></sup> <code>a<sup>2</sup></code>";
  raiseNumbers(box);
  expect(box.textContent).toBe("x² H₂O 4th note¹² a2");
  expect(dropInvisible("Donau\u00addampf\ufeff\u0007\tx\n")).toBe("Donaudampf\tx\n");
});

describe("post titles", () => {
  it("say who wrote what, without the site and the links", async () => {
    const { postTitle } = await import("../src/providers/adapters.js");
    expect(postTitle('(3) Ada Lovelace on X: "Notes on the engine https://t.co/abc" / X')).toBe("Ada Lovelace: Notes on the engine");
    expect(postTitle('Ada on X: "https://t.co/abc" / X')).toBe("Ada");
    expect(postTitle(`Ada on X: "${"word ".repeat(40)}" / X`)).toMatch(/^Ada: (word ?){10,18}…$/);
    expect(postTitle("A long article / X")).toBe("A long article");
  });
});

describe("a post on X", () => {
  it("is the one whose address is open, not a reply that links back to it", async () => {
    const { xAdapter } = await import("../src/providers/adapters.js");
    const post = (name: string, id: number, words: string) => `<article data-testid="tweet"><a href="/${name}/status/${id}"><time>1 h</time></a>
      <div data-testid="tweetText">${words}</div></article>`;
    const { document } = new JSDOM(`<body>${post("ada", 1, "What comes before") + post("ada", 2, "The post itself") +
      post("bob", 3, 'See <a href="https://x.com/ada/status/2">x.com/ada/status/2</a> again')}</body>`, { url: "https://x.com/ada/status/2" }).window;
    expect(xAdapter.findAssistantResponses(document).map(el => el.textContent)).toEqual(["The post itself"]);
  });
});

describe("picture addresses", () => {
  it("are those the page would have loaded, at a width a phone can use", async () => {
    const { choosePictures } = await import("../src/extraction/normalize.js");
    const chosen = (html: string) => {
      const { document } = new JSDOM(`<body>${html}</body>`).window;
      choosePictures(document.body);
      return document.querySelector("img")!.getAttribute("src");
    };
    expect(chosen('<img src="a.jpg">')).toBe("a.jpg");
    expect(chosen('<img src="data:image/gif;base64,R0" data-src="real.jpg">')).toBe("real.jpg");
    expect(chosen('<img src="s.jpg" srcset="s.jpg 320w, m.jpg 1024w, l.jpg 4000w">')).toBe("m.jpg");
    expect(chosen('<img src="s.jpg" srcset="https://c.example/w_424,c_limit/x.png 424w, https://c.example/w_848,c_limit/x.png 848w">')).toBe("https://c.example/w_848,c_limit/x.png");
    expect(chosen('<picture><source srcset="big.webp 1200w"><img src="/img/placeholder.gif"></picture>')).toBe("big.webp");
    expect(chosen('<img src="/spacer.gif"><noscript><img src="real.png?a=1&amp;b=2"></noscript>')).toBe("real.png?a=1&b=2");
  });
});
