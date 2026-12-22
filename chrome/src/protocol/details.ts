// What a manifest says about an article. Every limit here is one the phone enforces: a page with a
// very long title or link must arrive with a shorter one, never fail to arrive.
import { MAX_TITLE_LEN, MAX_URL_LEN } from "./core.js";

export interface ArticleDetails {
  title: string;
  sourceUrl?: string;
  sourceName?: string;
  author?: string;
  /** Seconds since the epoch. */
  publishedAt?: number;
  language?: string;
}

const LONE_SURROGATE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g;

/** At most `max` UTF-16 units, cut between two characters and marked as cut. */
export function clip(value: string, max: number): string {
  if (value.length <= max) return value;
  return `${value.slice(0, max - 1).replace(/[\uD800-\uDBFF]$/, "").trimEnd()}…`;
}

function oneLine(value: unknown, max: number): string | undefined {
  if (typeof value !== "string") return undefined;
  return clip(value.replace(LONE_SURROGATE, "").replace(/[\s\p{Cc}]+/gu, " ").trim(), max) || undefined;
}

function link(value: unknown): string | undefined {
  if (typeof value !== "string" || !value) return undefined;
  if (value.length <= MAX_URL_LEN) return value;
  // Half a link leads nowhere. Only the part after # can go and still open the same page.
  const page = value.split("#", 1)[0]!;
  return page.length <= MAX_URL_LEN ? page : undefined;
}

function publicationTime(value: unknown, nowSecs: number): number | undefined {
  return Number.isSafeInteger(value) && (value as number) > 0 && (value as number) <= nowSecs + 86400 ? value as number : undefined;
}

export function articleDetails(
  raw: { title: string; sourceUrl?: unknown; siteName?: unknown; author?: unknown; publishedAt?: unknown; language?: unknown },
  nowSecs: number,
): ArticleDetails {
  const details: ArticleDetails = { title: oneLine(raw.title, MAX_TITLE_LEN) ?? "Untitled" };
  const sourceUrl = link(raw.sourceUrl);
  const sourceName = oneLine(raw.siteName, 200);
  const author = oneLine(raw.author, 300);
  const publishedAt = publicationTime(raw.publishedAt, nowSecs);
  const language = typeof raw.language === "string" && /^[A-Za-z]{2,3}(?:[-_][A-Za-z0-9]{1,8})*$/.test(raw.language) && raw.language.length <= 16
    ? raw.language : undefined;
  if (sourceUrl) details.sourceUrl = sourceUrl;
  if (sourceName) details.sourceName = sourceName;
  if (author) details.author = author;
  if (publishedAt) details.publishedAt = publishedAt;
  if (language) details.language = language;
  return details;
}
