import { describe, expect, it } from "vitest";
import { activitySource, eventLabel } from "./activityText";

describe("activity log wording", () => {
  it("names events in words", () => {
    expect(eventLabel("family_switch")).toBe("Switched profile");
    expect(eventLabel("original_card_start")).toBe("Started adding a book from a card");
    expect(eventLabel("original_card")).toBe("Added a book from a card");
    expect(eventLabel("card_submitted")).toBe("Sent a card for approval");
    expect(eventLabel("card_submission_approved")).toBe("Approved a card");
    expect(eventLabel("card_submission_declined")).toBe("Declined a card");
    expect(eventLabel("card_submission_withdrawn")).toBe("Withdrew a card");
    expect(eventLabel("brand_new_thing")).toBe("Brand new thing");
    expect(eventLabel("")).toBe("Activity");
  });

  it("leaves out what wasn't recorded", () => {
    expect(activitySource({ event_type: "stream_start", client_name: "Lantern Android/1.15.3", ip_address: "10.0.0.5" })).toBe("Lantern Android · 10.0.0.5");
    expect(activitySource({ event_type: "stream_start", client_name: "Web", ip_address: "10.0.0.5" })).toBe("10.0.0.5");
    expect(activitySource({ event_type: "card_edit", client_name: "Web" })).toBe("Web browser");
    expect(activitySource({ event_type: "abs_import_done", client_name: null })).toBe("");
  });
});
