import { finalizeEvent } from "nostr-tools/pure";
import { sha256 } from "@noble/hashes/sha256";
import { bytesToHex, hexToBytes } from "@noble/hashes/utils";

export const BLOSSOM_BLOB_PROTOCOL = "reader-blossom/1";
export const BLOSSOM_AUTH_KIND = 24242;
export const MAX_BLOSSOM_BLOB_BYTES = 16 * 1024 * 1024;

export interface EncryptedBlobDescriptor {
  protocol: typeof BLOSSOM_BLOB_PROTOCOL;
  sha256: string;
  keyHex: string;
  nonceHex: string;
  mime: string;
  ciphertextBytes: number;
  plaintextBytes: number;
  url?: string;
}

function aadFor(mime: string): ArrayBuffer {
  const encoded = new TextEncoder().encode(`${BLOSSOM_BLOB_PROTOCOL}|${mime}`);
  return toArrayBuffer(encoded);
}

function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  const copy = new Uint8Array(new ArrayBuffer(bytes.byteLength));
  copy.set(bytes);
  return copy.buffer;
}

/**
 * Encrypts a binary asset (image, PDF, or large compressed payload) with a fresh
 * AES-256-GCM key and computes its Blossom BUD-01 SHA-256 ciphertext address.
 */
export async function encryptBlossomBlob(
  plaintext: Uint8Array,
  mime: string,
): Promise<{ ciphertext: Uint8Array; descriptor: EncryptedBlobDescriptor }> {
  if (plaintext.byteLength === 0 || plaintext.byteLength > MAX_BLOSSOM_BLOB_BYTES) {
    throw new Error("blob size out of bounds");
  }
  if (!mime || mime.length > 128) throw new Error("invalid blob mime");
  const keyBytes = crypto.getRandomValues(new Uint8Array(32));
  const nonceBytes = crypto.getRandomValues(new Uint8Array(12));
  const cryptoKey = await crypto.subtle.importKey("raw", toArrayBuffer(keyBytes), "AES-GCM", false, ["encrypt"]);
  const encrypted = new Uint8Array(
    await crypto.subtle.encrypt(
      { name: "AES-GCM", iv: toArrayBuffer(nonceBytes), additionalData: aadFor(mime) },
      cryptoKey,
      toArrayBuffer(plaintext),
    ),
  );
  const hashHex = bytesToHex(sha256(encrypted));
  return {
    ciphertext: encrypted,
    descriptor: {
      protocol: BLOSSOM_BLOB_PROTOCOL,
      sha256: hashHex,
      keyHex: bytesToHex(keyBytes),
      nonceHex: bytesToHex(nonceBytes),
      mime,
      ciphertextBytes: encrypted.byteLength,
      plaintextBytes: plaintext.byteLength,
    },
  };
}

/** Verifies SHA-256 ciphertext integrity and decrypts a Blossom encrypted blob. */
export async function decryptBlossomBlob(
  ciphertext: Uint8Array,
  descriptor: EncryptedBlobDescriptor,
): Promise<Uint8Array> {
  if (descriptor.protocol !== BLOSSOM_BLOB_PROTOCOL) throw new Error("unsupported blob protocol");
  if (ciphertext.byteLength !== descriptor.ciphertextBytes || ciphertext.byteLength > MAX_BLOSSOM_BLOB_BYTES + 32) {
    throw new Error("ciphertext size mismatch");
  }
  const actualHash = bytesToHex(sha256(ciphertext));
  if (actualHash !== descriptor.sha256) throw new Error("ciphertext sha256 mismatch");
  const keyBytes = hexToBytes(descriptor.keyHex);
  const nonceBytes = hexToBytes(descriptor.nonceHex);
  if (keyBytes.byteLength !== 32 || nonceBytes.byteLength !== 12) throw new Error("invalid blob key material");
  const cryptoKey = await crypto.subtle.importKey("raw", toArrayBuffer(keyBytes), "AES-GCM", false, ["decrypt"]);
  const plaintext = new Uint8Array(
    await crypto.subtle.decrypt(
      { name: "AES-GCM", iv: toArrayBuffer(nonceBytes), additionalData: aadFor(descriptor.mime) },
      cryptoKey,
      toArrayBuffer(ciphertext),
    ),
  );
  if (plaintext.byteLength !== descriptor.plaintextBytes) throw new Error("plaintext size mismatch");
  return plaintext;
}

/** Builds a signed BUD-02 kind 24242 upload authorization event for Blossom PUT /upload. */
export function buildBlossomUploadAuth(
  ciphertextSha256: string,
  seckey: Uint8Array,
  nowSecs = Math.floor(Date.now() / 1000),
): ReturnType<typeof finalizeEvent> {
  if (!/^[0-9a-f]{64}$/.test(ciphertextSha256)) throw new Error("invalid sha256");
  return finalizeEvent(
    {
      kind: BLOSSOM_AUTH_KIND,
      created_at: nowSecs,
      tags: [
        ["t", "upload"],
        ["x", ciphertextSha256],
        ["expiration", String(nowSecs + 300)],
      ],
      content: "Upload encrypted Reader asset",
    },
    seckey,
  );
}
