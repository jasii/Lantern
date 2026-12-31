import { EPISODE_PAGE, FILTER_OVER } from "../lib/podcasts";
import { availableIds, firstPicked, MORE_MESSAGE, pickedVideosText, VIDEO_MAX, videoMeta, type VideoListing } from "../lib/youtube";
import { PickList } from "./PickList";

interface Props {
  listing: VideoListing;
  starting: boolean;
  /** Why the download did not start, or "". */
  problem: string;
  onGet: (videoIds: string[]) => void;
}

/** The videos behind a link, a check box each, and the bar that gets the ticked ones. */
export function VideoList({ listing, starting, problem, onGet }: Props) {
  return (
    <PickList
      coverUrl={listing.coverUrl}
      title={listing.title}
      author={listing.author}
      items={listing.videos.map((v) => ({ id: v.id, title: v.title, meta: videoMeta(v), off: !v.available }))}
      quick={[{ label: "All", ids: availableIds(listing.videos) }]}
      max={VIDEO_MAX}
      fullMessage={`At most ${VIDEO_MAX} videos on a card.`}
      label="Videos"
      noun="video"
      moreText={listing.more ? MORE_MESSAGE : ""}
      page={EPISODE_PAGE}
      filterOver={FILTER_OVER}
      summary={(picked) => pickedVideosText(listing.videos, picked)}
      action="Get audio"
      starting={starting}
      problem={problem}
      onGet={onGet}
      initial={firstPicked(listing.videos)}
    />
  );
}
