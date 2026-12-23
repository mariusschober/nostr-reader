// Compress real pictures in the packaged extension and report what they weigh.
// Usage: npm run build && node scripts/pictures-browser-check.mjs [folder with jpg, png or svg files]
// Without a folder it draws its own. Needs Playwright with a Chromium.
import { createServer } from "node:http";
import { createRequire } from "node:module";
import { mkdtemp, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { extname, join, resolve } from "node:path";

const { chromium } = createRequire(import.meta.url)("playwright");
const extension = resolve(import.meta.dirname, "../dist");
const folder = process.argv[2];
const profile = await mkdtemp(join(tmpdir(), "reader-pictures-"));
const drawing = `<svg xmlns="http://www.w3.org/2000/svg" width="800" height="500"><rect width="800" height="500" fill="#fff"/>
${Array.from({ length: 12 }, (_, i) => `<rect x="${40 + i * 60}" y="${400 - i * 25}" width="40" height="${50 + i * 25}" fill="#247"/><text x="${42 + i * 60}" y="470">Q${i}</text>`).join("")}</svg>`;
const files = folder ? (await readdir(folder)).filter(name => /\.(?:jpe?g|png|svg|webp)$/i.test(name)).slice(0, 20) : ["drawing.svg", "tiny.svg"];
const types = { ".jpg": "image/jpeg", ".jpeg": "image/jpeg", ".png": "image/png", ".svg": "image/svg+xml", ".webp": "image/webp" };
const server = createServer(async (request, response) => {
  const name = decodeURIComponent(request.url.slice(1));
  const body = folder ? await readFile(join(folder, name)).catch(() => undefined) : name === "tiny.svg" ? drawing.replace('width="800" height="500"', 'width="20" height="20"') : drawing;
  response.writeHead(body ? 200 : 404, { "content-type": types[extname(name)] ?? "text/plain", "access-control-allow-origin": "*" });
  response.end(body);
});
await new Promise(done => server.listen(0, "127.0.0.1", done));
const base = `http://127.0.0.1:${server.address().port}/`;
const context = await chromium.launchPersistentContext(profile, { channel: "chromium", args: [`--disable-extensions-except=${extension}`, `--load-extension=${extension}`] });
try {
  const worker = context.serviceWorkers()[0] ?? await context.waitForEvent("serviceworker");
  for (const avif of [true, false]) {
    const result = await worker.evaluate(async ({ addresses, avif }) => {
      const documentId = (avif ? "a" : "b").repeat(64);
      const open = () => new Promise((done, fail) => {
        const request = indexedDB.open("reader-companion", 1);
        request.onupgradeneeded = () => {
          request.result.createObjectStore("pictures", { keyPath: "documentId" });
          request.result.createObjectStore("library", { keyPath: "key" }).createIndex("page", "page");
        };
        request.onsuccess = () => done(request.result); request.onerror = () => fail(request.error);
      });
      const store = async (mode, work) => { const db = await open(); try { return await new Promise(done => { const r = work(db.transaction("pictures", mode).objectStore("pictures")); r.onsuccess = () => done(r.result); }); } finally { db.close(); } };
      const now = Math.floor(Date.now() / 1000);
      await store("readwrite", s => s.put({ documentId, packId: "c".repeat(32), authorSeckey: "1".repeat(64), state: "preparing", addresses, createdAt: now, expiresAt: now + 600, attempts: 0, nextAttemptAt: now + 600, accepted: {} }));
      if (!(await chrome.runtime.getContexts({ contextTypes: ["OFFSCREEN_DOCUMENT"] })).length) await chrome.offscreen.createDocument({ url: "src/offscreen/pictures.html", reasons: ["BLOBS"], justification: "check" });
      const started = Date.now();
      await chrome.runtime.sendMessage({ kind: "reader-prepare-pictures", documentId, addresses, avif });
      for (let i = 0; i < 500; i++) {
        const job = await store("readonly", s => s.get(documentId));
        if (!job) return { dropped: true };
        if (job.state === "ready") return { millis: Date.now() - started, bytes: job.ciphertext.length, items: job.items };
        await new Promise(done => setTimeout(done, 100));
      }
      return { timeout: true };
    }, { addresses: files.map(name => base + encodeURIComponent(name)), avif });
    if (!result.items) throw new Error(`no pictures: ${JSON.stringify(result)}`);
    const expected = folder ? files.length : 1; // the tiny one is an icon
    if (result.items.length !== expected) throw new Error(`${result.items.length} of ${expected} pictures`);
    if (avif && folder && !result.items.some(item => item.mime === "image/avif")) throw new Error("the AVIF encoder did not start");
    console.log(`${avif ? "AVIF" : "WebP"}: ${result.items.length} pictures, ${result.bytes} bytes, ${result.millis} ms; ${result.items.map(item => `${item.mime.slice(6)} ${item.width}x${item.height} ${item.bytes}`).join(" · ")}`);
  }
} finally {
  await context.close(); server.close();
  await rm(profile, { recursive: true, force: true, maxRetries: 3 });
}
