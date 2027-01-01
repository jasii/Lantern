import { beforeEach, describe, expect, it, vi } from "vitest";
import { api } from "../lib/api";
import { listSaved } from "./saved";
import { syncOffline } from "./sync";
import type { OfflineTracker } from "./tracker";

vi.mock("../lib/api", () => ({ api: vi.fn(), jsonBody: (method: string, body: unknown) => ({ method, body }) }));
vi.mock("./saved", () => ({ listSaved: vi.fn(), applyManifest: vi.fn() }));
vi.mock("./device", () => ({ deviceId: () => "web-1" }));

const tracker = { userId: "u:h", pending: () => [], done: async () => {}, setManifest: () => {} } as unknown as OfflineTracker;
const answer = { ok: true, json: async () => ({ manifest: { cards: [] } }) } as Response;

describe("saved books report", () => {
  beforeEach(() => {
    vi.mocked(api).mockReset().mockResolvedValue(answer);
    vi.mocked(listSaved).mockReset().mockResolvedValue([{ slug: "a" }] as never);
  });

  it("goes before the manifest, with the downloads under way", async () => {
    await syncOffline(tracker, undefined, () => ["b", "a"]);
    expect(vi.mocked(api).mock.calls.map((c) => c[0])).toEqual(["/api/offline/saved", "/api/offline/sync"]);
    expect(vi.mocked(api).mock.calls[0][1]).toEqual({ method: "PUT", body: { deviceId: "web-1", slugs: ["a", "b"] } });
    expect(listSaved).toHaveBeenCalledWith("u:h");
  });

  it("never stops the sync when it fails", async () => {
    vi.mocked(api).mockRejectedValueOnce(new Error("404"));
    expect(await syncOffline(tracker)).toEqual({ cards: [] });
  });

  it("sends nothing when the saved books cannot be read, so the old list stays", async () => {
    vi.mocked(listSaved).mockRejectedValue(new Error("no storage"));
    await syncOffline(tracker);
    expect(vi.mocked(api).mock.calls.map((c) => c[0])).toEqual(["/api/offline/sync"]);
  });
});
