import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { AiContext } from "../../components/Ai";
import type { AiStatus } from "../../lib/ai";
import { AdminContext } from "../context";
import { RecapSettings } from "./RecapSettings";

const draw = (ready: boolean) => {
  const part = { ready, problem: "", setup: "text" as const };
  const status: AiStatus = { text: part, pictures: part, naming: part };
  return renderToStaticMarkup(
    <AiContext.Provider value={{ admin: true, status, reload: () => {} }}>
      <AdminContext.Provider value={{ onError: () => {}, openCard: () => {}, openPerson: () => {} }}>
        <RecapSettings onChanged={() => {}} />
      </AdminContext.Provider>
    </AiContext.Provider>,
  );
};

describe("RecapSettings", () => {
  it("is off, with a link to the setup, until the AI works", () => {
    const html = draw(false);
    expect(html).toContain('href="#/admin/system/ai"');
    expect(html).toContain("disabled");
    expect(html).not.toContain("checked");
  });

  it("asks for no setup once the AI works", () => {
    expect(draw(true)).not.toContain("#/admin/system/ai");
  });
});
