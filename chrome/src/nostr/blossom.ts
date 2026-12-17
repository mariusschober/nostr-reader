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

/** Validates and normalizes a Blossom server base URL (HTTPS origin only, no credentials/query). */
export function normalizeBlossomServerUrl(raw: string): string {
  const parsed = new URL(raw.trim());
  if (parsed.protocol !== "https:") throw new Error("blossom server must use https");
  if (parsed.username || parsed.password || parsed.search || parsed.hash) {
    throw new Error("blossom server url must be a clean origin");
  }
  const host = parsed.hostname.toLowerCase();
  if (
    host === "localhost" ||
    host.endsWith(".local") ||
    host === "[::1]" ||
    /^127\.|^10\.|^192\.168\.|^169\.254\.|^172\.(1[6-9]|2\d|3[01])\./.test(host)
  ) {
    throw new Error("blossom server host is prohibited");
  }
  return `${parsed.origin}${parsed.pathname.replace(/\/+$/, "")}`;
}

function encodeBase64Utf8(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let binary = "";
  for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]!);
  return btoa(binary);
}

/** Encrypts and uploads an asset to a Blossom BUD-02 server via PUT /upload. */
export async function uploadBlossomBlob(
  serverUrl: string,
  plaintext: Uint8Array,
  mime: string,
  seckey: Uint8Array,
  fetchImpl: typeof fetch = fetch,
): Promise<EncryptedBlobDescriptor> {
  const base = normalizeBlossomServerUrl(serverUrl);
  const { ciphertext, descriptor } = await encryptBlossomBlob(plaintext, mime);
  const auth = buildBlossomUploadAuth(descriptor.sha256, seckey);
  const authHeader = `Nostr ${encodeBase64Utf8(JSON.stringify(auth))}`;
  const response = await fetchImpl(`${base}/upload`, {
    method: "PUT",
    headers: {
      Authorization: authHeader,
      "Content-Type": "application/octet-stream",
    },
    body: toArrayBuffer(ciphertext),
  });
  if (!response.ok) throw new Error(`blossom upload failed (HTTP ${response.status})`);
  return { ...descriptor, url: `${base}/${descriptor.sha256}` };
}

/** Downloads an encrypted Blossom blob, enforces size bounds, verifies SHA-256, and decrypts it. */
export async function fetchBlossomBlob(
  descriptor: EncryptedBlobDescriptor,
  fallbackServerUrl?: string,
  fetchImpl: typeof fetch = fetch,
): Promise<Uint8Array> {
  const targetUrl = descriptor.url
    ? (() => {
        const parsed = new URL(descriptor.url);
        if (parsed.protocol !== "https:") throw new Error("blossom blob url must use https");
        return parsed.toString();
      })()
    : fallbackServerUrl
      ? `${normalizeBlossomServerUrl(fallbackServerUrl)}/${descriptor.sha256}`
      : (() => {
          throw new Error("missing blossom blob url");
        })();
  const response = await fetchImpl(targetUrl, { method: "GET" });
  if (!response.ok) throw new Error(`blossom fetch failed (HTTP ${response.status})`);
  const bytes = new Uint8Array(await response.arrayBuffer());
  if (bytes.byteLength > MAX_BLOSSOM_BLOB_BYTES + 32) throw new Error("blossom blob exceeds size budget");
  return decryptBlossomBlob(bytes, descriptor);
}

