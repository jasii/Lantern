import { readFileSync } from "node:fs";
import react from "@vitejs/plugin-react";
import { defineConfig, type Plugin } from "vite";

const backend = process.env.BACKEND_URL ?? "http://localhost:8000";

/**
 * The server's CSP allows no inline scripts, so the code that sets the theme before the first paint is a
 * separate file: emitted into /static with a content hash (the service worker caches /static by name) and
 * linked as a blocking script at the end of <head>. In dev, main.tsx sets the theme instead.
 */
function themeBoot(): Plugin {
  let ref = "";
  return {
    name: "lantern-theme-boot",
    apply: "build",
    buildStart() {
      ref = this.emitFile({ type: "asset", name: "theme-boot.js", source: readFileSync("themeBoot.js", "utf8") });
    },
    transformIndexHtml: {
      order: "post",
      handler(html) {
        const src = `/${this.getFileName(ref)}`;
        // At the end of <head>, so the theme-color tag above it exists; still before the body is painted.
        return html.replace("</head>", `  <script src="${src}"></script>\n</head>`);
      },
    },
  };
}

export default defineConfig({
  plugins: [react(), themeBoot()],
  // "/assets" is already the backend's icon folder, so bundles go to "/static".
  build: { assetsDir: "static" },
  server: { proxy: { "/api": backend, "/assets": backend } },
});
