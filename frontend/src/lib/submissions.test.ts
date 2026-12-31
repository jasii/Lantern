import { describe, expect, it } from "vitest";
import { reviewAudioUrl, senderText, statusText, submissionTitle } from "./submissions";

describe("sent and waiting cards", () => {
  it("names an untitled request", () => {
    expect(submissionTitle({ title: "" })).toBe("Original card");
    expect(submissionTitle({ title: "Frogs" })).toBe("Frogs");
  });

  it("says where one stands", () => {
    expect([statusText("waiting"), statusText("approved"), statusText("declined")]).toEqual(["Waiting for approval", "Added", "Not added"]);
  });

  it("says who sent it", () => {
    expect(senderText({ submittedBy: { id: "u", name: "Sam" }, household: { id: "h", name: "Smiths" } })).toBe("Sam, Smiths");
    expect(senderText({ submittedBy: null, household: null })).toBe("Unknown sender");
  });

  it("plays a track from the review route", () => {
    expect(reviewAudioUrl("a b", 2)).toBe("/api/admin/card-submissions/a%20b/tracks/2/audio");
  });
});
