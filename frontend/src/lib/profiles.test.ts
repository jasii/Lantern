import { afterEach, describe, expect, it, vi } from "vitest";
import { getAutoProfile, orderProfiles, pinFailureText, retryAfterText, roleLabel, setAutoProfile, setProfilesOff, showProfilesByDefault, signInFailureText } from "./profiles";

afterEach(() => vi.unstubAllGlobals());

describe("orderProfiles", () => {
  it("puts adults first, then children, each by name", () => {
    const list = [
      { username: "zoe", role: "kid" as const },
      { username: "Ben", role: "parent" as const },
      { username: "amy", role: "kid" as const },
      { username: "Ana", role: "owner" as const },
    ];
    expect(orderProfiles(list).map((p) => p.username)).toEqual(["Ana", "Ben", "amy", "zoe"]);
  });
  it("does not change the input", () => {
    const list = [{ username: "b", role: "kid" as const }, { username: "a", role: "owner" as const }];
    orderProfiles(list);
    expect(list[0].username).toBe("b");
  });
});

describe("retryAfterText", () => {
  it("rounds seconds up to whole minutes", () => {
    expect(retryAfterText("1")).toBe("Try again in 1 min");
    expect(retryAfterText("60")).toBe("Try again in 1 min");
    expect(retryAfterText("61")).toBe("Try again in 2 min");
    expect(retryAfterText("300")).toBe("Try again in 5 min");
  });
  it("copes with a missing or bad header", () => {
    expect(retryAfterText(null)).toBe("Try again in a little while");
    expect(retryAfterText("soon")).toBe("Try again in a little while");
    expect(retryAfterText("0")).toBe("Try again in a little while");
  });
});

describe("pinFailureText", () => {
  it("shows the server's 403 detail", () => {
    expect(pinFailureText(403, "Incorrect PIN", null)).toBe("Incorrect PIN");
  });
  it("adds the wait on a 429", () => {
    expect(pinFailureText(429, "Too many attempts", "120")).toBe("Too many tries. Try again in 2 min");
  });
  it("falls back when there is no detail", () => {
    expect(pinFailureText(403, undefined, null)).toBe("Incorrect PIN");
    expect(pinFailureText(500, undefined, null)).toBe("Couldn't do that. Try again.");
  });
});

describe("signInFailureText", () => {
  it("says how long to wait after too many tries", () => {
    expect(signInFailureText(429, "Too many attempts", "60")).toMatch(/^Too many tries\. /);
  });
  it("explains a request that was too big or not valid", () => {
    expect(signInFailureText(413, undefined, null)).toMatch(/too long/);
    expect(signInFailureText(422, [{ msg: "x" }], null)).toMatch(/Check your name and password/);
    expect(signInFailureText(400, undefined, null)).toMatch(/Check your name and password/);
  });
  it("keeps the server's words for a refused child and a plain wrong password otherwise", () => {
    expect(signInFailureText(403, "Ask a parent.", null)).toBe("Ask a parent.");
    expect(signInFailureText(401, undefined, null)).toBe("Invalid username or password");
  });
  it("names a server fault", () => {
    expect(signInFailureText(502, undefined, null)).toMatch(/problem/);
  });
});

describe("roleLabel", () => {
  it("names the roles", () => {
    expect(roleLabel("owner")).toBe("Owner");
    expect(roleLabel("parent")).toBe("Parent");
    expect(roleLabel("kid")).toBe("Child");
  });
});

describe("auto profile", () => {
  function memory() {
    const data = new Map<string, string>();
    vi.stubGlobal("localStorage", {
      getItem: (k: string) => data.get(k) ?? null,
      setItem: (k: string, v: string) => void data.set(k, v),
      removeItem: (k: string) => void data.delete(k),
    });
    return data;
  }
  it("saves, reads and clears one profile under lantern.autoProfile", () => {
    const data = memory();
    expect(getAutoProfile()).toBeNull();
    setAutoProfile("u1");
    expect(data.get("lantern.autoProfile")).toBe("u1");
    expect(getAutoProfile()).toBe("u1");
    setAutoProfile(null);
    expect(getAutoProfile()).toBeNull();
  });
  it("survives storage that throws", () => {
    vi.stubGlobal("localStorage", {
      getItem: () => { throw new Error("off"); },
      setItem: () => { throw new Error("off"); },
      removeItem: () => { throw new Error("off"); },
    });
    expect(getAutoProfile()).toBeNull();
    expect(() => setAutoProfile("u1")).not.toThrow();
  });
});

describe("showProfilesByDefault", () => {
  const setup = (profilesStatus: number) => {
    const store = new Map<string, string>();
    vi.stubGlobal("localStorage", {
      getItem: (k: string) => store.get(k) ?? null,
      setItem: (k: string, v: string) => void store.set(k, v),
      removeItem: (k: string) => void store.delete(k),
    });
    const fetched = vi.fn(async (url: string) => new Response("{}", { status: url === "/api/auth/profiles" ? profilesStatus : 200 }));
    vi.stubGlobal("fetch", fetched);
    return () => fetched.mock.calls.some(([url]) => url === "/api/auth/family-device");
  };

  it("turns profiles on for a browser that has none", async () => {
    const turnedOn = setup(401);
    await showProfilesByDefault();
    expect(turnedOn()).toBe(true);
  });
  it("leaves a home browser alone, and one it can't be sure about", async () => {
    for (const status of [200, 500]) {
      const turnedOn = setup(status);
      await showProfilesByDefault();
      expect(turnedOn()).toBe(false);
    }
  });
  it("respects Stop showing profiles here until they are turned on again", async () => {
    const turnedOn = setup(401);
    setProfilesOff(true);
    await showProfilesByDefault();
    expect(turnedOn()).toBe(false);
    setProfilesOff(false);
    await showProfilesByDefault();
    expect(turnedOn()).toBe(true);
  });
  it("never throws when the server can't be reached", async () => {
    setup(401);
    vi.stubGlobal("fetch", vi.fn(async () => { throw new TypeError("offline"); }));
    await expect(showProfilesByDefault()).resolves.toBeUndefined();
  });
});
