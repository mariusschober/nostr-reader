import { describe, expect, it } from "vitest";
import { articleDetails, clip } from "../src/protocol/details.js";

const NOW = 1_797_900_000;

describe("article details in a manifest", () => {
  it("shortens a title that is too long instead of refusing the article", () => {
    const { title } = articleDetails({ title: "word ".repeat(300) }, NOW);
    expect(title.length).toBeLessThanOrEqual(500);
    expect(title.endsWith("word…")).toBe(true);
  });
  it("never cuts a character in half", () => {
    const cut = clip(`${"a".repeat(498)}👩🏽‍💻 more`, 500);
    expect(cut).toBe(`${"a".repeat(498)}…`);
    expect(JSON.parse(JSON.stringify(cut))).toBe(cut);
    expect(articleDetails({ title: "half \ud83d done" }, NOW).title).toBe("half done");
  });
  it("puts a title on one line and names an article without one", () => {
    expect(articleDetails({ title: "  The\n\tlong\u00a0way \u0007 home " }, NOW).title).toBe("The long way home");
    expect(articleDetails({ title: " \n " }, NOW).title).toBe("Untitled");
  });
  it("keeps a link whole or leaves it out", () => {
    const page = `https://example.com/${"a".repeat(1900)}`;
    expect(articleDetails({ title: "t", sourceUrl: page }, NOW).sourceUrl).toBe(page);
    expect(articleDetails({ title: "t", sourceUrl: `${page}#:~:text=${"b".repeat(200)}` }, NOW).sourceUrl).toBe(page);
    expect(articleDetails({ title: "t", sourceUrl: `https://example.com/?q=${"c".repeat(2100)}` }, NOW)).toEqual({ title: "t" });
  });
  it("adds only what is known and plausible", () => {
    expect(articleDetails({ title: "t", siteName: "The Verge", author: "Ada\nLovelace", publishedAt: NOW - 5, language: "de-AT" }, NOW))
      .toEqual({ title: "t", sourceName: "The Verge", author: "Ada Lovelace", publishedAt: NOW - 5, language: "de-AT" });
    expect(articleDetails({ title: "t", siteName: " ", author: 7, publishedAt: NOW + 9e6, language: "not a language" }, NOW)).toEqual({ title: "t" });
    expect(articleDetails({ title: "t", publishedAt: 1.5 }, NOW)).toEqual({ title: "t" });
  });
});
