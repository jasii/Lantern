import { EPISODE_MAX, EPISODE_PAGE, episodeMeta, FILTER_OVER, FULL_MESSAGE, newestEpisodes, pickedText, type PodcastFeed } from "../lib/podcasts";
import { PickList } from "./PickList";

interface Props {
  feed: PodcastFeed;
  starting: boolean;
  /** Why the download did not start, or "". */
  problem: string;
  onGet: (episodeIds: string[]) => void;
  /** Ticked when the list appears. */
  initial?: string[];
}

/** A podcast's episodes with a check box each, and the bar that gets the ticked ones. */
export function EpisodeList({ feed, starting, problem, onGet, initial }: Props) {
  return (
    <PickList
      coverUrl={feed.coverUrl}
      title={feed.title}
      author={feed.author}
      items={feed.episodes.map((e) => ({ id: e.id, title: e.title, meta: episodeMeta(e) }))}
      quick={[5, 10].map((n) => ({ label: `Newest ${n}`, ids: [...newestEpisodes(feed.episodes, n)] }))}
      max={EPISODE_MAX}
      fullMessage={FULL_MESSAGE}
      label="Episodes"
      noun="episode"
      moreText={feed.more ? `Only the newest ${feed.episodes.length} episodes are listed.` : ""}
      page={EPISODE_PAGE}
      filterOver={FILTER_OVER}
      summary={(picked) => pickedText(feed.episodes, picked)}
      action="Get episodes"
      starting={starting}
      problem={problem}
      onGet={onGet}
      initial={initial}
    />
  );
}
