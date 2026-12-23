import { defineConfig } from "vite";
import { cp, copyFile } from "node:fs/promises";
import { resolve } from "node:path";

const copyExtensionAssets = () => ({
  name: "copy-extension-assets",
  generateBundle(_options: unknown, bundle: Record<string, unknown>) {
    // The encoder is loaded from the fixed name below; the bundler would add the same 3.5 MB once more.
    for (const name of Object.keys(bundle)) if (/avif_enc-[^/]*\.wasm$/.test(name)) delete bundle[name];
  },
  async closeBundle() {
    const output = resolve(import.meta.dirname, process.env.READER_DIST ?? "dist");
    await copyFile(resolve(import.meta.dirname, "manifest.json"), resolve(output, "manifest.json"));
    await copyFile(resolve(import.meta.dirname, "node_modules/@jsquash/avif/codec/enc/avif_enc.wasm"), resolve(output, "avif_enc.wasm"));
    await cp(resolve(import.meta.dirname, "icons"), resolve(output, "icons"), { recursive: true });
  }
});

export default defineConfig({
  base: "./",
  esbuild: {
    // Chromium rejects Unicode noncharacters such as U+FFFF in extension
    // scripts, even when their byte sequences are valid UTF-8.
    charset: "ascii"
  },
  plugins: [copyExtensionAssets()],
  build: {
    modulePreload: false,
    outDir: process.env.READER_DIST ?? "dist",
    emptyOutDir: true,
    rollupOptions: {
      input: {
        background: resolve(import.meta.dirname, "src/background/service-worker.ts"),
        options: resolve(import.meta.dirname, "src/ui/options.html"),
        pairing: resolve(import.meta.dirname, "src/ui/pairing.html"),
        pictures: resolve(import.meta.dirname, "src/offscreen/pictures.html")
      },
      output: { entryFileNames: "[name].js", chunkFileNames: "[name]-[hash].js" }
    },
    target: "es2022",
    minify: false
  }
});
