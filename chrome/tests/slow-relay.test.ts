import { afterAll, beforeAll, expect, it } from "vitest";
import { SimplePool, useWebSocketImplementation } from "nostr-tools/pool";
import { finalizeEvent, generateSecretKey, getPublicKey } from "nostr-tools/pure";
import { WebSocket as NodeWebSocket, WebSocketServer } from "ws";
import { queryRelayWithAuth } from "../src/nostr/transport.js";
import { scanHistory, type ScanState } from "../src/nostr/history-scan.js";

// A relay on this machine that needs 10 ms per event and asks for a login it then refuses.
const key = generateSecretKey();
const recipient = getPublicKey(generateSecretKey());
const events = Array.from({ length: 60 }, (_, i) => finalizeEvent({ kind: 1059, created_at: 1_000 - i, tags: [["p", recipient]], content: "x" }, key));
let server: any;
let url = "";
let sent = 0;

beforeAll(async () => {
  useWebSocketImplementation(NodeWebSocket);
  server = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  await new Promise(resolve => server.once("listening", resolve));
  url = `ws://127.0.0.1:${server.address().port}`;
  server.on("connection", (socket: any, request: any) => {
    const login = request.url === "/login";
    if (login) socket.send(JSON.stringify(["AUTH", "challenge"]));
    socket.on("message", async (data: any) => {
      const [type, id, filter] = JSON.parse(String(data));
      if (type === "AUTH") return socket.send(JSON.stringify(["OK", id.id, false, "restricted: not on the list"]));
      if (type !== "REQ") return;
      for (const event of events.filter(e => e.created_at >= filter.since && e.created_at <= filter.until).slice(0, filter.limit)) {
        if (!login) await new Promise(resolve => setTimeout(resolve, 10));
        if (socket.readyState !== 1) return;
        sent++;
        socket.send(JSON.stringify(["EVENT", id, event]));
      }
      socket.send(JSON.stringify(["EOSE", id]));
    });
  });
});
afterAll(() => server.close());

async function check(address: string, state: ScanState | undefined, seen: Set<string>, wait: number) {
  const pool = new SimplePool();
  try {
    return await scanHistory({
      since: 0, until: 2_000, state, retainEvents: false, checkpoint: async () => {},
      query: window => queryRelayWithAuth(pool, address, { kinds: [1059], "#p": [recipient], ...window }, key, wait),
      consume: async found => { found.forEach(event => seen.add(event.id)); },
    });
  } finally { pool.close([address]); }
}

it("a slow relay is read a little further at every check, instead of never", async () => {
  const seen = new Set<string>();
  let state: ScanState | undefined;
  let checks = 0;
  do { state = (await check(url, state, seen, 250)).state; checks++; } while (state.pending.length && checks < 12);
  expect(seen.size).toBe(60);
  expect(checks).toBeLessThan(8);
  expect(state.completedAt).toBeGreaterThan(0);
  expect(sent).toBeLessThan(150);
});

it("events stay when the relay refuses a login it did not need", async () => {
  const seen = new Set<string>();
  await check(`${url}/login`, undefined, seen, 1000);
  expect(seen.size).toBe(60);
});
