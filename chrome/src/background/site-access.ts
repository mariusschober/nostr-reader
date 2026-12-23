/** Inline buttons require a deliberate per-site optional permission grant. */
export const PROVIDER_ORIGINS = [
  "https://chatgpt.com/*", "https://chat.openai.com/*", "https://claude.ai/*",
  "https://notebook.google.com/*", "https://notebooklm.google.com/*", "https://grok.com/*", "https://substack.com/*", "https://x.com/*",
  "https://gemini.google.com/*", "https://www.perplexity.ai/*", "https://perplexity.ai/*",
];
const SCRIPT_ID = "reader-provider-buttons";
let pending = Promise.resolve();
export function refreshSiteScripts(): Promise<void> {
  pending = pending.catch(() => {}).then(async () => {
    // The sites that were chosen by name. Access to pictures on every server is not a wish for buttons.
    const granted = (await chrome.permissions.getAll()).origins ?? [];
    const matches = PROVIDER_ORIGINS.filter(origin => granted.includes(origin));
    const existing = await chrome.scripting.getRegisteredContentScripts({ ids: [SCRIPT_ID] });
    if (!matches.length) {
      if (existing.length) await chrome.scripting.unregisterContentScripts({ ids: [SCRIPT_ID] });
      return;
    }
    const script: chrome.scripting.RegisteredContentScript = {
      id: SCRIPT_ID, matches, js: ["content.js"], runAt: "document_idle", persistAcrossSessions: true,
    };
    if (existing.length) await chrome.scripting.updateContentScripts([script]);
    else await chrome.scripting.registerContentScripts([script]);
  });
  return pending;
}
chrome.permissions.onAdded.addListener(() => { void refreshSiteScripts().catch(() => {}); });
chrome.permissions.onRemoved.addListener(() => { void refreshSiteScripts().catch(() => {}); });
void refreshSiteScripts().catch(() => {});
