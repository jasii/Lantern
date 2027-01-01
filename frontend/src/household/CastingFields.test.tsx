import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { CastingFields } from "./CastingFields";
import type { CastMode } from "../lib/cast";

const devices = [
  { deviceId: "b", name: "Bedroom TV" },
  { deviceId: "k", name: "Kitchen speaker" },
];

const view = (mode: CastMode, over: Partial<Parameters<typeof CastingFields>[0]> = {}) =>
  renderToStaticMarkup(<CastingFields mode={mode} onMode={() => {}} devices={devices} chosen={["k"]} onChosen={() => {}} {...over} />);

describe("CastingFields", () => {
  it("is a fieldset called Casting with three radio choices and the current one checked", () => {
    const html = view("off");
    expect(html).toMatch(/<fieldset[^>]*><legend>Casting<\/legend>/);
    expect(html).toMatch(/role="radiogroup" aria-label="Casting to speakers and TVs"/);
    expect(html.match(/type="radio"/g)).toHaveLength(3);
    expect(html).toMatch(/<input type="radio" name="cast-mode" checked="" value="off"/);
    expect(html).not.toMatch(/checked="" value="chosen"/);
    expect(html).toContain("<span>Off</span>");
    expect(html).toContain("<span>Only chosen devices</span>");
    expect(html).toContain("<span>Any device</span>");
  });

  it("lists the family's devices as checkboxes only for 'chosen', with the ticked ones checked", () => {
    expect(view("off")).not.toContain("Kitchen speaker");
    expect(view("any")).not.toContain("Kitchen speaker");
    const html = view("chosen");
    expect(html).toMatch(/role="group" aria-label="Devices they may cast to"/);
    expect(html.match(/type="checkbox"/g)).toHaveLength(2);
    expect(html).toMatch(/<input type="checkbox" checked=""[^>]*\/><span>Kitchen speaker<\/span>/);
    expect(html).toMatch(/<input type="checkbox"(?![^>]*checked)[^>]*\/><span>Bedroom TV<\/span>/);
  });

  it("explains how to add devices when the list is empty", () => {
    const html = view("chosen", { devices: [], chosen: [] });
    expect(html).toContain("Add devices from the Lantern app on a phone at home.");
    expect(html).not.toContain('type="checkbox"');
    expect(view("any", { devices: [] })).not.toContain("Add devices from the Lantern app");
  });

  it("says so when the device list could not be read", () => {
    const html = view("chosen", { devices: [], chosen: [], devicesUnavailable: true });
    expect(html).toContain("The device list could not be loaded.");
    expect(html).not.toContain("Add devices from the Lantern app");
  });

  it("says in a line what each choice means", () => {
    expect(view("off")).toContain("They can&#x27;t play to speakers or TVs.");
    expect(view("chosen")).toContain("They can only play to the devices you tick.");
    expect(view("any")).toContain("They can play to any speaker or TV they find.");
  });
});
