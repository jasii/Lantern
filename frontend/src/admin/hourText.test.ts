import { describe, expect, it } from "vitest";
import { hourText } from "./OverviewTab";

describe("hourText", () => {
  it("names the hour and the next one on a 12-hour clock", () => {
    expect(hourText(0)).toBe("12 am to 1 am");
    expect(hourText(11)).toBe("11 am to 12 pm");
    expect(hourText(12)).toBe("12 pm to 1 pm");
    expect(hourText(23)).toBe("11 pm to 12 am");
  });
});
