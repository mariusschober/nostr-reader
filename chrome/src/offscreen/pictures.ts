import { changePictureJob, dropPictureJob } from "../background/companion.js";
import { MAX_PACK_BYTES, packPictures, pictureKey, type Picture } from "../protocol/reader3.js";
import { compress, MAX_SOURCE_BYTES } from "./compress.js";

const PARALLEL = 3;

/** From here first. The page may read its own pictures even when a server allows no one else to. */
async function load(address: string, tabId: number | undefined): Promise<Blob | undefined> {
  try {
    // A copy cached for the page lacks the header that lets anyone else read it.
    const response = await fetch(address, { credentials: "omit", cache: "reload", signal: AbortSignal.timeout(20_000) });
    if (response.ok && Number(response.headers.get("content-length") ?? 0) <= MAX_SOURCE_BYTES) return await response.blob();
  } catch { /* the page next */ }
  if (tabId === undefined) return undefined;
  const answer = await chrome.runtime.sendMessage({ kind: "reader-page-picture", tabId, address }).catch(() => undefined);
  if (typeof answer?.data !== "string") return undefined;
  return new Blob([Uint8Array.from(atob(answer.data), char => char.charCodeAt(0))], { type: String(answer.type ?? "") });
}

async function prepare(documentId: string, addresses: string[], tabId: number | undefined, avif: boolean): Promise<void> {
  const found: (Picture | undefined)[] = [];
  // Few pictures may be finer, many must be smaller, so that the pack stays below its limit.
  const budget = Math.min(24_000, Math.floor(MAX_PACK_BYTES / addresses.length));
  const queue = addresses.map((address, index) => ({ address, index }));
  await Promise.all(Array.from({ length: PARALLEL }, async () => {
    for (let next = queue.shift(); next; next = queue.shift()) {
      const { address, index } = next;
      try {
        const source = await load(address, tabId);
        const small = source && await compress(source, budget, avif);
        if (small) found[index] = { ...small, src: await pictureKey(address) };
      } catch { /* The text says what was there. */ }
    }
  }));
  const pictures: Picture[] = [];
  let size = 0;
  for (const picture of found) if (picture && size + picture.data.length <= MAX_PACK_BYTES) { pictures.push(picture); size += picture.data.length; }
  if (!pictures.length) { await dropPictureJob(documentId); return; }
  await changePictureJob(documentId, { state: "ready", ...await packPictures(pictures) });
}

let work = Promise.resolve();
chrome.runtime.onMessage.addListener((message, sender, respond) => {
  if (message?.kind !== "reader-prepare-pictures" || sender.id !== chrome.runtime.id || sender.tab) return false;
  respond({ ok: true });
  work = work.then(() => prepare(message.documentId, message.addresses, message.tabId, message.avif))
    .catch(() => dropPictureJob(message.documentId))
    .finally(() => chrome.runtime.sendMessage({ kind: "reader-pictures-ready" }).catch(() => undefined)) as Promise<void>;
  return false;
});
