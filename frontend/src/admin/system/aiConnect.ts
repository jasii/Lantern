export const TOKEN_PLACEHOLDER = "<your token>";

export interface AiSnippets {
  claudeCode: string;
  antigravity: string;
  other: string;
}

export function mcpUrl(origin: string): string {
  return `${origin.replace(/\/+$/, "")}/mcp`;
}

export function buildAiSnippets(origin: string, token?: string): AiSnippets {
  const url = mcpUrl(origin);
  const auth = `Bearer ${token || TOKEN_PLACEHOLDER}`;
  return {
    claudeCode: `claude mcp add --transport http lantern ${url} --header "Authorization: ${auth}"`,
    antigravity: JSON.stringify({ mcpServers: { lantern: { serverUrl: url, headers: { Authorization: auth } } } }, null, 2),
    other: JSON.stringify({ mcpServers: { lantern: { type: "http", url, headers: { Authorization: auth } } } }, null, 2),
  };
}
