// Run article extraction in a real Chromium against the shared page fixtures.
//
// jsdom rejects some selectors of the primary extractor, so the unit tests
// only ever reach the fallback. This check bundles the same source, loads each
// page under its own URL without any network, and tests the text that would be
// saved. Usage: CHROME_BIN=/path/to/chrome npm run test:browser
import { spawn } from "node:child_process";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { build } from "vite";
import WebSocket from "ws";

if (!process.env.CHROME_BIN) throw new Error("Set CHROME_BIN to a Chrome or Chromium executable.");
const root = resolve(import.meta.dirname, "..");
const fixtures = resolve(root, "../shared/fixtures");
const profile = await mkdtemp(join(tmpdir(), "reader-extract-"));

const bundled = await build({
  root, configFile: false, logLevel: "error",
  build: {
    write: false, minify: false, target: "es2022",
    rollupOptions: { input: join(import.meta.dirname, "extraction-browser-entry.ts"), output: { format: "iife", entryFileNames: "check.js" } },
  },
});
const script = (Array.isArray(bundled) ? bundled[0] : bundled).output.find(file => file.type === "chunk").code;

const browser = spawn(process.env.CHROME_BIN, [
  "--headless=new", "--no-sandbox", "--disable-dev-shm-usage", "--no-first-run", "--disable-background-networking",
  "--disable-sync", "--remote-debugging-port=0", "--user-data-dir=" + profile, "about:blank",
], { stdio: "ignore" });
let stopped = false;
const finished = new Promise(done => { browser.once("exit", () => { stopped = true; done(); }); browser.once("error", () => { stopped = true; done(); }); });

async function endpoint() {
  for (let attempt = 0; attempt < 150; attempt++) {
    if (stopped) throw new Error("Chrome exited before DevTools was ready");
    const port = (await readFile(join(profile, "DevToolsActivePort"), "utf8").catch(() => "")).split("\n")[0];
    if (port) return "http://127.0.0.1:" + port;
    await sleep(100);
  }
  throw new Error("Timed out waiting for DevTools");
}

async function openPage(base) {
  const target = await (await fetch(base + "/json/new?about:blank", { method: "PUT" })).json();
  const socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((done, fail) => { socket.once("open", done); socket.once("error", fail); });
  let id = 0;
  const pending = new Map();
  const listeners = new Map();
  socket.on("message", data => {
    const message = JSON.parse(String(data));
    if (message.id) {
      const waiter = pending.get(message.id); pending.delete(message.id);
      if (message.error) waiter?.fail(new Error(message.error.message)); else waiter?.done(message.result);
    } else listeners.get(message.method)?.(message.params);
  });
  return {
    call: (method, params = {}) => new Promise((done, fail) => { pending.set(++id, { done, fail }); socket.send(JSON.stringify({ id, method, params })); }),
    on: (method, listener) => listeners.set(method, listener),
    close: () => socket.close(),
  };
}

/** Load one page under its public URL and return what `expression` gives. */
async function evaluateOn(base, url, html, expression) {
  const page = await openPage(base);
  try {
    page.on("Fetch.requestPaused", ({ requestId, request }) => {
      const own = request.url.split("#")[0] === url;
      void page.call("Fetch.fulfillRequest", {
        requestId, responseCode: own ? 200 : 404,
        responseHeaders: [{ name: "content-type", value: "text/html; charset=utf-8" }],
        body: Buffer.from(own ? html : "").toString("base64"),
      }).catch(() => undefined);
    });
    await page.call("Fetch.enable", { patterns: [{ urlPattern: "*" }] });
    await page.call("Page.enable");
    const loaded = new Promise(done => page.on("Page.loadEventFired", done));
    await page.call("Page.navigate", { url });
    await loaded;
    await page.call("Runtime.evaluate", { expression: script });
    const { result, exceptionDetails } = await page.call("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
    if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
    return result.value;
  } finally { page.close(); }
}

const failures = [];
let checks = 0;
const expect = (label, ok, detail = "") => { checks++; if (!ok) failures.push(`${label}${detail ? ": " + detail : ""}`); };
try {
  const base = await endpoint();
  const { pages } = JSON.parse(await readFile(join(fixtures, "pages/expected.json"), "utf8"));
  for (const page of pages) {
    const html = await readFile(join(fixtures, "pages", page.file), "utf8");
    const captured = await evaluateOn(base, page.url, html, "readerCheck.generic()");
    if (process.env.SHOW === page.file) console.log(JSON.stringify(captured, null, 1), "\n" + captured.markdown);
    expect(page.file, captured.confidence === "high", `confidence ${captured.confidence}`);
    expect(page.file, captured.title === page.title, `title "${captured.title}"`);
    for (const phrase of page.keep) expect(page.file, captured.markdown.includes(phrase), `lost "${phrase}"`);
    for (const phrase of page.drop) expect(page.file, !captured.markdown.includes(phrase), `kept "${phrase}"`);
  }
  const answers = JSON.parse(await readFile(join(fixtures, "answers/expected.json"), "utf8"));
  for (const answer of answers.pages) {
    const html = await readFile(join(fixtures, "answers", answer.file), "utf8");
    const captured = await evaluateOn(base, answer.url, html, "readerCheck.provider()");
    if (process.env.SHOW === answer.file) console.log(captured.markdown);
    if (answer.equals !== undefined) expect(answer.file, captured.markdown === answer.equals, JSON.stringify(captured.markdown));
    for (const phrase of answer.keep ?? []) expect(answer.file, captured.markdown.includes(phrase), `lost ${JSON.stringify(phrase)} in ${JSON.stringify(captured.markdown)}`);
    for (const phrase of answer.drop ?? []) expect(answer.file, !captured.markdown.includes(phrase), `kept ${JSON.stringify(phrase)}`);
  }
} finally {
  browser.kill("SIGTERM");
  const timer = setTimeout(() => browser.kill("SIGKILL"), 5000);
  await finished; clearTimeout(timer);
  await rm(profile, { recursive: true, force: true, maxRetries: 3 });
}
if (failures.length) { console.error(failures.join("\n")); console.error(`${failures.length} of ${checks} browser extraction checks failed.`); process.exit(1); }
console.log(`${checks} browser extraction checks passed.`);
