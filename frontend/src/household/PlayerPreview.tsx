import type { PlayerLayout } from "../lib/playerLayout";
import type { Card } from "../lib/types";
import { LayoutContext } from "../player/layoutContext";
import { PreviewPlayer } from "../player/PlayerContext";
import { PlayerPanel } from "../player/PlayerPanel";
import { TrackList } from "../player/TrackList";

// A pixel moon, like the small pictures on real tracks.
const MOON = `data:image/svg+xml,${encodeURIComponent('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 12 12" shape-rendering="crispEdges"><path fill="#ffd34d" d="M4 1h1v1h-1zM5 1h1v1h-1zM6 1h1v1h-1zM7 1h1v1h-1zM3 2h1v1h-1zM4 2h1v1h-1zM5 2h1v1h-1zM2 3h1v1h-1zM3 3h1v1h-1zM4 3h1v1h-1zM2 4h1v1h-1zM3 4h1v1h-1zM4 4h1v1h-1zM2 5h1v1h-1zM3 5h1v1h-1zM4 5h1v1h-1zM2 6h1v1h-1zM3 6h1v1h-1zM4 6h1v1h-1zM10 6h1v1h-1zM3 7h1v1h-1zM4 7h1v1h-1zM5 7h1v1h-1zM9 7h1v1h-1zM10 7h1v1h-1zM3 8h1v1h-1zM4 8h1v1h-1zM5 8h1v1h-1zM6 8h1v1h-1zM7 8h1v1h-1zM8 8h1v1h-1zM9 8h1v1h-1zM10 8h1v1h-1zM4 9h1v1h-1zM5 9h1v1h-1zM6 9h1v1h-1zM7 9h1v1h-1zM8 9h1v1h-1zM9 9h1v1h-1z"/></svg>')}`;

const SAMPLE: Card = {
  slug: "layout-preview",
  archiveName: "",
  archiveSize: 0,
  downloadUrl: "",
  // Stories are the cards with a speed control.
  card: { Title: "The Sleepy Fox", Category: "stories" },
  tracks: ["Into the woods", "The old oak", "Home again"].map((title, i) => ({ num: i + 1, title, duration: 184 + i * 37, audioUrl: "", iconUrl: MOON })),
};

/** The real player's controls in small, as `layout` would show them. Only a picture: nothing in it can be pressed or read out. */
export function PlayerPreview({ layout }: { layout: PlayerLayout }) {
  return (
    <div className="pl-preview" aria-hidden="true" inert>
      <span className="pl-preview-label">Preview</span>
      <LayoutContext.Provider value={layout}>
        <PreviewPlayer card={SAMPLE} index={1} startAt={84}>
          <div className="pl-preview-screen">
            <PlayerPanel card={SAMPLE} index={1} />
            {layout.showTrackList && <TrackList card={SAMPLE} />}
          </div>
        </PreviewPlayer>
      </LayoutContext.Provider>
    </div>
  );
}
