import { beforeEach, describe, expect, it, vi } from "vitest";
import { IDBFactory, IDBObjectStore } from "fake-indexeddb";

// Execute the production worker with browser-owned persistence preserved between
// worker instances. No transport is mocked: unpaired captures must never send.
let storage: Record<string, any>;
let alarms: Map<string, any>;
let listeners: Record<string, Function>;
const sender = { id: "reader-test", url: "https://example.org/fixture", tab: { id: 1 } };
const doc = { title: "Synthetic capture", markdown: "Constellation\n", sourceType: "selection" };
const captureId = "a".repeat(32);

async function boot() {
  vi.resetModules();
  listeners = {};
  const event = (name: string) => ({ addListener: (callback: Function) => { listeners[name] = callback; } });
  vi.stubGlobal("chrome", {
    runtime: { id: sender.id, getManifest: () => ({ version: "0.9.1" }), getURL: (path: string) => `chrome-extension://${sender.id}/${path}`,
      onMessage: event("message"), onInstalled: event("install"), onStartup: event("startup") },
    storage: { local: {
      get: async (keys: string | string[]) => Object.fromEntries((Array.isArray(keys) ? keys : [keys]).map(key => [key, structuredClone(storage[key])])),
      set: async (values: object) => { Object.assign(storage, structuredClone(values)); },
      remove: async (keys: string[]) => { keys.forEach(key => delete storage[key]); },
      setAccessLevel: vi.fn(async () => {}),
    } },
    alarms: { get: async (name: string) => alarms.get(name), create: async (name: string, value: any) => { alarms.set(name, { name, scheduledTime: value.when }); },
      clear: async (name: string) => alarms.delete(name), onAlarm: event("alarm") },
    action: { onClicked: event("action"), setBadgeText: vi.fn(async () => {}), setTitle: vi.fn(async () => {}) },
    tabs: { sendMessage: vi.fn(async () => ({ ok: true })) },
    permissions: { getAll: vi.fn(async () => ({ origins: [] })), onAdded: event("permission-added"), onRemoved: event("permission-removed") },
    scripting: { getRegisteredContentScripts: vi.fn(async () => []), registerContentScripts: vi.fn(async () => {}), updateContentScripts: vi.fn(async () => {}), unregisterContentScripts: vi.fn(async () => {}), executeScript: vi.fn(async () => [{ frameId: 0, documentId: "document-1" }]) },
    commands: { onCommand: event("command") },
    contextMenus: { onClicked: event("menu"), create: vi.fn() },
  });
  return import("../src/background/service-worker.js");
}
async function records(name: string): Promise<any[]> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open("reader-outbox");
    open.onsuccess = () => {
      const db = open.result;
      const request = db.transaction(name).objectStore(name).getAll();
      request.onsuccess = () => { resolve(request.result); db.close(); };
      request.onerror = () => reject(request.error);
    };
    open.onerror = () => reject(open.error);
  });
}
async function message(value: object, from = sender): Promise<any> {
  return new Promise(resolve => listeners.message(value, from, resolve));
}

beforeEach(() => {
  vi.restoreAllMocks();
  vi.stubGlobal("indexedDB", new IDBFactory());
  storage = {}; alarms = new Map();
});

describe("production worker persistence and request boundaries", () => {
  it("commits unpaired capture and outbox before returning saved; schedules no pairing poll", async () => {
    await boot();
    const reply = await message({ kind: "reader-capture", doc, captureId });
    expect(reply).toMatchObject({ ok: true, queued: true });
    expect(await records("captureIds")).toMatchObject([{ captureId, transferId: reply.transferId }]);
    expect(await records("items")).toMatchObject([{ transferId: reply.transferId, attemptCount: 0 }]);
    expect(alarms.has("reader-pairing-recovery")).toBe(false);
  });
  it("saves an article with a very long title and link, and keeps what is known about it when it is sent again", async () => {
    const worker = await boot();
    const { transferId } = await worker.queueCapture({
      title: "A very long headline ".repeat(60), markdown: "Constellation\n", sourceType: "web",
      sourceUrl: `https://example.org/article?session=${"x".repeat(2500)}`,
      siteName: "The Example", author: "Ada Lovelace", publishedAt: 1_790_000_000, language: "en",
    }, captureId);
    const [first] = await records("items");
    expect(first.title.length).toBeLessThanOrEqual(500);
    expect(first.manifest).toMatchObject({ title: first.title, sourceName: "The Example", author: "Ada Lovelace", publishedAt: 1_790_000_000, language: "en" });
    expect(first.manifest).not.toHaveProperty("sourceUrl");
    const trusted = { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` };
    expect(await message({ kind: "reader-transfer-action", action: "resend", transferId }, trusted)).toMatchObject({ ok: true });
    const [second] = await records("items");
    expect(second.transferId).not.toBe(transferId);
    expect(second.manifest).toMatchObject({ title: first.title, sourceName: "The Example", author: "Ada Lovelace", publishedAt: 1_790_000_000, language: "en" });
  });
  it("migrates a pending v3 article intact and keeps status and duplicate checks off the payload store", async () => {
    const earlier = await boot();
    const { transferId } = await earlier.queueCapture(doc, captureId);
    const [item] = await records("items");
    const [chunks] = await records("payloads");
    const [capture] = await records("captureIds");
    const old = new IDBFactory();
    await new Promise<void>((resolve, reject) => {
      const open = old.open("reader-outbox", 3);
      open.onupgradeneeded = () => {
        open.result.createObjectStore("items", { keyPath: "transferId" }).add({ ...item, chunks });
        open.result.createObjectStore("captures", { keyPath: "captureId" });
        open.result.createObjectStore("captureIds", { keyPath: "captureId" }).add(capture);
      };
      open.onerror = () => reject(open.error);
      open.onsuccess = () => { open.result.close(); resolve(); };
    });
    vi.stubGlobal("indexedDB", old);
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    expect(await records("items")).toEqual([item]);
    expect(await records("payloads")).toEqual([chunks]);
    const trusted = { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` };
    const reads: string[] = [];
    const get = IDBObjectStore.prototype.get;
    vi.spyOn(IDBObjectStore.prototype, "get").mockImplementation(function (this: IDBObjectStore, key: IDBValidKey | IDBKeyRange) {
      reads.push(this.name);
      return get.call(this, key);
    });
    expect((await message({ kind: "reader-status" }, trusted)).ok).toBe(true);
    expect((await worker.queueCapture(doc, captureId)).transferId).toBe(transferId);
    expect(reads).not.toContain("payloads");
    expect(await message({ kind: "reader-transfer-action", action: "export", transferId }, trusted)).toMatchObject({ ok: true, markdown: doc.markdown });
    expect(reads.filter(name => name === "payloads")).toHaveLength(1);
    await message({ kind: "reader-transfer-action", action: "discard", transferId }, trusted);
    expect(await records("payloads")).toHaveLength(0);
  });

  it("rolls back metadata and dedupe together when the payload write fails", async () => {
    const worker = await boot();
    const add = IDBObjectStore.prototype.add;
    const fault = vi.spyOn(IDBObjectStore.prototype, "add").mockImplementation(function (this: IDBObjectStore, ...args: Parameters<typeof add>) {
      if (this.name === "payloads") throw new DOMException("Storage full", "QuotaExceededError");
      return add.apply(this, args);
    });
    await expect(worker.queueCapture(doc, captureId)).rejects.toThrow();
    expect(await records("items")).toHaveLength(0);
    expect(await records("captureIds")).toHaveLength(0);
    fault.mockRestore();
    expect((await worker.queueCapture(doc, captureId)).queued).toBe(true);
    expect(await records("payloads")).toHaveLength(1);
  });

  it("removes source URLs from older receipts and drops expired ones on startup", async () => {
    const now = Math.floor(Date.now() / 1000);
    storage.recentDeliveryReceipts = [
      { transferId: "a".repeat(32), deliveredAt: now, title: "Local title", sourceUrl: "https://example.org/private" },
      { transferId: "b".repeat(32), deliveredAt: now - 8 * 86400 },
    ];
    await boot();
    await vi.waitFor(() => expect(storage.recentDeliveryReceipts).toEqual([{ transferId: "a".repeat(32), deliveredAt: now, title: "Local title" }]));
  });

  it("migrates legacy plaintext without loss; ACK cleanup and discard leave the separate library accessible", async () => {
    await new Promise<void>((resolve, reject) => {
      const request = indexedDB.open("reader-outbox", 2);
      request.onupgradeneeded = () => {
        request.result.createObjectStore("items", { keyPath: "transferId" });
        request.result.createObjectStore("captures", { keyPath: "captureId" });
      };
      request.onsuccess = () => {
        const db = request.result;
        const tx = db.transaction("captures", "readwrite");
        tx.objectStore("captures").put({ captureId, transferId: "c".repeat(32), ...doc, createdAt: 1 });
        tx.oncomplete = () => { db.close(); resolve(); };
        tx.onerror = () => reject(tx.error);
      };
    });
    const worker = await boot();
    // Legacy row migrates to a retained tombstone; re-queue returns the same
    // transfer truthfully settled (no transport payload to send).
    const settled = await worker.queueCapture(doc, captureId);
    expect(settled.transferId).toBe("c".repeat(32));
    expect(settled.settled).toBe("retained");
    expect(settled.queued).toBe(false);
    expect(await records("captures")).toMatchObject([{ markdown: doc.markdown }]);
    expect(await records("captureIds")).toEqual([{ captureId, transferId: "c".repeat(32), createdAt: 1, status: "retained" }]);
    const trusted = { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` };
    expect(await message({ kind: "reader-retained-action", action: "export", captureId }, trusted)).toMatchObject({ ok: true, markdown: doc.markdown });
    const fresh = await worker.queueCapture(doc, "b".repeat(32));
    expect(await message({ kind: "reader-transfer-action", action: "discard", transferId: fresh.transferId }, trusted)).toMatchObject({ ok: true });
    expect(await records("items")).toHaveLength(0);
    expect(await records("captures")).toHaveLength(1);
    // Discard tombstones the fresh ID as discarded instead of deleting it.
    expect(await records("captureIds")).toMatchObject(expect.arrayContaining([
      expect.objectContaining({ captureId: "b".repeat(32), status: "discarded" }),
    ]));
    const rediscarded = await worker.queueCapture(doc, "b".repeat(32));
    expect(rediscarded.transferId).toBe(fresh.transferId);
    expect(rediscarded.settled).toBe("discarded");
    expect(await records("items")).toHaveLength(0);
    expect(await message({ kind: "reader-retained-action", action: "delete", captureId }, trusted)).toMatchObject({ ok: true });
    expect(await records("captures")).toHaveLength(0);
    const resumed = await boot();
    expect(await resumed.queueCapture(doc, captureId)).toEqual({
      transferId: "c".repeat(32), queued: false, settled: "discarded",
    });
    storage.recentDeliveryReceipts = [{ transferId: "c".repeat(32), deliveredAt: Math.floor(Date.now() / 1000) }];
    expect((await resumed.queueCapture(doc, captureId)).settled).toBe("delivered");
    expect(await records("items")).toHaveLength(0);
  });
  it("migration skips malformed legacy rows without aborting the upgrade", async () => {
    await new Promise<void>((resolve, reject) => {
      const request = indexedDB.open("reader-outbox", 2);
      request.onupgradeneeded = () => {
        request.result.createObjectStore("items", { keyPath: "transferId" });
        request.result.createObjectStore("captures", { keyPath: "captureId" });
      };
      request.onsuccess = () => {
        const db = request.result;
        const tx = db.transaction("captures", "readwrite");
        tx.objectStore("captures").put({ captureId: "not-a-valid-id", transferId: "also-bad", ...doc, createdAt: 1 });
        tx.objectStore("captures").put({ captureId, transferId: "c".repeat(32), ...doc, createdAt: 2 });
        tx.oncomplete = () => { db.close(); resolve(); };
        tx.onerror = () => reject(tx.error);
      };
    });
    await boot();
    // One valid tombstone migrates; the malformed library row stays for
    // Settings export/delete but does not brick the outbox.
    expect(await records("captureIds")).toEqual([{ captureId, transferId: "c".repeat(32), createdAt: 2, status: "retained" }]);
    expect(await records("captures")).toHaveLength(2);
  });
  it("a lost response followed by worker replacement and message retry creates one transfer", async () => {
    let worker = await boot();
    await worker.queueCapture(doc, captureId); // caller loses the result
    const before = await records("items");
    worker = await boot(); // JS owners disappear, browser persistence stays
    const recovered = await worker.queueCapture(doc, captureId);
    expect(recovered.transferId).toBe(before[0].transferId);
    expect(await records("items")).toHaveLength(1);
    expect(await records("captureIds")).toHaveLength(1);
  });
  it("concurrent repeated messages share one durable result; later deliberate capture stays possible", async () => {
    const worker = await boot();
    const results = await Promise.all(Array.from({ length: 10 }, () => worker.queueCapture(doc, captureId)));
    expect(new Set(results.map(item => item.transferId)).size).toBe(1);
    await worker.queueCapture(doc, "b".repeat(32));
    expect(await records("items")).toHaveLength(2);
    expect(await records("captureIds")).toHaveLength(2);
  });
  it("quota failure during capture commit cannot return saved or strand a send intent", async () => {
    await boot();
    const failQuota = () => { throw new DOMException("Storage full", "QuotaExceededError"); };
    const putSpy = vi.spyOn(IDBObjectStore.prototype, "put").mockImplementation(function(this: IDBObjectStore, ...args: Parameters<typeof IDBObjectStore.prototype.put>) {
      if (this.name === "captureIds" || this.name === "items") failQuota();
      return (IDBObjectStore.prototype.put as unknown as (...a: unknown[]) => never).apply(this, args as unknown as []);
    });
    const addSpy = vi.spyOn(IDBObjectStore.prototype, "add").mockImplementation(function(this: IDBObjectStore, ...args: Parameters<typeof IDBObjectStore.prototype.add>) {
      if (this.name === "captureIds" || this.name === "items") failQuota();
      return (IDBObjectStore.prototype.add as unknown as (...a: unknown[]) => never).apply(this, args as unknown as []);
    });
    try {
      expect(await message({ kind: "reader-capture", doc, captureId })).toMatchObject({ ok: false });
      expect(await records("items")).toHaveLength(0);
      expect(await records("captureIds")).toHaveLength(0);
    } finally { putSpy.mockRestore(); addSpy.mockRestore(); }
  });
  it("quota on the transport leg alone also rolls back the dedupe record", async () => {
    await boot();
    const originalAdd = IDBObjectStore.prototype.add;
    const spy = vi.spyOn(IDBObjectStore.prototype, "add").mockImplementation(function(this: IDBObjectStore, ...args: Parameters<typeof originalAdd>) {
      if (this.name === "items") throw new DOMException("Storage full", "QuotaExceededError");
      return originalAdd.apply(this, args);
    });
    try {
      expect(await message({ kind: "reader-capture", doc, captureId })).toMatchObject({ ok: false });
      expect(await records("items")).toHaveLength(0);
      expect(await records("captureIds")).toHaveLength(0);
    } finally { spy.mockRestore(); }
  });
  it("settled capture IDs report terminal status instead of fake queueing", async () => {
    const worker = await boot();
    const first = await worker.queueCapture(doc, captureId);
    expect(first.queued).toBe(true);
    const trusted = { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` };
    expect(await message({ kind: "reader-transfer-action", action: "discard", transferId: first.transferId }, trusted)).toMatchObject({ ok: true });
    const second = await worker.queueCapture(doc, captureId);
    expect(second.transferId).toBe(first.transferId);
    expect(second.queued).toBe(false);
    expect(second.settled).toBe("discarded");
    expect(await records("items")).toHaveLength(0);
  });
  it("capture IDs require strict hex or UUID; hashes bind canonical text", async () => {
    const worker = await boot();
    await expect(worker.queueCapture(doc, "-------------------------------x")).rejects.toThrow();
    await expect(worker.queueCapture(doc, "ZZ".repeat(16))).rejects.toThrow();
    const raw = { title: doc.title, markdown: "Trailing spaces   \n\n\n", sourceType: "selection" };
    const first = await worker.queueCapture(raw, "d".repeat(32));
    const items = await records("items");
    expect(items).toHaveLength(1);
    expect(items[0].transferId).toBe(first.transferId);
    // Canonicalization (trailing-space strip + single LF) determines the ID,
    // not the raw markdown bytes.
    expect(items[0].documentId).not.toBe("untrimmed");
    expect(items[0].documentId).toMatch(/^[0-9a-f]{64}$/);
  });
  it("web content cannot invoke privileged status or identity operations", async () => {
    await boot();
    for (const kind of ["reader-status", "reader-start-pairing", "reader-disconnect", "reader-retry", "reader-retained-action", "reader-transfer-action", "reader-discard-failed", "reader-check-acks", "reader-save-custom-relays"]) {
      const payload = kind === "reader-retained-action"
        ? { kind, action: "export", captureId }
        : kind === "reader-transfer-action"
          ? { kind, action: "discard", transferId: "a".repeat(32) }
          : { kind };
      expect(await message(payload)).toMatchObject({ ok: false, error: expect.stringContaining("Untrusted") });
    }
    expect(storage).toEqual({});
  });
  it("registered options page is trusted even when Chrome supplies its tab", async () => {
    await boot();
    const reply = await message({ kind: "reader-status" }, { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` });
    expect(reply).toMatchObject({ ok: true, paired: false, pending: 0 });
  });
  it("malformed capture cannot create durable content or an identity", async () => {
    await boot();
    for (const invalid of [{ ...doc, markdown: " " }, { ...doc, title: {} }, { ...doc, sourceUrl: 7 }]) {
      expect(await message({ kind: "reader-capture", doc: invalid, captureId })).toMatchObject({ ok: false });
    }
    expect(await records("items")).toHaveLength(0);
    expect(storage.deviceSeckey).toBeUndefined();
  });
});

describe("context-menu capture feedback", () => {
  it("installs feedback on a generic page before saving, without losing the selected scope", async () => {
    await boot();
    await listeners.menu({ menuItemId: "reader-send-selection", selectionText: "Constellation", pageUrl: "https://example.org/article", frameId: 0 }, { id: 7 });
    expect(chrome.scripting.executeScript).toHaveBeenCalledWith({ target: { tabId: 7, frameIds: [0] }, files: ["content.js"] });
    const messages = vi.mocked(chrome.tabs.sendMessage).mock.calls;
    // The selection is read before Reader's notice can enter the live range.
    expect(messages[0]).toEqual([7, { kind: "reader-read-selection" }, { documentId: "document-1" }]);
    expect(messages[1]).toEqual([7, expect.objectContaining({ kind: "reader-feedback-begin" }), { documentId: "document-1" }]);
    expect(messages[2]).toEqual([7, expect.objectContaining({ kind: "reader-capture-feedback", state: "unpaired" }), { documentId: "document-1" }]);
    expect(await records("captureIds")).toHaveLength(1);
    expect(await records("captures")).toHaveLength(0);
  });
  it("saves the page's own paragraphs and title, but only when they are the clicked text", async () => {
    await boot();
    const answer = { ok: true, text: "First line.\n\nSecond line.", markdown: "First *line*.\n\nSecond line.\n" };
    vi.mocked(chrome.tabs.sendMessage).mockImplementation(async (_tab: number, message: any) => message.kind === "reader-read-selection" ? answer : { ok: true });
    // Chrome's menu copy has the line breaks flattened to spaces.
    await listeners.menu({ menuItemId: "reader-send-selection", selectionText: "First line. Second line.", pageUrl: "https://example.org/article", frameId: 0 }, { id: 7, title: "The Harbour Clock" });
    await listeners.menu({ menuItemId: "reader-send-selection", selectionText: "Something else", pageUrl: "https://example.org/article", frameId: 0 }, { id: 7, title: "The Harbour Clock" });
    const items = (await records("items")).sort((a, b) => a.manifest.uncompressedBytes - b.manifest.uncompressedBytes);
    expect(items.map(item => item.title)).toEqual(["The Harbour Clock", "The Harbour Clock"]);
    expect(items[0].manifest.uncompressedBytes).toBe("Something else\n".length);
    expect(items[1].manifest.uncompressedBytes).toBe("First *line*.\n\nSecond line.\n".length);
  });
  it("toolbar capture addresses the page itself, never an embedded frame", async () => {
    await boot();
    await listeners.action({ id: 7 });
    expect(chrome.tabs.sendMessage).toHaveBeenCalledWith(7, { kind: "reader-capture-now" }, { frameId: 0 });
  });
  it("blocked page injection does not discard selected text or prevent badge feedback", async () => {
    await boot();
    vi.mocked(chrome.scripting.executeScript).mockRejectedValue(new Error("Restricted page"));
    await listeners.menu({ menuItemId: "reader-send-selection", selectionText: "Constellation", pageUrl: "https://example.org/article" }, { id: 7 });
    expect(await records("captureIds")).toHaveLength(1);
    expect(chrome.action.setTitle).toHaveBeenCalledWith({ tabId: 7, title: "Saved — connect your phone" });
  });
  it("receipt status never exposes capture text and never guesses delivered for an unknown ID", async () => {
    await boot();
    expect(await message({ kind: "reader-delivery-receipt", transferId: "f".repeat(32) })).toEqual({ ok: true, delivered: false });
    expect(await message({ kind: "reader-delivery-receipt", transferId: "not-an-id" })).toMatchObject({ ok: false });
  });
});

// Transport boundary can delay/lose a relay's response while production key,
// wrapping, ACK authentication, generation guards, scan and database paths run.
describe("production publication and ACK interleavings", () => {
  let published: number;
  let release: () => void;
  let incoming: any[];
  let sent: { relay: string; event: any }[];
  let networkFailure: boolean;
  let phoneKey: Uint8Array;
  let realTransport: typeof import("../src/nostr/transport.js");
  let devicePubkey: string;
  let phonePubkey: string;
  const trusted = { ...sender, url: `chrome-extension://${sender.id}/src/ui/options.html` };

  beforeEach(async () => {
    incoming = []; sent = []; published = 0; networkFailure = false;
    const gate = new Promise<void>(resolve => { release = resolve; });
    realTransport = await vi.importActual("../src/nostr/transport.js");
    vi.doMock("../src/nostr/transport.js", () => ({
      ...realTransport,
      queryRelayWithAuth: async () => { if (networkFailure) throw new Error("Synthetic disconnected relay"); return incoming; },
      publishPerRelay: async (_pool: any, relays: string[], event: any) => {
        published++; sent.push({ relay: relays[0]!, event });
        await gate;
        return relays.map(url => ({ url, ok: true, state: "OK_TRUE" }));
      },
    }));
    const { getPublicKey } = await import("nostr-tools/pure");
    const { DEFAULT_RELAYS } = await import("../src/protocol/relays.js");
    const { relaySetDigest } = await import("../src/protocol/pairing.js");
    const deviceKey = realTransport.randomSeckey(); phoneKey = realTransport.randomSeckey();
    devicePubkey = getPublicKey(deviceKey); phonePubkey = getPublicKey(phoneKey);
    Object.assign(storage, {
      deviceSeckey: Buffer.from(deviceKey).toString("hex"), channelDevicePubkey: devicePubkey,
      protocolVersion: 2, channelPubkey: phonePubkey, relays: DEFAULT_RELAYS,
      channelRelaySetDigest: await relaySetDigest(DEFAULT_RELAYS),
    });
  });

  async function signedAck(item: any, overrides: object = {}) {
    const now = Math.floor(Date.now() / 1000);
    const { wrap } = await realTransport.sealAndWrap({ senderSeckey: phoneKey, recipientPubkey: devicePubkey, expireSecs: 3600,
      payload: { protocol: "reader/2", type: "ack", transferId: item.transferId, documentId: item.documentId,
        manifestId: item.manifest.manifestId, contentHash: item.documentId, senderChannelPubkey: phonePubkey,
        recipientDevicePubkey: devicePubkey, status: "stored", receivedAt: now, expiresAt: now + 3600, ...overrides },
    });
    return wrap;
  }

  it("authenticated phone receipt settles while a redundant relay is slow; late publication cannot resurrect it", async () => {
    const worker = await boot();
    await message({ kind: "reader-capture", doc, captureId, feedbackRoute: { tabId: 999 } }, { ...sender, frameId: 2, documentId: "document-1" } as any);
    await vi.waitFor(() => expect(published).toBeGreaterThan(0));
    const [item] = await records("items");
    expect(item.feedbackRoute).toEqual({ captureId, tabId: 1, frameId: 2, documentId: "document-1" });
    await boot(); // Route survives a new worker; do not trust a page-supplied tab.
    incoming = [await signedAck(item)];
    expect(await message({ kind: "reader-check-acks" }, trusted)).toMatchObject({ ok: true });
    expect(await records("items")).toHaveLength(0);
    expect(storage.recentDeliveryReceipts).toMatchObject([{ transferId: item.transferId }]);
    expect(storage.recentDeliveryReceipts[0]).not.toHaveProperty("sourceUrl");
    expect(await records("payloads")).toHaveLength(0);
    expect(chrome.tabs.sendMessage).toHaveBeenCalledWith(1, expect.objectContaining({ kind: "reader-capture-feedback", captureId, state: "delivered" }), { documentId: "document-1" });
    expect(await message({ kind: "reader-delivery-receipt", transferId: item.transferId })).toEqual({ ok: true, delivered: true });
    release();
    await new Promise(resolve => setTimeout(resolve, 30));
    expect(await records("items")).toHaveLength(0);
    expect(await records("captureIds")).toHaveLength(1);
  });

  it("wrong manifest ACK never clears a capture despite valid phone signature", async () => {
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    await vi.waitFor(() => expect(published).toBeGreaterThan(0));
    const [item] = await records("items");
    incoming = [await signedAck(item, { manifestId: "f".repeat(64) })];
    await message({ kind: "reader-check-acks" }, trusted);
    expect(await records("items")).toHaveLength(1);
    expect(storage.recentDeliveryReceipts).toBeUndefined();
    release();
    await vi.waitFor(async () => expect((await records("items"))[0].status).toBe("awaiting_device"));
  });

  it("a receipt-before-cleanup crash stops late publication and cleans up on a new worker without the relay ACK", async () => {
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    await vi.waitFor(() => expect(published).toBeGreaterThan(0));
    const [item] = await records("items");
    incoming = [await signedAck(item)];
    const original = IDBObjectStore.prototype.delete;
    const failure = vi.spyOn(IDBObjectStore.prototype, "delete").mockImplementation(function(this: IDBObjectStore, key) {
      if (this.name === "items") throw new DOMException("Synthetic cleanup failure", "UnknownError");
      return original.call(this, key);
    });
    expect(await message({ kind: "reader-check-acks" }, trusted)).toMatchObject({ ok: false });
    expect(storage.recentDeliveryReceipts).toMatchObject([{ transferId: item.transferId }]);
    const sendsAtReceipt = published;
    release();
    await new Promise(resolve => setTimeout(resolve, 25));
    expect(published).toBe(sendsAtReceipt);
    failure.mockRestore(); incoming = []; // accepted ACKs have disappeared
    await boot();
    await vi.waitFor(async () => expect(await records("items")).toHaveLength(0));
    expect(await records("captureIds")).toHaveLength(1);
  });

  it("restores receipt polling after reload and after an all-relay read failure", async () => {
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    await vi.waitFor(() => expect(published).toBeGreaterThan(0));
    alarms.clear();
    await boot();
    await vi.waitFor(() => expect(alarms.has("reader-ack-check")).toBe(true));
    const earlierWake = alarms.get("reader-ack-check").scheduledTime;
    for (let i = 0; i < 3; i++) { await boot(); await message({ kind: "reader-status" }, trusted); }
    expect(alarms.get("reader-ack-check").scheduledTime).toBeLessThanOrEqual(earlierWake);
    networkFailure = true;
    alarms.delete("reader-ack-check");
    await expect(listeners.alarm({ name: "reader-ack-check" })).rejects.toThrow();
    expect(alarms.has("reader-ack-check")).toBe(true);
    release();
  });

  it("unavailable ACK queries report failure while publishing still makes progress", async () => {
    networkFailure = true;
    const worker = await boot();
    expect(await message({ kind: "reader-check-acks" }, trusted)).toMatchObject({ ok: false });
    expect(storage.readerLastReceive).toMatchObject({ successfulRelays: 0, failedRelays: storage.relays.length });
    await worker.queueCapture(doc, captureId);
    release();
    await vi.waitFor(async () => expect((await records("items"))[0].status).toBe("awaiting_device"));
    expect(await records("captureIds")).toHaveLength(1);
  });

  async function fromPhone(payload: object) {
    return (await realTransport.sealAndWrap({ senderSeckey: phoneKey, recipientPubkey: devicePubkey, expireSecs: 3600, payload: { protocol: "reader/3", ...payload } })).wrap;
  }

  it("says what the phone knows about a page that is saved again", async () => {
    release();
    await boot();
    const at = Date.now();
    const entry = (kind: string, value: unknown) => ({ kind, id: "d".repeat(64), value, at, by: "0123456789abcdef" });
    incoming = [
      await fromPhone({ type: "hello", device: "0123456789abcdef", name: "Phone", kind: "android", version: "0.9.1", can: ["state-1"], at }),
      await fromPhone({ type: "state", entries: [entry("article", { title: "Clock", url: "http://example.org/fixture?utm_source=x#top" }), entry("place", "later"),
        entry("progress", { share: 604, block: "b3", offset: 9 }), entry("marks", 2)] }),
      await fromPhone({ type: "state", entries: [{ ...entry("place", "inbox"), at: at - 5 }] }),
    ];
    await message({ kind: "reader-check-acks" }, trusted);
    expect(alarms.has("reader-ack-check")).toBe(true); // keeps listening although nothing waits
    const again = { title: "Clock", markdown: "Changed since\n", sourceUrl: "https://example.org/fixture" };
    expect(await message({ kind: "reader-capture", doc: again, captureId })).toMatchObject({ ok: true, known: "Already in Reader: in Later, 60 % read, 2 highlights" });
    expect(await message({ kind: "reader-capture", doc: { ...again, sourceUrl: "https://example.org/other" }, captureId: "b".repeat(32) })).not.toHaveProperty("known");
    await message({ kind: "reader-disconnect" }, trusted);
    expect(await message({ kind: "reader-capture", doc: again, captureId: "c".repeat(32) })).not.toHaveProperty("known");
  });

  it("sends pictures after the article, and only to a phone that said it can show them", async () => {
    release();
    await boot();
    const { changePictureJob, pictureJobs } = await import("../src/background/companion.js");
    const { packPictures, validatePictures } = await import("../src/protocol/reader3.js");
    const workshop: any[] = [];
    Object.assign(chrome.runtime, { getContexts: async () => [], sendMessage: async (request: any) => { workshop.push(request); } });
    Object.assign(chrome, { offscreen: { createDocument: async () => {}, closeDocument: async () => {} } });
    const text = "A picture\n\n![clock](https://example.org/clock.jpg)\n";
    await message({ kind: "reader-capture", doc: { title: "Clock", markdown: text }, captureId });
    await vi.waitFor(() => expect(workshop).toMatchObject([{ kind: "reader-prepare-pictures", addresses: ["https://example.org/clock.jpg"], tabId: 1, avif: false }]));
    await changePictureJob(workshop[0].documentId, { state: "ready",
      ...await packPictures([{ src: "1".repeat(32), mime: "image/webp", width: 10, height: 10, data: new Uint8Array(50_000).fill(7) }]) });
    const workshopPage = { ...sender, url: `chrome-extension://${sender.id}/src/offscreen/pictures.html` };
    const slices = () => sent.filter(({ event }) => event.kind === 30078);
    await message({ kind: "reader-pictures-ready" }, workshopPage);
    await vi.waitFor(async () => expect((await pictureJobs())[0]!.nextAttemptAt).toBeGreaterThan(Date.now() / 1000 + 60));
    expect(slices()).toHaveLength(0);
    // The answer itself releases them; nobody waits for the next regular attempt.
    incoming = [await fromPhone({ type: "hello", device: "0123456789abcdef", name: "Phone", kind: "android", version: "0.9.1", can: ["pictures-1"], at: Date.now() })];
    await message({ kind: "reader-check-acks" }, trusted);
    await vi.waitFor(async () => expect(await pictureJobs()).toHaveLength(0));
    expect(slices()).toHaveLength(4); // two slices on two relays
    expect(new Set(slices().map(({ event }) => event.id)).size).toBe(2);
    let told: any;
    for (const { event } of sent) if (event.kind === 1059) {
      const { payload } = await realTransport.unwrapAndVerifyEnvelope({ wrap: event, recipientSeckey: phoneKey, expectedSenderPubkey: devicePubkey, expectedProtocols: ["reader/2", "reader/3"] });
      if (payload["type"] === "pictures") told = payload;
    }
    expect(validatePictures(told, storage.relays, Date.now() / 1000 | 0)).toMatchObject({ documentId: workshop[0].documentId, slices: 2, relays: [...new Set(slices().map(({ relay }) => relay))] });
  });

  it("an article that waits for two days is uploaded once, and its manifest once a day", async () => {
    release();
    const worker = await boot();
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      const start = Date.now();
      await worker.queueCapture(doc, captureId);
      await vi.waitFor(async () => expect((await records("items"))[0].status).toBe("awaiting_device"));
      const relays = storage.relays.length;
      await vi.waitFor(() => expect(published).toBe(relays * 3)); // manifest, one piece, and hello
      let checks = 0;
      for (let guard = 0; guard < 2000; guard++) {
        const next = [...alarms.values()].sort((a, b) => a.scheduledTime - b.scheduledTime)[0];
        if (!next || next.scheduledTime > start + 47 * 3_600_000) break;
        vi.setSystemTime(Math.max(Date.now(), next.scheduledTime));
        alarms.delete(next.name);
        if (next.name === "reader-ack-check") checks++;
        await listeners.alarm({ name: next.name });
      }
      expect(published).toBe(relays * 4);
      expect(checks).toBeLessThan(200); // every 15 minutes after the first few, not every 30 seconds
    } finally { vi.useRealTimers(); }
  });

  it("a receipt is opened once, however many relays hold it and however often they are asked", async () => {
    release();
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    const [item] = await records("items");
    incoming = [await signedAck(item, { transferId: "f".repeat(32) })];
    await message({ kind: "reader-check-acks" }, trusted);
    expect(storage.readerSeenReceipts).toEqual([incoming[0].id]);
    incoming.push(await signedAck(item));
    await message({ kind: "reader-check-acks" }, trusted);
    expect(await records("items")).toHaveLength(0);
  });

  it("articles that waited for a disconnected phone go to the next one", async () => {
    release();
    const worker = await boot();
    await worker.queueCapture(doc, captureId);
    await vi.waitFor(async () => expect((await records("items"))[0].status).toBe("awaiting_device"));
    const [before] = await records("items");
    await message({ kind: "reader-disconnect" }, trusted);
    const { getPublicKey } = await import("nostr-tools/pure");
    const { relaySetDigest } = await import("../src/protocol/pairing.js");
    const relays = before.relays;
    const newPhone = getPublicKey(realTransport.randomSeckey());
    Object.assign(storage, { channelDevicePubkey: devicePubkey, protocolVersion: 2, channelPubkey: newPhone, relays, channelRelaySetDigest: await relaySetDigest(relays) });
    published = 0;
    await listeners.alarm({ name: "reader-retry" });
    await vi.waitFor(async () => expect((await records("items"))[0].status).toBe("awaiting_device"));
    const [after] = await records("items");
    expect(after.transferId).not.toBe(before.transferId);
    expect(after.manifest).toMatchObject({ recipientChannelPubkey: newPhone, documentId: before.documentId, title: before.title });
    expect(after.manifest.manifestId).not.toBe(before.manifest.manifestId);
    expect(published).toBe(relays.length * 2);
    expect(await records("captureIds")).toMatchObject([{ captureId, transferId: after.transferId }]);
    expect(await records("payloads")).toHaveLength(1);
  });

  it("a third pairing code replaces the oldest one nobody answered", async () => {
    await boot();
    const page = { ...sender, url: `chrome-extension://${sender.id}/src/ui/pairing.html` };
    const codes = [];
    for (let i = 0; i < 3; i++) codes.push(await message({ kind: "reader-start-pairing" }, page));
    expect(codes.map(code => code.ok)).toEqual([true, true, true]);
    const states = storage.pairingSessionsV2.map((session: any) => session.state);
    expect(states).toEqual(["superseded", "waiting_response", "waiting_response"]);
    expect(storage.pairingSessionsV2[0].pairingSeckey).toBeUndefined();
  });

  it("answers requests it does not know", async () => {
    await boot();
    expect(await message({ kind: "reader-something-new" }, trusted)).toMatchObject({ ok: false });
  });
});
