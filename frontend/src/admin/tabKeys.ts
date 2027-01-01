/** Index of the tab to focus after a key press in a tablist, or null if the key does nothing. */
export function nextTab(key: string, index: number, total: number): number | null {
  if (!total) return null;
  switch (key) {
    case "ArrowRight":
      return (index + 1) % total;
    case "ArrowLeft":
      return (index - 1 + total) % total;
    case "Home":
      return 0;
    case "End":
      return total - 1;
    default:
      return null;
  }
}
