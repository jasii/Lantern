import { describe, expect, it } from "vitest";
import { hasDevice, hasListening, settingsLayout, type SettingsContext } from "./settingsLayout";

const base: SettingsContext = { kid: false, home: true, offlineSupported: true, recapAvailable: true, recapRestorable: true, manyHouseholds: true, inHousehold: true };

describe("settingsLayout", () => {
  it("gives a child only appearance", () => {
    const l = settingsLayout({ ...base, kid: true });
    expect(l.appearance.scrollTitles).toBe(false);
    expect(hasListening(l)).toBe(false);
    expect(hasDevice(l)).toBe(false);
    expect(l.licenses).toBe(false);
    expect(l.tip).toBe(false);
  });

  it("shows an adult every section", () => {
    const l = settingsLayout(base);
    expect(hasListening(l)).toBe(true);
    expect(l.device).toEqual({ households: true, autoOpen: true, showProfiles: false, stopProfiles: true });
    expect(l.licenses).toBe(true);
    expect(l.tip).toBe(true);
  });

  it("hides the Recap while nobody can have one", () => {
    const { listening } = settingsLayout({ ...base, recapAvailable: false });
    expect(listening.recap || listening.restoreRecap).toBe(false);
    expect(settingsLayout(base).listening.recap).toBe(true);
  });

  it("offers to show profiles when the browser does not", () => {
    expect(settingsLayout({ ...base, home: false }).device.showProfiles).toBe(true);
  });
});
