import { describe, expect, it } from "vitest";
import source from "../../public/sw.js?raw";

// public/sw.js is a plain script; load its pure helpers the way a worker would see them.
interface Helpers {
  classify: (method: string, pathname: string, mode: string, hasRange: boolean) => string | null;
  parseRange: (header: string | null, size: number) => { start: number; end: number } | "unsatisfiable" | null;
  sliceResponse: (range: string | null, blob: Blob, type: string) => Response;
  staleCaches: (names: string[], version: string) => string[];
  overflow: (keys: string[], max: number) => string[];
  serverFailed: (res: { status: number }) => boolean;
}
const mod: { exports: Partial<Helpers> } = { exports: {} };
new Function("module", source)(mod);
const sw = mod.exports as Helpers;

describe("sw range slicing", () => {
  it("parses ranges", () => {
    expect(sw.parseRange("bytes=0-99", 1000)).toEqual({ start: 0, end: 99 });
    expect(sw.parseRange("bytes=500-", 1000)).toEqual({ start: 500, end: 999 });
    expect(sw.parseRange("bytes=-100", 1000)).toEqual({ start: 900, end: 999 });
    expect(sw.parseRange("bytes=900-5000", 1000)).toEqual({ start: 900, end: 999 });
    expect(sw.parseRange("bytes=1000-", 1000)).toBe("unsatisfiable");
    expect(sw.parseRange("bytes=50-10", 1000)).toBe("unsatisfiable");
    expect(sw.parseRange(null, 1000)).toBeNull();
    expect(sw.parseRange("items=0-1", 1000)).toBeNull();
    expect(sw.parseRange("bytes=0-0", 0)).toBe("unsatisfiable");
  });

  it("builds a 206 from the stored blob", async () => {
    const blob = new Blob([new Uint8Array(Array.from({ length: 100 }, (_, i) => i))]);
    const res = sw.sliceResponse("bytes=10-19", blob, "audio/mpeg");
    expect(res.status).toBe(206);
    expect(res.headers.get("Content-Range")).toBe("bytes 10-19/100");
    expect(res.headers.get("Content-Length")).toBe("10");
    expect([...new Uint8Array(await res.arrayBuffer())]).toEqual([10, 11, 12, 13, 14, 15, 16, 17, 18, 19]);
  });

  it("answers a whole request with 200 and a bad range with 416", async () => {
    const blob = new Blob([new Uint8Array(10)]);
    const whole = sw.sliceResponse(null, blob, "audio/mpeg");
    expect(whole.status).toBe(200);
    expect(whole.headers.get("Accept-Ranges")).toBe("bytes");
    const bad = sw.sliceResponse("bytes=50-", blob, "audio/mpeg");
    expect(bad.status).toBe(416);
    expect(bad.headers.get("Content-Range")).toBe("bytes */10");
  });
});

describe("sw routing and clean-up", () => {
  it("picks a strategy per request", () => {
    expect(sw.classify("GET", "/api/audio/ab/1", "no-cors", true)).toBe("audio");
    expect(sw.classify("GET", "/api/library", "cors", false)).toBe("library");
    expect(sw.classify("GET", "/api/auth/me", "cors", false)).toBeNull();
    expect(sw.classify("GET", "/api/offline/manifest", "cors", false)).toBeNull();
    expect(sw.classify("POST", "/api/library", "cors", false)).toBeNull();
    expect(sw.classify("GET", "/cache/ab/cover.jpg", "no-cors", false)).toBe("cover");
    expect(sw.classify("GET", "/api/thumbnails/cards/ab", "no-cors", false)).toBe("cover");
    expect(sw.classify("GET", "/api/card-art/ab-1234.jpg", "no-cors", false)).toBe("cover");
    expect(sw.classify("GET", "/api/collection-art/c1-1234.jpg", "no-cors", false)).toBe("cover");
    expect(sw.classify("GET", "/static/index-abc.js", "cors", false)).toBe("static");
    expect(sw.classify("GET", "/", "navigate", false)).toBe("shell");
    expect(sw.classify("GET", "/invite/xyz", "navigate", false)).toBe("shell");
    expect(sw.classify("GET", "/app-debug.apk", "navigate", false)).toBeNull();
  });

  it("deletes only stale versions, never saved books", () => {
    const names = ["lantern-shell-v1", "lantern-shell-v0", "lantern-covers-v1-u1", "lantern-covers-v0-u1", "lantern-api-v0-u2", "lantern-saved-u1", "lantern-meta", "other"];
    expect(sw.staleCaches(names, "v1")).toEqual(["lantern-shell-v0", "lantern-covers-v0-u1", "lantern-api-v0-u2"]);
  });

  it("trims the oldest entries over the cap", () => {
    expect(sw.overflow(["a", "b", "c", "d"], 3)).toEqual(["a"]);
    expect(sw.overflow(["a"], 3)).toEqual([]);
  });

  it("falls back to a saved copy only when the server failed, never on a refusal", () => {
    expect(sw.serverFailed({ status: 502 })).toBe(true);
    expect(sw.serverFailed({ status: 500 })).toBe(true);
    expect(sw.serverFailed({ status: 403 })).toBe(false);
    expect(sw.serverFailed({ status: 404 })).toBe(false);
    expect(sw.serverFailed({ status: 206 })).toBe(false);
  });
});
