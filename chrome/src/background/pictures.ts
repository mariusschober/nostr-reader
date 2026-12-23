// Pictures travel after their article, through the same relays. Preparing them needs a canvas, so it
// happens in an offscreen document; sending them survives a restart of the worker like articles do.
import { finalizeEvent, getPublicKey } from "nostr-tools/pure";
import { SimplePool } from "nostr-tools/pool";
import { publishPerRelay, randomHex, randomSeckey } from "../nostr/transport.js";
import { decodeStoredSecret } from "../protocol/device-binding.js";
import { PICTURE_KIND, pictureAddresses, READER_3, sliceOf, SLICE_BYTES, type PicturesMessage } from "../protocol/reader3.js";
import { addPictureJob, changePictureJob, dropPictureJob, pictureJob, pictureJobs, type PictureJob } from "./companion.js";

const PAGE = "src/offscreen/pictures.html";
const LIFETIME = 7 * 86400;
/** Preparing stops with the browser and cannot be resumed: the page is gone. */
const PREPARING_SECS = 600;
const MAX_ATTEMPTS = 12;
/** One relay is enough to read from; the second is for the day the first is down. */
const COPIES = 2;

const nowSecs = () => Math.floor(Date.now() / 1000);

async function openWorkshop(): Promise<void> {
  if (await workshopOpen()) return;
  try {
    await chrome.offscreen.createDocument({ url: PAGE, reasons: ["BLOBS" as chrome.offscreen.Reason], justification: "Make the pictures of a saved article small before they are sent to your phone." });
  } catch (error) { if (!await workshopOpen()) throw error; }
}

async function workshopOpen(): Promise<boolean> {
  return (await chrome.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT" as chrome.runtime.ContextType] })).length > 0;
}

/** Starts work on the pictures of a saved article. Never delays or fails the article. */
export async function preparePictures(documentId: string, markdown: string, tabId: number | undefined, avif: boolean): Promise<void> {
  const addresses = pictureAddresses(markdown);
  if (!addresses.length || typeof chrome.offscreen === "undefined") return;
  const now = nowSecs();
  const added = await addPictureJob({
    documentId, packId: randomHex(16), authorSeckey: [...randomSeckey()].map(byte => byte.toString(16).padStart(2, "0")).join(""),
    state: "preparing", addresses, tabId, createdAt: now, expiresAt: now + LIFETIME, attempts: 0, nextAttemptAt: now, accepted: {},
  });
  if (!added) return;
  try {
    await openWorkshop();
    await chrome.runtime.sendMessage({ kind: "reader-prepare-pictures", documentId, addresses, tabId, avif });
  } catch (error) { await dropPictureJob(documentId); throw error; }
}

export async function workshopBusy(): Promise<boolean> {
  return (await pictureJobs()).some(job => job.state === "preparing" && job.createdAt > nowSecs() - PREPARING_SECS);
}

export async function closeWorkshopWhenIdle(): Promise<void> {
  if (await workshopBusy()) return;
  if (typeof chrome.offscreen !== "undefined" && await workshopOpen()) await chrome.offscreen.closeDocument();
}

/** When pictures are next due, in milliseconds. */
export async function picturesDueAt(): Promise<number | undefined> {
  const times = (await pictureJobs()).map(job => job.state === "ready" ? job.nextAttemptAt : job.createdAt + PREPARING_SECS);
  return times.length ? Math.min(...times) * 1000 : undefined;
}

function sliceEvent(job: PictureJob, index: number, seckey: Uint8Array) {
  let binary = "";
  for (const byte of sliceOf(job.ciphertext!, index)) binary += String.fromCharCode(byte);
  // The same id at every attempt, so that a relay never keeps two copies.
  return finalizeEvent({
    kind: PICTURE_KIND, created_at: job.createdAt, content: btoa(binary),
    tags: [["d", `${job.packId}:${index}`], ["expiration", String(job.expiresAt)]],
  }, seckey);
}

async function sendSlices(job: PictureJob, relay: string, authSeckey: Uint8Array): Promise<boolean> {
  const count = Math.ceil(job.ciphertext!.length / SLICE_BYTES);
  const done = new Set(job.accepted[relay] ?? []);
  const seckey = decodeStoredSecret(job.authorSeckey).seckey;
  const waiting = Array.from({ length: count }, (_, index) => index).filter(index => !done.has(index));
  const pool = new SimplePool();
  let refused = false;
  try {
    await Promise.all(Array.from({ length: Math.min(3, waiting.length) }, async () => {
      while (!refused) {
        const index = waiting.shift();
        if (index === undefined) return;
        const [result] = await publishPerRelay(pool, [relay], sliceEvent(job, index, seckey) as never, authSeckey);
        if (result?.ok) done.add(index); else refused = true;
      }
    }));
  } finally { pool.close([relay]); }
  job.accepted[relay] = [...done].sort((a, b) => a - b);
  await changePictureJob(job.documentId, { accepted: job.accepted });
  return done.size === count;
}

export interface PictureChannel {
  relays: string[];
  seckey: Uint8Array;
  /** Tell the phone; true once enough relays hold the message. */
  announce(message: PicturesMessage): Promise<boolean>;
}

let sending: Promise<void> = Promise.resolve();
let passes = 0;
export const sendingPictures = (): boolean => passes > 0;

/**
 * One pass after the other: what a caller has just learned must count, also when a pass is under way.
 * [answered]: the phone has just said what it understands, so pictures that waited for that go now.
 */
export function sendDuePictures(channel: () => Promise<PictureChannel | undefined>, answered = false): Promise<void> {
  passes += 1;
  const pass = sending.then(async () => {
    for (const { documentId } of await pictureJobs()) {
      const job = await pictureJob(documentId);
      if (!job) continue;
      const now = nowSecs();
      if (job.expiresAt <= now || (job.state === "preparing" && job.createdAt + PREPARING_SECS <= now)) { await dropPictureJob(documentId); continue; }
      if (job.state !== "ready" || (job.nextAttemptAt > now && !(answered && job.attempts === 0))) continue;
      const open = await channel();
      if (!open) {
        // Not connected, or the phone has not said yet that it understands pictures.
        await changePictureJob(documentId, { nextAttemptAt: now + 900 });
        continue;
      }
      job.attempts += 1;
      await changePictureJob(documentId, { attempts: job.attempts, nextAttemptAt: now + Math.min(6 * 3600, 60 * 2 ** job.attempts) });
      const complete: string[] = [];
      // Relays that already have a part come first.
      const order = [...open.relays].sort((a, b) => (job.accepted[b]?.length ?? 0) - (job.accepted[a]?.length ?? 0));
      for (const relay of order) {
        if (complete.length >= COPIES) break;
        if (await sendSlices(job, relay, open.seckey)) complete.push(relay);
      }
      const { url: _url, ...blob } = job.blob!;
      const told = complete.length > 0 && await open.announce({
        protocol: READER_3, type: "pictures", documentId, packId: job.packId, author: getPublicKey(decodeStoredSecret(job.authorSeckey).seckey),
        relays: complete, slices: Math.ceil(blob.ciphertextBytes / SLICE_BYTES), blob, items: job.items!,
        createdAt: job.createdAt, expiresAt: job.expiresAt,
      });
      if (told || job.attempts >= MAX_ATTEMPTS) await dropPictureJob(documentId);
    }
  }).finally(() => { passes -= 1; });
  sending = pass.catch(() => undefined);
  return pass;
}
