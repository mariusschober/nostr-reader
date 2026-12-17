import { describe, it, expect } from "vitest";
import { generateSecretKey, verifyEvent } from "nostr-tools/pure";
import {
  BLOSSOM_AUTH_KIND,
  buildBlossomUploadAuth,
  decryptBlossomBlob,
  encryptBlossomBlob,
} from "../src/nostr/blossom.js";

describe("Blossom encrypted blob layer (BUD-01/02)", () => {
  it("encrypts, content-addresses by ciphertext SHA-256, and decrypts cleanly", async () => {
    const payload = new TextEncoder().encode("private offline image bytes");
    const { ciphertext, descriptor } = await encryptBlossomBlob(payload, "image/webp");
    expect(descriptor.sha256).toMatch(/^[0-9a-f]{64}$/);
    expect(descriptor.ciphertextBytes).toBe(ciphertext.byteLength);
    const recovered = await decryptBlossomBlob(ciphertext, descriptor);
    expect(recovered).toEqual(payload);
  });

  it("rejects tampered ciphertext, wrong mime AAD, and wrong key", async () => {
    const payload = new TextEncoder().encode("sensitive diagram");
    const { ciphertext, descriptor } = await encryptBlossomBlob(payload, "image/png");

    const tampered = ciphertext.slice();
    tampered[0] ^= 0xff;
    await expect(decryptBlossomBlob(tampered, descriptor)).rejects.toThrow(/sha256/i);
    await expect(decryptBlossomBlob(ciphertext, { ...descriptor, mime: "image/jpeg" })).rejects.toThrow();
    await expect(decryptBlossomBlob(ciphertext, { ...descriptor, keyHex: "00".repeat(32) })).rejects.toThrow();
  });

  it("signs a valid BUD-02 kind 24242 upload authorization event", () => {
    const seckey = generateSecretKey();
    const sha = "a".repeat(64);
    const auth = buildBlossomUploadAuth(sha, seckey, 1_770_000_000);
    expect(auth.kind).toBe(BLOSSOM_AUTH_KIND);
    expect(verifyEvent(auth)).toBe(true);
    expect(auth.tags).toContainEqual(["t", "upload"]);
    expect(auth.tags).toContainEqual(["x", sha]);
  });

  it("uploads via BUD-02 PUT /upload and fetches + decrypts cleanly", async () => {
    const { normalizeBlossomServerUrl, uploadBlossomBlob, fetchBlossomBlob } = await import("../src/nostr/blossom.js");
    expect(() => normalizeBlossomServerUrl("http://blossom.example.com")).toThrow();
    expect(() => normalizeBlossomServerUrl("https://127.0.0.1")).toThrow();
    expect(normalizeBlossomServerUrl("https://blossom.example.com/")).toBe("https://blossom.example.com");

    const store = new Map<string, Uint8Array>();
    const mockFetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "PUT" && url === "https://blossom.example.com/upload") {
        const auth = (init.headers as Record<string, string>)["Authorization"];
        expect(auth?.startsWith("Nostr ")).toBe(true);
        const raw = new Uint8Array(init.body as ArrayBuffer);
        const eventJson = JSON.parse(atob(auth!.slice(6)));
        expect(verifyEvent(eventJson)).toBe(true);
        const sha = eventJson.tags.find((t: string[]) => t[0] === "x")?.[1];
        store.set(`https://blossom.example.com/${sha}`, raw);
        return new Response(JSON.stringify({ sha256: sha }), { status: 200 });
      }
      const hit = store.get(url);
      if (hit) return new Response(hit.buffer as ArrayBuffer, { status: 200 });
      return new Response("not found", { status: 404 });
    }) as typeof fetch;

    const seckey = generateSecretKey();
    const original = new TextEncoder().encode("offline encrypted article figure");
    const desc = await uploadBlossomBlob("https://blossom.example.com/", original, "image/png", seckey, mockFetch);
    expect(desc.url).toBe(`https://blossom.example.com/${desc.sha256}`);
    const recovered = await fetchBlossomBlob(desc, undefined, mockFetch);
    expect(recovered).toEqual(original);
  });
});
