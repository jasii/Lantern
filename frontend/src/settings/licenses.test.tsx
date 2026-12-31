import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import androidFile from "../../../android/app/src/main/assets/licenses.json?raw";
import webFile from "./licenses.json?raw";
import { LicensesDialog, LicensesList, type Licenses } from "./LicensesDialog";

const data = JSON.parse(webFile) as Licenses;
const items = data.groups.flatMap((g) => g.items);

describe("licenses.json", () => {
  it("is the same file in the web app and the Android app", () => {
    expect(webFile === androidFile).toBe(true);
  });

  it("gives every project a name, a license, a link and a text that exists", () => {
    expect(items.length).toBeGreaterThan(0);
    for (const item of items) {
      expect(item.name).toBeTruthy();
      expect(item.license).toBeTruthy();
      expect(item.url).toMatch(/^https:\/\//);
      if (item.text !== null) expect(data.texts[item.text]).toBeTruthy();
    }
  });

  it("points yt-dlp at its GitHub", () => {
    expect(items.find((i) => i.name === "yt-dlp")?.url).toBe("https://github.com/yt-dlp/yt-dlp");
  });
});

describe("the licenses page", () => {
  it("shows a loading line until the list arrives", () => {
    const html = renderToStaticMarkup(<LicensesDialog onClose={() => {}} />);
    expect(html).toContain("Open source licenses");
    expect(html).toContain("Loading…");
  });

  it("lists every project under its group, with no license text until opened", () => {
    const html = renderToStaticMarkup(<LicensesList data={data} />);
    for (const group of data.groups) expect(html).toContain(`<h3>${group.title}</h3>`);
    expect(html.match(/<details/g)).toHaveLength(items.length);
    expect(html).not.toContain("lic-text");
  });
});
