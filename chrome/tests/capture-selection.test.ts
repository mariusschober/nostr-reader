/** @vitest-environment jsdom */
import { afterEach, expect, it, vi } from "vitest";

const state = vi.hoisted(() => ({ liveSelection: "", captured: undefined as any }));
vi.mock("../src/content/capture-feedback.js", () => ({
  CaptureFeedback: class {
    begin() { state.liveSelection += "Reader feedback"; }
    update() {}
    isPending() { return false; }
  },
}));
vi.mock("../src/providers/adapters.js", async importOriginal => ({
  ...await importOriginal<typeof import("../src/providers/adapters.js")>(),
  adapterFor: () => null,
  pickResponse: () => null,
}));

afterEach(() => {
  delete (globalThis as any).readerCaptureInstalled;
  vi.restoreAllMocks(); vi.unstubAllGlobals(); vi.resetModules();
});

async function capture(selectionSnapshot?: string | { text: string; html: string }) {
  let listener: any;
  vi.stubGlobal("chrome", { runtime: {
    onMessage: { addListener(callback: any) { listener = callback; } },
    async sendMessage(message: any) {
      if (message.kind === "reader-capture") state.captured = message.doc;
      return { ok: true, queued: true, transferId: "test-transfer" };
    },
  } });
  vi.stubGlobal("MutationObserver", class { observe() {} });
  vi.spyOn(window, "getSelection").mockImplementation(() => ({ toString: () => state.liveSelection }) as Selection);
  await import("../src/content/capture.js");
  await new Promise<void>(resolve => listener({ kind: "reader-capture-now", selectionSnapshot }, {}, resolve));
  return state.captured;
}

it("keeps the pre-install selection when mounted buttons changed the live range", async () => {
  state.liveSelection = "A café 🌱Reader";
  const doc = await capture("A café 🌱");
  expect(doc.sourceType).toBe("selection");
  expect(doc.markdown).toBe("A café 🌱\n");
});

it("reads an existing content-script selection before feedback mutates the page", async () => {
  state.liveSelection = "x";
  const doc = await capture();
  expect(doc.sourceType).toBe("selection");
  expect(doc.markdown).toBe("x\n");
});

it("keeps headings, links and code of a formatted selection", async () => {
  const doc = await capture({
    text: "Two rules\nRead slowly and see the note.\nlet a = 1;\nlet b = 2;",
    html: `<h2>Two rules</h2><p>Read <strong>slowly</strong> and see <a href="/note">the note</a>.</p><pre><code class="language-js">let a = 1;\nlet b = 2;</code></pre>`,
  });
  expect(doc.markdown).toBe("## Two rules\n\nRead **slowly** and see [the note](http://localhost:3000/note).\n\n```js\nlet a = 1;\nlet b = 2;\n```\n");
});

it("falls back to the exact text when the markup carries words nobody saw", async () => {
  const doc = await capture({ text: "Short text", html: "<p>Short text</p><ul><li>Hidden share menu</li><li>Hidden print link</li></ul>" });
  expect(doc.markdown).toBe("Short text\n");
});
