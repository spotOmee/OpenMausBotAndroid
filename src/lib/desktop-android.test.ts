import { afterEach, describe, expect, it, vi } from "vitest";
import { localComputerDisabledReason, localComputerSelectable } from "./local-computer";

afterEach(() => {
  vi.resetModules();
  vi.unstubAllGlobals();
});

describe("Android host capabilities", () => {
  it("reports on-device android-speech, media-projection preview, and supported local control", async () => {
    vi.stubGlobal("window", { ogb: { platform: "android" } });
    const desktop = await import("./desktop");
    const caps = desktop.initialDesktopCapabilities();
    expect(caps.host.platform).toBe("android");
    expect(caps.host.label).toBe("Android");
    expect(caps.windowChrome).toBe("win-caption");
    expect(caps.windowFrame).toBe(true);
    expect(caps.dictation).toEqual({ available: true, engine: "android-speech", onDevice: true });
    expect(caps.screenPreview).toEqual({ available: true, interaction: "media-projection" });
    expect(localComputerSelectable({ capabilities: caps, providerSupportsLocal: true })).toBe(true);
    expect(localComputerDisabledReason({ capabilities: caps, providerSupportsLocal: true })).toContain("Accessibility");
  });
});
