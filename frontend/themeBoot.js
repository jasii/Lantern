/* Runs from <head> before the first paint, so the page never shows the wrong theme. The CSP allows no inline
 * scripts, so vite.config.ts emits this file into /static and links it from index.html. Keep it in step
 * with resolveTheme/parseChoice/THEME_COLORS in src/lib/theme.ts (theme.test.ts checks they agree). */
(function () {
  try {
    var store = window.localStorage;
    var appearance = store.getItem("lantern_appearance");
    var style = store.getItem("lantern_dark_style");
    var legacy = store.getItem("lantern_theme");
    var styles = ["dark", "night", "amoled"];
    if (styles.indexOf(style) < 0) style = null;
    var theme;
    if (appearance !== "system" && appearance !== "light" && appearance !== "dark") {
      if (legacy === "light") appearance = "light";
      else if (legacy === "dark" || legacy === "night" || legacy === "amoled") {
        appearance = "dark";
        style = style || legacy;
      } else appearance = "system";
    }
    style = style || "dark";
    var systemDark = !!(window.matchMedia && window.matchMedia("(prefers-color-scheme: dark)").matches);
    theme = appearance === "light" ? "light" : appearance === "dark" || systemDark ? style : "light";
    document.documentElement.setAttribute("data-theme", theme);
    var colors = { light: "#fff6e6", dark: "#141418", night: "#0e1433", amoled: "#000000" };
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", colors[theme]);
  } catch (e) {}
})();
