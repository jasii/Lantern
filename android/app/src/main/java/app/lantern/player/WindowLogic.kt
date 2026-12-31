package app.lantern.player

/** A window that is wider than it is tall and under 480dp high: a phone on its side. */
fun isShortWindow(widthDp: Int, heightDp: Int): Boolean = widthDp > heightDp && heightDp < SHORT_WINDOW_HEIGHT_DP

/** Width from which a window counts as a tablet (Material's expanded width class begins at 840dp). */
const val WIDE_WINDOW_WIDTH_DP = 840

private const val SHORT_WINDOW_HEIGHT_DP = 480

/** The player shows two panes (artwork, then controls and tracks) in a short window or a wide one. */
fun useSplitPlayer(widthDp: Int, heightDp: Int): Boolean = isShortWindow(widthDp, heightDp) || widthDp >= WIDE_WINDOW_WIDTH_DP
