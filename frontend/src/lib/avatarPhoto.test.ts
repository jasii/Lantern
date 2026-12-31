import { describe, expect, it } from "vitest";
import { AVATAR_MAX_BYTES, avatarPhotoProblem, childAvatarPhotoUrl } from "./avatarPhoto";

describe("avatarPhotoProblem", () => {
  it("accepts jpeg, png and webp within 5 MB", () => {
    for (const type of ["image/jpeg", "image/png", "image/webp"]) {
      expect(avatarPhotoProblem({ type, size: 1000 })).toBeNull();
    }
    expect(avatarPhotoProblem({ type: "image/png", size: AVATAR_MAX_BYTES })).toBeNull();
  });
  it("rejects other types", () => {
    expect(avatarPhotoProblem({ type: "image/gif", size: 1000 })).toMatch(/JPEG, PNG or WebP/);
    expect(avatarPhotoProblem({ type: "", size: 1000 })).not.toBeNull();
  });
  it("rejects files over 5 MB and empty files", () => {
    expect(avatarPhotoProblem({ type: "image/jpeg", size: AVATAR_MAX_BYTES + 1 })).toMatch(/5 MB/);
    expect(avatarPhotoProblem({ type: "image/jpeg", size: 0 })).not.toBeNull();
  });
});

describe("childAvatarPhotoUrl", () => {
  it("points at the child's photo", () => {
    expect(childAvatarPhotoUrl("k1")).toBe("/api/household/children/k1/avatar-photo");
  });
});
