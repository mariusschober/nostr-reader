import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { reloadIfNewer, watchFolder } from "../src/background/new-version.js";

const quiet = async () => false;
let folder: string[];
let reload: ReturnType<typeof vi.fn>;
let create: ReturnType<typeof vi.fn>;
let installType: string;

beforeEach(() => {
  installType = "development";
  reload = vi.fn(); create = vi.fn(async () => {});
  vi.stubGlobal("chrome", {
    runtime: { getManifest: () => ({ version: "1.0" }), getURL: (path: string) => `chrome-extension://x/${path}`, reload },
    management: { getSelf: async () => ({ installType }) },
    alarms: { get: async () => undefined, create },
  });
  vi.stubGlobal("fetch", async () => ({ json: async () => ({ version: folder.length > 1 ? folder.shift() : folder[0] }) }));
});
afterEach(() => vi.unstubAllGlobals());

describe("a new version in the folder", () => {
  it("is loaded without anyone pressing Reload", async () => {
    folder = ["1.1"];
    await reloadIfNewer(quiet, 0);
    expect(reload).toHaveBeenCalledOnce();
  });
  it("is left alone while it is the running one, still being copied, or something is being sent", async () => {
    folder = ["1.0"]; await reloadIfNewer(quiet, 0);
    folder = ["1.1", "1.2"]; await reloadIfNewer(quiet, 0);
    folder = ["1.1"]; await reloadIfNewer(async () => true, 0);
    expect(reload).not.toHaveBeenCalled();
  });
  it("is only looked for when Reader was loaded from a folder", async () => {
    await watchFolder();
    expect(create).toHaveBeenCalledOnce();
    installType = "normal"; await watchFolder();
    expect(create).toHaveBeenCalledOnce();
  });
});
