/** @vitest-environment jsdom */
import { describe, expect, it } from "vitest";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { JSDOM } from "jsdom";
import { extractGeneric } from "../src/extraction/pipeline.js";
import { furnitureName, readPageShape, stripFurniture } from "../src/extraction/furniture.js";

const shared = (path: string) => readFileSync(join(process.cwd(), "..", "shared", "fixtures", path), "utf8");
const names = JSON.parse(shared("furniture/names.json")) as Record<string, string[]>;
const pages = (JSON.parse(shared("pages/expected.json")) as { pages: Array<{ file: string; url: string; title: string; keep: string[]; drop: string[] }> }).pages;

describe("names of page furniture", () => {
  for (const kind of ["layer", "thread", "box", "side"]) {
    it(`recognizes ${kind} names`, () => {
      expect(names[kind]!.filter(name => furnitureName(name) !== kind).map(name => [name, furnitureName(name)])).toEqual([]);
    });
  }
  it("never reads state, layout or article names as furniture", () => {
    expect(names.innocent!.filter(name => furnitureName(name) !== null).map(name => [name, furnitureName(name)])).toEqual([]);
  });
});

describe("articles on common publishing systems keep their text", () => {
  for (const page of pages) {
    it(page.file, async () => {
      const dom = new JSDOM(shared(`pages/${page.file}`), { url: page.url });
      const captured = await extractGeneric(dom.window.document, page.url);
      expect(captured.title).toBe(page.title);
      expect(captured.hasBody).toBe(true);
      for (const phrase of page.keep) expect(captured.markdown).toContain(phrase);
      for (const phrase of page.drop) expect(captured.markdown).not.toContain(phrase);
    });
  }
});

describe("the article is found before anything is removed", () => {
  const load = (html: string) => new JSDOM(html, { url: "https://example.org/x" }).window.document;
  const sentence = "The keeper counted the ships that did not come, because those were the ones the town would ask about in the morning. ";

  it("keeps an opinion piece whose own class is only the word comment", () => {
    const doc = load(`<body><article class="comment"><h1>Why I still write letters</h1><p>${sentence.repeat(6)}</p></article><div class="comments"><p>First!</p></div></body>`);
    stripFurniture(doc);
    expect(doc.body.textContent).toContain("ships that did not come");
    expect(doc.body.textContent).not.toContain("First!");
  });
  it("keeps the article when a dialog marks the rest of the page hidden", () => {
    const doc = load(`<body><div id="app" hidden><h1>Why I still write letters</h1><p>${sentence.repeat(6)}</p></div><div class="cookie-banner"><p>Accept?</p></div></body>`);
    stripFurniture(doc);
    expect(doc.body.textContent).toContain("ships that did not come");
    expect(doc.body.textContent).not.toContain("Accept?");
  });
  it("does not mistake a comment for the article element", () => {
    const doc = load(`<body><div class="post"><h2 class="t">Why I still write letters</h2><p>${sentence.repeat(6)}</p></div>
      <div id="comments"><article class="comment-body"><p>${sentence.repeat(9)}</p></article></div></body>`);
    doc.title = "Why I still write letters";
    const shape = readPageShape(doc);
    expect(shape.article).toBeNull();
    expect(shape.title?.className).toBe("t");
  });
  it("keeps callouts that documentation sites write as asides", () => {
    const doc = load(`<body><main><h1>Installing the pump</h1><p>${sentence.repeat(4)}</p><aside class="callout note"><p>Switch off the water first.</p></aside><aside class="promo"><p>Buy our hose.</p></aside></main></body>`);
    stripFurniture(doc);
    expect(doc.body.textContent).toContain("Switch off the water first.");
    expect(doc.body.textContent).not.toContain("Buy our hose.");
  });
});

it("says that there is nothing to save when a page has a title and no text", async () => {
  const doc = new JSDOM(`<!doctype html><title>Dashboard</title><body><h1>Dashboard</h1><nav><a href="/a">Start</a></nav></body>`, { url: "https://example.org/d" }).window.document;
  const captured = await extractGeneric(doc, "https://example.org/d");
  expect(captured.confidence).toBe("low");
  expect(captured.hasBody).toBe(false);
});

it("keeps the replies on a page that is nothing but a discussion", () => {
  const reply = "I kept the old pump for nine winters and it never failed once, although the seals had to be changed by hand every spring. ";
  const doc = new JSDOM(`<!doctype html><title>Ask: which pump do you use?</title><body><h1>Ask: which pump do you use?</h1>
    <div class="comment"><p>${reply.repeat(5)}</p></div><div class="comment"><p>${reply.repeat(4)}</p></div></body>`, { url: "https://forum.example.org/1" }).window.document;
  stripFurniture(doc);
  expect(doc.querySelectorAll(".comment")).toHaveLength(2);
});
