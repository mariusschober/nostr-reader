import { readFileSync } from "node:fs";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { decryptBlossomBlob } from "../src/nostr/blossom.js";
import { isNewer, packPictures, pictureAddresses, pictureKey, SLICE_BYTES, sliceOf, validateHello, validatePictures, validateState } from "../src/protocol/reader3.js";

const vector = JSON.parse(readFileSync(join(import.meta.dirname, "../../shared/test-vectors/reader-v3.json"), "utf8"));
const now = vector.nowMillis as number;

function changed(message: unknown, { path, value }: { path: (string | number)[]; value: unknown }): unknown {
  const copy = structuredClone(message) as any;
  let at = copy;
  for (const key of path.slice(0, -1)) at = at[key];
  at[path.at(-1)!] = value;
  return copy;
}

describe("reader/3 messages", () => {
  it("are read the same way on every platform", () => {
    expect(validateHello(vector.hello, now)).toEqual(vector.hello);
    for (const change of vector.badHello) expect(() => validateHello(changed(vector.hello, change), now), JSON.stringify(change)).toThrow();
    expect(validatePictures(vector.pictures, vector.relays, now / 1000)).toEqual(vector.pictures);
    for (const change of vector.badPictures) expect(() => validatePictures(changed(vector.pictures, change), vector.relays, Math.floor(now / 1000)), JSON.stringify(change)).toThrow();
    const entries = [...vector.badEntries, ...vector.goodEntries];
    expect(validateState({ protocol: "reader/3", type: "state", entries }, now)).toEqual(vector.goodEntries);
    for (const [a, b, answer] of vector.newer) expect(isNewer(a, b)).toBe(answer);
    expect(pictureAddresses(vector.pictureAddresses.markdown)).toEqual(vector.pictureAddresses.addresses);
  });

  it("carry all pictures of an article in one encrypted pack", async () => {
    const picture = async (address: string, bytes: number) => ({
      src: await pictureKey(address), mime: "image/webp" as const, width: 10, height: 10, data: new Uint8Array(bytes).fill(bytes % 251),
    });
    const pack = await packPictures([await picture("https://e.org/1", 70_000), await picture("https://e.org/2", 30_000)]);
    const slices = Math.ceil(pack.ciphertext.length / SLICE_BYTES);
    const joined = Buffer.concat(Array.from({ length: slices }, (_, index) => sliceOf(pack.ciphertext, index)));
    expect(slices).toBe(3);
    const plain = await decryptBlossomBlob(new Uint8Array(joined), pack.blob);
    expect(plain.slice(pack.items[1]!.offset, pack.items[1]!.offset + pack.items[1]!.bytes).every(byte => byte === 30_000 % 251)).toBe(true);
    const damaged = new Uint8Array(joined); damaged[5]! ^= 1;
    await expect(decryptBlossomBlob(damaged, pack.blob)).rejects.toThrow();
  });
});
