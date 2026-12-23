// Reader is loaded from a folder, which no store keeps up to date. The files there can be newer than
// what the browser runs, until someone presses Reload. Reader does that itself.
export const NEW_VERSION_ALARM = "reader-new-version";
const EVERY_MINUTES = 5;

/** Read from the folder, not from what the browser remembers. */
async function versionInFolder(): Promise<string | undefined> {
  try {
    const manifest = await (await fetch(chrome.runtime.getURL("manifest.json"), { cache: "no-store" })).json();
    return typeof manifest?.version === "string" ? manifest.version : undefined;
  } catch { return undefined; }
}

export async function watchFolder(): Promise<void> {
  // An extension from a store is updated by the store.
  if ((await chrome.management?.getSelf())?.installType !== "development") return;
  if (!await chrome.alarms.get(NEW_VERSION_ALARM)) await chrome.alarms.create(NEW_VERSION_ALARM, { periodInMinutes: EVERY_MINUTES });
}

/** [busy]: an article or its pictures are being sent. [settle]: the files are copied one after the other, so the new version must still be there a little later. */
export async function reloadIfNewer(busy: () => Promise<boolean>, settle = 10_000): Promise<void> {
  const running = chrome.runtime.getManifest().version;
  const found = await versionInFolder();
  if (!found || found === running) return;
  await new Promise(resolve => setTimeout(resolve, settle));
  if (await versionInFolder() !== found || await busy()) return;
  chrome.runtime.reload();
}
