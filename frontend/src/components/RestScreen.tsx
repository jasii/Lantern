import { useEffect } from "react";
import { msUntilOpen, restCopy, type Rest } from "../lib/rest";

interface Props {
  rest: Rest;
  /** Called when the closing time passes, so listening can open without a reload. */
  onOpen: () => void;
  onSignOut: () => void;
}

/** Full-screen "Time to rest" view for a kid who may not listen right now. */
export function RestScreen({ rest, onOpen, onSignOut }: Props) {
  const { title, message } = restCopy(rest);

  useEffect(() => {
    // Timers over ~24 days overflow, and a sleeping tab can run late, so also check on return.
    const timer = window.setTimeout(onOpen, Math.min(msUntilOpen(rest) + 1000, 2 ** 31 - 1));
    const check = () => msUntilOpen(rest) === 0 && onOpen();
    document.addEventListener("visibilitychange", check);
    return () => {
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", check);
    };
  }, [rest, onOpen]);

  return (
    <main className="rest-screen" role="alert" aria-labelledby="rest-title">
      <div className="rest-sky" aria-hidden="true">
        <span className="rest-star s1">★</span>
        <span className="rest-star s2">✦</span>
        <span className="rest-star s3">★</span>
        <span className="rest-star s4">✦</span>
        <span className="rest-moon">🌙</span>
      </div>
      <h1 id="rest-title">{title}</h1>
      <p className="rest-message">{message}</p>
      <button type="button" className="back-btn rest-grownup" onClick={onSignOut}>
        Grown-up? Sign out
      </button>
    </main>
  );
}
