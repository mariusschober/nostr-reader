// Messages of reader/3: what two connected devices tell each other besides articles and receipts.
// Same seal, wrap and sender check as reader/2, which stays as it is. Nobody sends any of this but
// `hello` to a device that has not said hello itself, so an older version never has to understand it.
import { BLOSSOM_BLOB_PROTOCOL, encryptBlossomBlob, type EncryptedBlobDescriptor } from "../nostr/blossom.js";
import { sha256HexBytes } from "./core.js";

export const READER_3 = "reader/3";
export const PICTURES_MIME = "application/x-reader-pictures";
export const PICTURE_KIND = 30078;
export const SLICE_BYTES = 45_000;
export const MAX_PICTURES = 40;
export const MAX_PACK_BYTES = 1_500_000;
export const MAX_MESSAGE_BYTES = 16 * 1024;
export const MAX_STATE_ENTRIES = 100;

const HEX_16 = /^[0-9a-f]{32}$/;
const HEX_32 = /^[0-9a-f]{64}$/;
const DEVICE = /^[0-9a-f]{16}$/;
const CAPABILITY = /^[a-z][a-z0-9-]{0,31}$/;
const YEAR_2020 = 1_577_836_800_000;
const DAY = 86_400_000;

export type Capability = "pictures-1" | "avif" | "state-1" | "articles-1";

export interface Hello {
  protocol: typeof READER_3; type: "hello";
  device: string; name: string; kind: "chrome" | "android"; version: string; can: string[]; at: number;
}

export interface PictureItem { src: string; mime: "image/avif" | "image/webp"; width: number; height: number; offset: number; bytes: number }

export interface PicturesMessage {
  protocol: typeof READER_3; type: "pictures";
  documentId: string; packId: string; author: string; relays: string[]; slices: number;
  blob: Omit<EncryptedBlobDescriptor, "url">; items: PictureItem[]; createdAt: number; expiresAt: number;
}

export type StateValue = string | number | null | Record<string, unknown>;
export interface StateEntry { kind: string; id: string; value: StateValue; at: number; by: string }
export interface StateMessage { protocol: typeof READER_3; type: "state"; entries: StateEntry[] }

function check(condition: unknown, what: string): asserts condition {
  if (!condition) throw new Error(`invalid ${what}`);
}

function exact(value: unknown, keys: string[], what: string): Record<string, unknown> {
  check(value && typeof value === "object" && !Array.isArray(value), what);
  const found = Object.keys(value).sort();
  check(found.length === keys.length && [...keys].sort().every((key, index) => key === found[index]), `${what} fields`);
  return value as Record<string, unknown>;
}

const text = (value: unknown, max: number): value is string => typeof value === "string" && value.length <= max;
const whole = (value: unknown, min: number, max: number): value is number => Number.isSafeInteger(value) && Number(value) >= min && Number(value) <= max;
const matches = (value: unknown, pattern: RegExp): value is string => typeof value === "string" && pattern.test(value);

function header(value: unknown, type: string, keys: string[]): Record<string, unknown> {
  const message = exact(value, ["protocol", "type", ...keys], type);
  check(message["protocol"] === READER_3 && message["type"] === type, `${type} type`);
  return message;
}

export function validateHello(value: unknown, nowMillis: number): Hello {
  const message = header(value, "hello", ["device", "name", "kind", "version", "can", "at"]);
  check(matches(message["device"], DEVICE), "device");
  check(text(message["name"], 80) && text(message["version"], 32), "device name");
  check(message["kind"] === "chrome" || message["kind"] === "android", "device kind");
  const can = message["can"];
  check(Array.isArray(can) && can.length <= 16 && can.every(item => matches(item, CAPABILITY)), "capabilities");
  check(whole(message["at"], YEAR_2020, nowMillis + DAY), "time");
  return message as unknown as Hello;
}

/** `relays` must be relays of this connection: a message never makes a phone call a stranger. */
export function validatePictures(value: unknown, connectionRelays: readonly string[], nowSecs: number): PicturesMessage {
  const message = header(value, "pictures", ["documentId", "packId", "author", "relays", "slices", "blob", "items", "createdAt", "expiresAt"]);
  check(matches(message["documentId"], HEX_32) && matches(message["packId"], HEX_16) && matches(message["author"], HEX_32), "picture identity");
  const relays = message["relays"];
  check(Array.isArray(relays) && relays.length >= 1 && relays.length <= 3 && new Set(relays).size === relays.length &&
    relays.every(relay => connectionRelays.includes(relay as string)), "picture relays");
  check(whole(message["createdAt"], 1, nowSecs + 600) && whole(message["expiresAt"], nowSecs + 1, Number(message["createdAt"]) + 7 * 86400 + 600), "picture time");
  const blob = exact(message["blob"], ["protocol", "sha256", "keyHex", "nonceHex", "mime", "ciphertextBytes", "plaintextBytes"], "picture blob");
  check(blob["protocol"] === BLOSSOM_BLOB_PROTOCOL && blob["mime"] === PICTURES_MIME && matches(blob["sha256"], HEX_32) &&
    matches(blob["keyHex"], HEX_32) && matches(blob["nonceHex"], /^[0-9a-f]{24}$/), "picture blob");
  check(whole(blob["plaintextBytes"], 1, MAX_PACK_BYTES) && blob["ciphertextBytes"] === Number(blob["plaintextBytes"]) + 16, "picture size");
  check(message["slices"] === Math.ceil(Number(blob["ciphertextBytes"]) / SLICE_BYTES), "picture slices");
  const items = message["items"];
  check(Array.isArray(items) && items.length >= 1 && items.length <= MAX_PICTURES, "pictures");
  let offset = 0;
  const sources = new Set<string>();
  for (const entry of items) {
    const item = exact(entry, ["src", "mime", "width", "height", "offset", "bytes"], "picture");
    check(matches(item["src"], HEX_16) && !sources.has(item["src"]), "picture source");
    sources.add(item["src"]);
    check(item["mime"] === "image/avif" || item["mime"] === "image/webp", "picture type");
    check(whole(item["width"], 1, 4096) && whole(item["height"], 1, 8192), "picture dimensions");
    check(item["offset"] === offset && whole(item["bytes"], 1, MAX_PACK_BYTES), "picture position");
    offset += Number(item["bytes"]);
  }
  check(offset === blob["plaintextBytes"], "picture size");
  return message as unknown as PicturesMessage;
}

const PLACES = ["inbox", "priority", "later", "archived", "deleted"];

function validValue(kind: string, id: string, value: unknown): boolean {
  const document = matches(id, HEX_32);
  switch (kind) {
    case "article": {
      if (!document) return false;
      const article = exact(value, ["title", "url"], "article");
      return text(article["title"], 500) && (article["url"] === null || (text(article["url"], 2000) && /^https?:\/\//.test(article["url"])));
    }
    case "place": return document && PLACES.includes(value as string);
    // Thousandths, and the letter in the article the reading had reached.
    case "progress": {
      if (!document) return false;
      const progress = exact(value, ["share", "block", "offset"], "progress");
      return whole(progress["share"], 0, 1000) && text(progress["block"], 40) && whole(progress["offset"], 0, 1 << 26);
    }
    case "marks": return document && whole(value, 0, 100_000);
    case "label": return /^[0-9a-f]{64}\/[^/].{0,49}$/su.test(id) && (value === null || (text(value, 50) && value.length > 0));
    case "highlight": return matches(id, /^[0-9a-zA-Z-]{8,64}$/) && (value === null || (typeof value === "object" && !Array.isArray(value)));
    default: return false;
  }
}

/** One bad entry never spoils its neighbours, and a kind that came later is left out, not refused. */
export function validateState(value: unknown, nowMillis: number): StateEntry[] {
  const message = header(value, "state", ["entries"]);
  const entries = message["entries"];
  check(Array.isArray(entries) && entries.length <= MAX_STATE_ENTRIES, "state entries");
  return entries.filter((entry): entry is StateEntry => {
    try {
      const { kind, id, value: content, at, by } = exact(entry, ["kind", "id", "value", "at", "by"], "state entry");
      return typeof kind === "string" && typeof id === "string" && whole(at, YEAR_2020, nowMillis + DAY) && matches(by, DEVICE) && validValue(kind, id, content);
    } catch { return false; }
  });
}

/** The later change wins; of two at the same moment, the one from the greater device id. */
export function isNewer(a: Pick<StateEntry, "at" | "by">, b: Pick<StateEntry, "at" | "by"> | undefined): boolean {
  return !b || a.at > b.at || (a.at === b.at && a.by > b.by);
}

/** A picture is known by its address in the text; the address itself can be longer than the whole message. */
export async function pictureKey(address: string): Promise<string> {
  return (await sha256HexBytes(new TextEncoder().encode(address))).slice(0, 32);
}

/** Addresses of the pictures in the finished text, in reading order, each once. */
export function pictureAddresses(markdown: string): string[] {
  const found = new Set<string>();
  const outsideCode = markdown.replace(/^(`{3,})[^\n]*\n[\s\S]*?^\1`*$/gm, "");
  for (const match of outsideCode.matchAll(/!\[(?:\\.|[^\]\\])*\]\((?:<([^>\n]+)>|([^\s()<>]+))\)/g)) found.add((match[1] ?? match[2])!);
  return [...found].filter(address => /^https?:\/\//i.test(address)).slice(0, MAX_PICTURES);
}

export interface Picture { src: string; mime: PictureItem["mime"]; width: number; height: number; data: Uint8Array }

/** All pictures of an article as one encrypted piece, cut to a size every relay takes. */
export async function packPictures(pictures: Picture[]) {
  const total = pictures.reduce((sum, picture) => sum + picture.data.length, 0);
  check(pictures.length >= 1 && pictures.length <= MAX_PICTURES && total <= MAX_PACK_BYTES, "picture pack");
  const pack = new Uint8Array(total);
  let offset = 0;
  const items = pictures.map(({ data, ...about }): PictureItem => {
    pack.set(data, offset);
    const item = { ...about, offset, bytes: data.length };
    offset += data.length;
    return item;
  });
  const { ciphertext, descriptor } = await encryptBlossomBlob(pack, PICTURES_MIME);
  return { ciphertext, blob: descriptor, items };
}

export function sliceOf(ciphertext: Uint8Array, index: number): Uint8Array {
  return ciphertext.subarray(index * SLICE_BYTES, (index + 1) * SLICE_BYTES);
}
