// What Chrome knows about the phone's library, and pictures on their way there. Separate from the
// outbox: losing any of this costs a picture or a hint, never an article.
import { isNewer, type StateEntry } from "../protocol/reader3.js";
import type { EncryptedBlobDescriptor } from "../nostr/blossom.js";
import type { PictureItem } from "../protocol/reader3.js";

export interface PictureJob {
  documentId: string;
  packId: string;
  authorSeckey: string;
  state: "preparing" | "ready";
  addresses: string[];
  tabId?: number;
  createdAt: number;
  expiresAt: number;
  attempts: number;
  nextAttemptAt: number;
  /** Slices each relay has confirmed. */
  accepted: Record<string, number[]>;
  ciphertext?: Uint8Array;
  blob?: EncryptedBlobDescriptor;
  items?: PictureItem[];
}

type Row = StateEntry & { key: string; page?: string };

function open(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open("reader-companion", 1);
    request.onupgradeneeded = () => {
      request.result.createObjectStore("pictures", { keyPath: "documentId" });
      request.result.createObjectStore("library", { keyPath: "key" }).createIndex("page", "page");
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function run<T>(stores: string | string[], mode: IDBTransactionMode, work: (tx: IDBTransaction, done: (value: T) => void) => void): Promise<T> {
  const db = await open();
  try {
    return await new Promise<T>((resolve, reject) => {
      const tx = db.transaction(stores, mode);
      let result: T;
      tx.oncomplete = () => resolve(result);
      tx.onerror = tx.onabort = () => reject(tx.error);
      work(tx, value => { result = value; });
    });
  } finally { db.close(); }
}

export const pictureJobs = (): Promise<PictureJob[]> => run("pictures", "readonly", (tx, done) => {
  const request = tx.objectStore("pictures").getAll();
  request.onsuccess = () => done(request.result);
});

export const pictureJob = (documentId: string): Promise<PictureJob | undefined> => run("pictures", "readonly", (tx, done) => {
  const request = tx.objectStore("pictures").get(documentId);
  request.onsuccess = () => done(request.result);
});

/** False when this article's pictures are already on their way. */
export const addPictureJob = (job: PictureJob): Promise<boolean> => run("pictures", "readwrite", (tx, done) => {
  const store = tx.objectStore("pictures");
  const existing = store.getKey(job.documentId);
  existing.onsuccess = () => { done(existing.result === undefined); if (existing.result === undefined) store.add(job); };
});

/** Changes a job that still exists; one that was dropped meanwhile stays dropped. */
export const changePictureJob = (documentId: string, change: Partial<PictureJob>): Promise<PictureJob | undefined> =>
  run("pictures", "readwrite", (tx, done) => {
    const store = tx.objectStore("pictures");
    const existing = store.get(documentId);
    existing.onsuccess = () => {
      if (!existing.result) return;
      const next = { ...existing.result, ...change };
      store.put(next);
      done(next);
    };
  });

export const dropPictureJob = (documentId: string): Promise<void> => run("pictures", "readwrite", tx => { tx.objectStore("pictures").delete(documentId); });

/** The page without what only tells the site where a reader came from. */
export function pageAddress(address: string): string | undefined {
  try {
    const url = new URL(address);
    if (url.protocol !== "https:" && url.protocol !== "http:") return undefined;
    url.hash = "";
    url.protocol = "https:";
    for (const name of [...url.searchParams.keys()]) if (/^(?:utm_\w+|fbclid|gclid|mc_cid|mc_eid|igshid|ref_src)$/i.test(name)) url.searchParams.delete(name);
    return url.href;
  } catch { return undefined; }
}

export const applyState = (entries: StateEntry[]): Promise<void> => run("library", "readwrite", tx => {
  const store = tx.objectStore("library");
  for (const { kind, id, value, at, by } of entries) {
    const row: Row = { key: `${kind}/${id}`, kind, id, value, at, by };
    const url = kind === "article" ? (value as { url?: string | null }).url : undefined;
    if (url) row.page = pageAddress(url);
    const old = store.get(row.key);
    old.onsuccess = () => { if (isNewer(row, old.result)) store.put(row); };
  }
});

export const forgetLibrary = (): Promise<void> => run(["library", "pictures"], "readwrite", tx => {
  tx.objectStore("library").clear();
  tx.objectStore("pictures").clear();
});

export interface KnownArticle { documentId: string; place?: string; share?: number; marks?: number }

/** What the phone said about an article: the one with this text, or the last one saved from this page. */
export async function knownArticle(documentId: string | undefined, address: string | undefined): Promise<KnownArticle | undefined> {
  const page = address ? pageAddress(address) : undefined;
  const found = await run<KnownArticle | undefined>("library", "readonly", (tx, done) => {
    const store = tx.objectStore("library");
    const describe = (id: string) => {
      const found: KnownArticle = { documentId: id };
      const ask = (kind: string, put: (value: any) => void) => {
        const request = store.get(`${kind}/${id}`);
        request.onsuccess = () => { if (request.result) put(request.result.value); };
      };
      ask("place", value => { found.place = value; });
      ask("progress", value => { found.share = value.share; });
      ask("marks", value => { found.marks = value; });
      done(found);
    };
    const byPage = () => {
      if (!page) return;
      const rows = store.index("page").getAll(page);
      rows.onsuccess = () => {
        const last = (rows.result as Row[]).sort((a, b) => b.at - a.at)[0];
        if (last) describe(last.id);
      };
    };
    if (!documentId) { byPage(); return; }
    const exact = store.getKey(`article/${documentId}`);
    exact.onsuccess = () => { if (exact.result === undefined) byPage(); else describe(documentId); };
  });
  // Deleted on the phone: as if it had never been there.
  return found?.place === "deleted" ? undefined : found;
}

const PLACES: Record<string, string> = { inbox: "Inbox", priority: "Priority", later: "Later", archived: "Archive" };

export function describeKnown(known: KnownArticle): string {
  const share = Math.round((known.share ?? 0) / 10);
  const parts = [
    known.place && PLACES[known.place] ? `in ${PLACES[known.place]}` : "",
    share >= 99 ? "read to the end" : share > 0 ? `${share} % read` : "",
    known.marks ? `${known.marks} highlight${known.marks === 1 ? "" : "s"}` : "",
  ].filter(Boolean);
  return `Already in Reader${parts.length ? `: ${parts.join(", ")}` : ""}`;
}
