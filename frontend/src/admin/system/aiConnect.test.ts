import { describe, expect, it } from "vitest";
import { buildAiSnippets, mcpUrl, TOKEN_PLACEHOLDER } from "./aiConnect";

describe("buildAiSnippets", () => {
  it("builds the Claude Code command with the token", () => {
    expect(buildAiSnippets("https://x.test", "abc").claudeCode).toBe(
      'claude mcp add --transport http lantern https://x.test/mcp --header "Authorization: Bearer abc"',
    );
  });

  it("uses a placeholder when there is no token", () => {
    const s = buildAiSnippets("https://x.test");
    expect(s.claudeCode).toContain(`Bearer ${TOKEN_PLACEHOLDER}`);
    expect(s.other).toContain(TOKEN_PLACEHOLDER);
  });

  it("uses serverUrl for Antigravity and type http plus url for others", () => {
    const s = buildAiSnippets("https://x.test/", "t");
    expect(JSON.parse(s.antigravity)).toEqual({ mcpServers: { lantern: { serverUrl: "https://x.test/mcp", headers: { Authorization: "Bearer t" } } } });
    expect(JSON.parse(s.other)).toEqual({ mcpServers: { lantern: { type: "http", url: "https://x.test/mcp", headers: { Authorization: "Bearer t" } } } });
  });

  it("trims trailing slashes from the origin", () => {
    expect(mcpUrl("http://a:1//")).toBe("http://a:1/mcp");
  });
});
