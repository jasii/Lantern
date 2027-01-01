import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { ModelPicker, type LoadedModels } from "./ModelPicker";

const list = (over: Partial<LoadedModels> = {}): LoadedModels => ({ models: ["a-1", "b-2"], loading: false, asked: true, ...over });
const view = (over: Partial<Parameters<typeof ModelPicker>[0]> = {}) => renderToStaticMarkup(<ModelPicker value="" onChange={() => {}} list={list()} defaultModel="a-1" note="Can make pictures." {...over} />);

describe("ModelPicker", () => {
  it("is a menu of the models with the default first", () => {
    const html = view();
    expect(html).toContain("<select");
    expect(html.indexOf("Default (a-1)")).toBeLessThan(html.indexOf(">b-2<"));
    expect(html).toContain("Can make pictures.");
  });

  it("keeps a saved model that is not in the list, once", () => {
    expect(view({ value: "old-9" }).match(/>old-9</g)).toHaveLength(1);
    expect(view({ value: "b-2" }).match(/>b-2</g)).toHaveLength(1);
  });

  it("says why there is nothing to choose from", () => {
    expect(view({ list: list({ models: [], asked: false }) })).toContain("Add your key and save");
    expect(view({ list: list({ models: [], loading: true }) })).toContain("Loading the models");
    expect(view({ list: list({ models: [], error: "Key refused." }) })).toContain("Could not list the models. Key refused.");
  });

  it("asks for a name when a server of one's own has no list", () => {
    expect(view({ mustType: true, list: list({ models: [] }) })).toContain("<input");
    expect(view({ mustType: true })).toContain("<select");
  });
});
