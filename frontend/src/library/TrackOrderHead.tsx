/** The line above the tracks of a card that can be rearranged: locked until asked, so a scroll never moves a row. */
export function TrackOrderHead({ unlocked, changed, onToggle, onReset }: { unlocked: boolean; changed: boolean; onToggle: () => void; onReset: () => void }) {
  return (
    <div className="info-order">
      <svg viewBox="0 0 24 24" width={20} height={20} fill="none" stroke="currentColor" strokeWidth={2} strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <rect x="5" y="11" width="14" height="10" rx="2" />
        <path d={unlocked ? "M8 11V7a4 4 0 0 1 7.5-2" : "M8 11V7a4 4 0 0 1 8 0v4"} />
      </svg>
      <span className="info-order-name">Track order</span>
      {changed && <button type="button" className="adm-link" onClick={onReset}>Reset order</button>}
      <button type="button" className="back-btn" onClick={onToggle}>{unlocked ? "Lock" : "Unlock"}</button>
      {(unlocked || changed) && <p className="cc-hint">{changed ? "Pictures that show a number are updated when you save" : "Drag the handles to change the order"}</p>}
    </div>
  );
}
