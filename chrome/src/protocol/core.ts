// Reader core algorithms (TS mirror of rust-core + PROTOCOL.md).
export const READER_PROTOCOL = "reader/2";
export const RUMOR_KIND = 30078;
export const SYNC_WINDOW_DAYS = 10;
export const MAX_COMPRESSED_BYTES = 5 * 1024 * 1024;
export const MAX_EXPANDED_BYTES = 20 * 1024 * 1024;
export const MAX_CHUNKS = 512;
/**
 * Compressed bytes in one chunk. Encryption, base64 and JSON make about 3.4 bytes of event out of
 * each one, twice wrapped: 16 KiB becomes a 55 KB event, 24 KiB one of 77 KB. Many relays run with
 * their software's limit of 64 KiB for an event and refuse the larger one.
 */
export const CHUNK_BYTES = 16 * 1024;
export const MAX_TITLE_LEN = 500;
export const MAX_URL_LEN = 2000;

/**
 * What PROTOCOL.md counts as white space. Every runtime uses this list and never its own idea of
 * white space: JavaScript, Java, Swift and Rust disagree about the no-break space, the byte order
 * mark and a few others, and one character of difference used to make the phone refuse an article.
 */
function isLineSpace(code: number): boolean {
  if (code <= 0x20) return code === 0x20 || (code >= 0x09 && code <= 0x0d) || code >= 0x1c;
  if (code < 0x1680) return code === 0xa0;
  return (code >= 0x2000 && code <= 0x200a) || code === 0x1680 || code === 0x180e || code === 0x2028 ||
    code === 0x2029 || code === 0x202f || code === 0x205f || code === 0x3000;
}

function trimLineEnd(line: string): string {
  let end = line.length;
  while (end > 0 && isLineSpace(line.charCodeAt(end - 1))) end -= 1;
  return line.slice(0, end);
}

function trimLineStart(line: string): string {
  let start = 0;
  while (start < line.length && isLineSpace(line.charCodeAt(start))) start += 1;
  return line.slice(start);
}

/** Between two words: the same list without the control characters and U+180E. */
const WORD_SPACE = /[\t\n\f\r\p{Z}]+/u;

export function canonicalize(input: string): string {
  const nfc = input.normalize("NFC");
  const lf = nfc.replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const kept: string[] = [];
  let blanks = 0;
  for (const raw of lf.split("\n")) {
    const line = trimLineEnd(raw);
    if (line === "") {
      if (kept.length > 0) blanks = Math.min(2, blanks + 1);
      continue;
    }
    for (; blanks > 0; blanks -= 1) kept.push("");
    kept.push(line);
  }
  return kept.join("\n") + "\n";
}

// Characters that Markdown reads as markup. "<" and "&" matter as much as "*": without them
// "List<String>" reached the phone as "List", and "&amp;lt;" as "<".
const MARKUP = /[\\`*[\]~]|_(?![\p{L}\p{N}])|(?<![\p{L}\p{N}])_|<(?=[A-Za-z!/?])|&(?=#?[A-Za-z0-9]{1,32};)/gu;
/** Would start a heading, quote, list, underline or rule, but only at the start of a line. */
const LINE_MARK = /^(?:#{1,6}(?=[ \t]|$)|>|[+-](?=[ \t]|$)|-(?=-)|=+[ \t]*$)/gm;
const LINE_NUMBER = /^(\d{1,9})([.)])(?=[ \t]|$)/gm;

/** Text that must be shown exactly as written. Mirrored in ReaderCore.kt, pinned by text-v2.json. */
export function escapeText(text: string): string {
  return text.replace(MARKUP, "\\$&").replace(LINE_MARK, "\\$&").replace(LINE_NUMBER, "$1\\$2");
}

/** The same for whole lines of plain text, whose indentation Markdown would take for code. */
export function escapePlainText(input: string): string {
  return escapeText(input.replace(/^[ \t]+/gm, ""));
}

export async function sha256HexBytes(bytes: Uint8Array): Promise<string> {
  const d = await crypto.subtle.digest("SHA-256", bytes as BufferSource);
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export async function documentId(canonical: string): Promise<string> {
  return sha256HexBytes(new TextEncoder().encode(canonical));
}

export function syncSince(nowSecs: number): number {
  // CRITICAL: rolling window, never last-sync (NIP-59 randomized past timestamps).
  return nowSecs - SYNC_WINDOW_DAYS * 86400;
}

/** A display hint: the receiver counts again and never refuses an article over this number. */
export function wordCount(canonical: string): number {
  let inFence = false;
  let n = 0;
  for (const line of canonical.split("\n")) {
    const t = trimLineStart(trimLineEnd(line));
    if (t.startsWith("```")) { inFence = !inFence; continue; }
    if (inFence) continue;
    for (const w of t.split(WORD_SPACE)) {
      if (!w) continue;
      if (w.startsWith("http://") || w.startsWith("https://")) continue;
      if (/^[-*+>]+$/.test(w) || /^\p{Nd}+[.)]$/u.test(w)) continue;
      n += 1;
    }
  }
  return n;
}

export function readingMinutes(words: number): number {
  return Math.max(1, Math.ceil(words / 225));
}

// RSVP policy object (single source; Android/Mac mirror it).
export function focalIndex(tokenLen: number): number {
  if (tokenLen <= 1) return 0;
  if (tokenLen <= 5) return 1;
  if (tokenLen <= 9) return 2;
  if (tokenLen <= 13) return 3;
  return Math.min(tokenLen - 1, Math.round(tokenLen * 0.35));
}

export function rsvpFactor(token: string, paragraphBreak: boolean, headingBreak: boolean): number {
  if (headingBreak || paragraphBreak) return 2.7;
  const len = [...token].length;
  let f = 1.0;
  if (len > 12) f = 1.2; else if (len > 8) f = 1.1;
  const last = token.slice(-1);
  if (last === "." || last === "!" || last === "?") f = Math.max(f, 2.2);
  else if (last === "," || last === ";" || last === ":") f = Math.max(f, 1.4);
  return f;
}

export function checkLimits(args: { compressedBytes: number; expandedBytes: number; titleLen: number; urlLen: number; chunkCount: number }): void {
  if (args.expandedBytes < 1 || args.expandedBytes > MAX_EXPANDED_BYTES) throw new Error("expanded transfer must be 1 byte to 20 MiB");
  if (args.compressedBytes < 1) throw new Error("compressed transfer must not be empty");
  if (args.compressedBytes > MAX_COMPRESSED_BYTES) throw new Error("compressed transfer exceeds 5 MiB");
  if (args.chunkCount > MAX_CHUNKS) throw new Error("chunk count exceeds 512");
  if (args.titleLen > MAX_TITLE_LEN) throw new Error("title too long");
  if (args.urlLen > MAX_URL_LEN) throw new Error("url too long");
}
