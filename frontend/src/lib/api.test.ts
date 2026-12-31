import { afterEach, describe, expect, it, vi } from "vitest";
import { getJson, httpErrorMessage } from "./api";
import { isNetworkError, NetworkError, OFFLINE_MESSAGE, safeFetch, UNREACHABLE_MESSAGE } from "../offline/reachability";

afterEach(() => vi.unstubAllGlobals());

describe("safeFetch", () => {
  it("turns a failed fetch into a plain NetworkError", async () => {
    vi.stubGlobal("navigator", { onLine: true });
    vi.stubGlobal("fetch", vi.fn().mockRejectedValue(new TypeError("Failed to fetch")));
    const err = await safeFetch("/api/x").catch((e) => e);
    expect(err).toBeInstanceOf(NetworkError);
    expect(err.message).toBe(UNREACHABLE_MESSAGE);
    expect(isNetworkError(err)).toBe(true);
  });

  it("says offline when the device has no network", async () => {
    vi.stubGlobal("navigator", { onLine: false });
    vi.stubGlobal("fetch", vi.fn().mockRejectedValue(new TypeError("Failed to fetch")));
    await expect(safeFetch("/api/x")).rejects.toThrow(OFFLINE_MESSAGE);
  });

  it("leaves an abort as an abort", async () => {
    const abort = new DOMException("The operation was aborted.", "AbortError");
    vi.stubGlobal("fetch", vi.fn().mockRejectedValue(abort));
    const err = await safeFetch("/api/x").catch((e) => e);
    expect(err).toBe(abort);
    expect(isNetworkError(err)).toBe(false);
  });
});

describe("httpErrorMessage", () => {
  it("uses the server's sentence when there is one", () => {
    expect(httpErrorMessage(400, { detail: "That PIN is too short." })).toBe("That PIN is too short.");
  });
  it.each([403, 404, 429, 500, 502, 418])("gives status %i a plain sentence without detail", (status) => {
    const text = httpErrorMessage(status, {});
    expect(text.length).toBeGreaterThan(10);
    expect(text).not.toMatch(/undefined|\[object/);
  });
  it("ignores a detail that is not text", () => {
    expect(httpErrorMessage(422, { detail: [{ msg: "x" }] })).toMatch(/not right/);
  });
});

describe("getJson", () => {
  it("throws the plain message for a failed answer with no body", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response("", { status: 500 })));
    await expect(getJson("/api/x")).rejects.toThrow(/problem/);
  });
});
