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
});
