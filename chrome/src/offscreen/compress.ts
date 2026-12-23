import type { Picture } from "../protocol/reader3.js";
import type { AVIFModule } from "@jsquash/avif/codec/enc/avif_enc.js";

export const MAX_SOURCE_BYTES = 25 * 1024 * 1024;
const MAX_SOURCE_PIXELS = 60_000_000;
/** As wide as a phone shows a column of text; drawings with fine print get more. */
const PHOTO_WIDTH = 960;
const DRAWING_WIDTH = 1600;
/** Smaller than this it is an icon, a face beside a name or a counting pixel. */
const MIN_SIDE = 64;
const MIN_AREA = 12_000;

type Small = Omit<Picture, "src">;

let encoder: Promise<AVIFModule | undefined> | undefined;
function avifEncoder(): Promise<AVIFModule | undefined> {
  encoder ??= import("@jsquash/avif/codec/enc/avif_enc.js").then(module => module.default({
    noInitialRun: true, locateFile: () => chrome.runtime.getURL("avif_enc.wasm"),
  })).catch(() => undefined);
  return encoder;
}

/** A drawing or screenshot repeats its colours from pixel to pixel; a photograph hardly ever does. */
export function looksDrawn(pixels: Uint8ClampedArray): boolean {
  let same = 0;
  let count = 0;
  for (let at = 4; at < pixels.length; at += 4 * 7) {
    count += 1;
    if (pixels[at] === pixels[at - 4] && pixels[at + 1] === pixels[at - 3] && pixels[at + 2] === pixels[at - 2]) same += 1;
  }
  return same > count * 0.55;
}

function draw(source: ImageBitmap, width: number): { canvas: OffscreenCanvas; pixels: ImageData } {
  const scale = Math.min(1, width / source.width, 8192 / source.height);
  const canvas = new OffscreenCanvas(Math.max(1, Math.round(source.width * scale)), Math.max(1, Math.round(source.height * scale)));
  const context = canvas.getContext("2d", { willReadFrequently: true })!;
  context.imageSmoothingQuality = "high";
  // Transparent drawings were made for a light page.
  context.fillStyle = "#fff";
  context.fillRect(0, 0, canvas.width, canvas.height);
  context.drawImage(source, 0, 0, canvas.width, canvas.height);
  return { canvas, pixels: context.getImageData(0, 0, canvas.width, canvas.height) };
}

async function webp(canvas: OffscreenCanvas, quality: number): Promise<Uint8Array> {
  return new Uint8Array(await (await canvas.convertToBlob({ type: "image/webp", quality })).arrayBuffer());
}

/** The best quality that stays within the budget, found in at most three steps. */
async function within(budget: number, start: number, lowest: number, encode: (quality: number) => Promise<Uint8Array>): Promise<Uint8Array> {
  let quality = start;
  let best = await encode(quality);
  for (let step = 0; step < 2 && best.length > budget && quality > lowest; step++) {
    // Size falls roughly in proportion to quality in the range used here.
    quality = Math.max(lowest, Math.floor(quality * Math.max(0.45, (budget / best.length) * 0.95)));
    best = await encode(quality);
  }
  return best;
}

async function decode(source: Blob): Promise<ImageBitmap | undefined> {
  if (/svg/i.test(source.type)) {
    // createImageBitmap does not read SVG. As a picture it runs no scripts and loads nothing.
    const url = URL.createObjectURL(source);
    try {
      const image = new Image();
      image.src = url;
      await image.decode();
      const width = image.naturalWidth || DRAWING_WIDTH;
      const height = image.naturalHeight || Math.round(width * 0.66);
      const scale = Math.max(1, Math.min(DRAWING_WIDTH / width, 4));
      return await createImageBitmap(image, { resizeWidth: Math.round(width * scale), resizeHeight: Math.round(height * scale) });
    } finally { URL.revokeObjectURL(url); }
  }
  const bitmap = await createImageBitmap(source);
  if (bitmap.width * bitmap.height <= MAX_SOURCE_PIXELS) return bitmap;
  bitmap.close();
  return undefined;
}

export async function compress(source: Blob, budget: number, avif: boolean): Promise<Small | undefined> {
  if (source.size > MAX_SOURCE_BYTES) return undefined;
  const bitmap = await decode(source);
  if (!bitmap) return undefined;
  try {
    if (bitmap.width < MIN_SIDE || bitmap.height < MIN_SIDE || bitmap.width * bitmap.height < MIN_AREA) return undefined;
    let { canvas, pixels } = draw(bitmap, PHOTO_WIDTH);
    const drawn = looksDrawn(pixels.data);
    if (drawn && bitmap.width > PHOTO_WIDTH) ({ canvas, pixels } = draw(bitmap, DRAWING_WIDTH));
    const size = { width: canvas.width, height: canvas.height };
    const module = avif ? await avifEncoder() : undefined;
    let best: Small | undefined;
    if (module) {
      const data = await within(budget, 46, 18, async quality => {
        const output = module.encode(new Uint8Array(pixels.data.buffer), size.width, size.height, {
          quality, qualityAlpha: -1, denoiseLevel: 0, tileColsLog2: 0, tileRowsLog2: 0, speed: 6, subsample: 1, chromaDeltaQ: false,
          sharpness: 0, tune: 0, enableSharpYUV: false, bitDepth: 8, lossless: false,
        } as never);
        if (!output) throw new Error("no picture");
        return new Uint8Array(output);
      }).catch(() => undefined);
      if (data) best = { ...size, mime: "image/avif", data };
    }
    best ??= { ...size, mime: "image/webp", data: await within(budget, 62, 20, quality => webp(canvas, quality / 100)) };
    // Few colours and hard edges: without any loss it is often smaller still. 1 means lossless.
    if (drawn) {
      const exact = await webp(canvas, 1);
      if (exact.length <= best.data.length * 1.1) best = { ...size, mime: "image/webp", data: exact };
    }
    return best;
  } finally { bitmap.close(); }
}
