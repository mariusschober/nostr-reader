// Bundled by extraction-browser-check.mjs; never part of the extension.
import { extractGeneric } from "../src/extraction/pipeline.js";
import { adapterFor, pickResponse } from "../src/providers/adapters.js";

(globalThis as unknown as { readerCheck: unknown }).readerCheck = {
  generic: () => extractGeneric(document, location.href),
  provider: () => {
    const adapter = adapterFor(location.href);
    if (!adapter) throw new Error("no provider matches " + location.href);
    const picked = pickResponse(adapter.findAssistantResponses(document));
    if (!picked) throw new Error("no answer found");
    return adapter.extractResponse(picked, adapter.extractConversationTitle(document) ?? document.title, location.href);
  },
};
