import { useEffect, useState, type ReactNode } from "react";
import { Panel } from "../admin/bits";
import { ArchiveDownloadIcon, CoffeeIcon, LicensesIcon, LockIcon, ProfileIcon, ScrollTitlesIcon, SignOutIcon, StarIcon } from "../components/Icons";
import { PinModal } from "../components/PinModal";
import { api, jsonBody } from "../lib/api";
import { getAutoProfile, pinFailureText, setAutoProfile, setProfilesOff } from "../lib/profiles";
import { setScrollTitles, useScrollTitles, useScrollTitlesOffByDevice } from "../lib/scrollTitles";
import { APPEARANCE_NAMES, APPEARANCES, applyChoice, DARK_STYLES, savedChoice, THEME_NAMES } from "../lib/theme";
import type { User } from "../lib/types";
import { hasDevice, hasListening, settingsLayout, TIP_URL } from "../lib/settingsLayout";
import { useOfflineState } from "../offline/OfflineContext";
import { SavedDialog } from "../offline/SavedDialog";
import type { Recap } from "../recap/useRecap";
import { NetworkError, safeFetch } from "../offline/reachability";
import { ChangePassword } from "./ChangePassword";
import { LicensesDialog } from "./LicensesDialog";

function ToggleRow({ icon, checked, onChange, hint, children }: { icon: ReactNode; checked: boolean; onChange: () => void; hint?: string; children: ReactNode }) {
  return (
    <button type="button" className="settings-row" role="switch" aria-checked={checked} onClick={onChange}>
      {icon}
      <span className="settings-text">
        {children}
        {hint && <span className="summary-hint">{hint}</span>}
      </span>
      <span className="toggle-track" aria-hidden="true" />
    </button>
  );
}

interface Props {
  user: User;
  /** This browser is a home device that shows the profile picker. */
  home: boolean;
  setHome: (home: boolean) => void;
  recap: Recap;
  onSignOut: () => void;
}

/** What a person sets for themselves and for this browser. Opened from the account menu. */
export default function SettingsView({ user, home, setHome, recap, onSignOut }: Props) {
  const [choice, setChoice] = useState(savedChoice);
  const scrollTitles = useScrollTitles();
  const scrollOffByDevice = useScrollTitlesOffByDevice();
  const [marking, setMarking] = useState(false);
  const [notice, setNotice] = useState("");
  const [savedOpen, setSavedOpen] = useState(false);
  const [licensesOpen, setLicensesOpen] = useState(false);
  const offlineState = useOfflineState();
  const [autoId, setAutoId] = useState(getAutoProfile);

  // A new account starts from a clean page: no player or library left over from the last person.
  const reload = () => window.location.reload();
  const households = user.households ?? [];

  /** Returns an error message, or null when this browser now shows profiles. */
  const markHome = async (pin?: string): Promise<string | null> => {
    const res = await safeFetch("/api/auth/family-device", { credentials: "same-origin", ...jsonBody("POST", pin ? { pin } : {}) });
    if (res.ok) {
      setProfilesOff(false);
      setHome(true);
      return null;
    }
    const detail = (await res.json().catch(() => ({}))).detail;
    return pinFailureText(res.status, detail, res.headers.get("Retry-After"));
  };

  // Tried without a PIN first (a fresh password sign-in needs none); a 403 asks for it.
  const showProfiles = async () => {
    setNotice("");
    try {
      const res = await safeFetch("/api/auth/family-device", { credentials: "same-origin", ...jsonBody("POST", {}) });
      if (res.ok) {
        setProfilesOff(false);
        setHome(true);
      } else if (res.status === 403) setMarking(true);
      else setNotice(pinFailureText(res.status, (await res.json().catch(() => ({}))).detail, res.headers.get("Retry-After")));
    } catch (err) {
      setNotice((err as Error).message);
    }
  };

  const stopShowingProfiles = async () => {
    setNotice("");
    try {
      // Any adult of the household may take this browser off the picker.
      const res = await api("/api/auth/family-device", { method: "DELETE" });
      if (!res.ok) throw new Error("refused");
      setProfilesOff(true);
      setAutoProfile(null);
      setAutoId(null);
      setHome(false);
    } catch (err) {
      setNotice(err instanceof NetworkError ? err.message : "Couldn't turn that off. Try again.");
    }
  };

  const switchHousehold = async (id: string) => {
    try {
      const res = await api("/api/auth/household", jsonBody("POST", { id }));
      if (res.ok) reload();
      else setNotice((await res.json().catch(() => ({}))).detail || "Couldn't switch family. Try again.");
    } catch (err) {
      setNotice((err as Error).message);
    }
  };

  const toggleAuto = (on: boolean) => {
    setAutoProfile(on ? user.id : null);
    setAutoId(on ? user.id : null);
  };

  const { status, refresh: refreshRecap } = recap;
  // The server admin may have turned the Recap on or off since the page loaded.
  useEffect(() => void refreshRecap(), [refreshRecap]);
  const recapOn = status ? status.enabled : true;
  const layout = settingsLayout({
    kid: user.role === "kid",
    home,
    offlineSupported: offlineState.supported,
    recapAvailable: !!status?.available,
    recapRestorable: !!(status && status.inSeason && status.enabled && status.eligible && status.dismissed),
    manyHouseholds: households.length > 1,
    inHousehold: !!user.household,
  });

  return (
    <div className="adm-grid settings">
      <div className="adm-stack">
        <Panel title="Appearance">
          <div className="theme-switch" role="group" aria-label="Appearance">
            {APPEARANCES.map((a) => (
              <button
                key={a}
                type="button"
                aria-pressed={a === choice.appearance}
                onClick={() => {
                  const next = { ...choice, appearance: a };
                  applyChoice(next);
                  setChoice(next);
                }}
              >
                <span className={`theme-swatch theme-swatch-${a}`} aria-hidden="true" />
                {APPEARANCE_NAMES[a]}
              </button>
            ))}
          </div>
          <p className="theme-switch-label" id="dark-style-label">Dark style</p>
          <div className="theme-switch" role="group" aria-labelledby="dark-style-label">
            {DARK_STYLES.map((d) => (
              <button
                key={d}
                type="button"
                aria-pressed={d === choice.darkStyle}
                onClick={() => {
                  const next = { ...choice, darkStyle: d };
                  applyChoice(next);
                  setChoice(next);
                }}
              >
                <span className={`theme-swatch theme-swatch-${d}`} aria-hidden="true" />
                {THEME_NAMES[d]}
              </button>
            ))}
          </div>
          <ToggleRow icon={<ScrollTitlesIcon />} checked={scrollTitles} onChange={() => setScrollTitles(!scrollTitles)} hint={scrollOffByDevice ? "Your device has animations turned off. Tap to scroll anyway." : undefined}>
            Scrolling titles
          </ToggleRow>
        </Panel>
        {hasListening(layout) && (
          <Panel title="Listening">
            {layout.listening.offline && (
              <button type="button" className="settings-row" onClick={() => setSavedOpen(true)}>
                <ArchiveDownloadIcon />
                <span className="settings-text">Saved for offline{offlineState.saved.length > 0 ? ` (${offlineState.saved.length})` : ""}</span>
              </button>
            )}
            {layout.listening.restoreRecap && (
              <button type="button" className="settings-row" onClick={recap.restore}>
                <StarIcon />
                <span className="settings-text">Show Lantern Recap</span>
              </button>
            )}
            {layout.listening.recap && (
              <ToggleRow icon={<StarIcon outline />} checked={recapOn} onChange={recap.toggleEnabled}>
                Lantern Recap
              </ToggleRow>
            )}
          </Panel>
        )}
        {hasDevice(layout) && (
          <Panel title="This device">
            {layout.device.households && (
              <div className="theme-switch household-switch" role="group" aria-label="Family">
                {households.map((h) => (
                  <button key={h.id} type="button" aria-pressed={h.id === user.household?.id} onClick={() => h.id !== user.household?.id && switchHousehold(h.id)}>
                    {h.name}
                  </button>
                ))}
              </div>
            )}
            {layout.device.autoOpen && (
              <ToggleRow icon={<ProfileIcon />} checked={autoId === user.id} onChange={() => toggleAuto(autoId !== user.id)}>
                Open this profile automatically
              </ToggleRow>
            )}
            {layout.device.showProfiles && (
              <button type="button" className="settings-row" onClick={showProfiles}>
                <LockIcon open />
                <span className="settings-text">
                  Show profiles on this browser
                  <span className="summary-hint">Everyone in the family picks their own name here.</span>
                </span>
              </button>
            )}
            {layout.device.stopProfiles && (
              <button type="button" className="settings-row" onClick={stopShowingProfiles}>
                <LockIcon />
                <span className="settings-text">Stop showing profiles here</span>
              </button>
            )}
            {notice && <p className="form-error" role="alert">{notice}</p>}
          </Panel>
        )}
      </div>
      <div className="adm-stack">
        <Panel title="Account">
          {user.role !== "kid" && <ChangePassword username={user.username} />}
          <button type="button" className="settings-row" onClick={onSignOut}>
            <SignOutIcon />
            <span className="settings-text">Sign out</span>
          </button>
        </Panel>
        {layout.tip && (
          <Panel title="Support Lantern" className="support-panel">
            <p>Hello! I started Lantern for my own toddler, and I'm so glad your family is using it too. If you'd like to say thanks, you can leave a tip on Ko-fi.</p>
            <a className="primary-btn" href={TIP_URL} target="_blank" rel="noopener noreferrer" aria-label="Buy me a coffee, opens Ko-fi in a new tab">
              <CoffeeIcon />
              Buy me a coffee
            </a>
          </Panel>
        )}
        {layout.licenses && (
          <Panel title="About Lantern">
            <button type="button" className="settings-row" onClick={() => setLicensesOpen(true)}>
              <LicensesIcon />
              <span className="settings-text">
                Open source licenses
                <span className="summary-hint">The projects Lantern is built with</span>
              </span>
            </button>
          </Panel>
        )}
      </div>
      {savedOpen && <SavedDialog onClose={() => setSavedOpen(false)} />}
      {licensesOpen && <LicensesDialog onClose={() => setLicensesOpen(false)} />}
      {marking && (
        <PinModal
          title="Show profiles on this browser"
          hint="Everyone in the family will pick their own name here. Enter your PIN to allow it."
          submitLabel="Show profiles"
          canUseBiometrics={false}
          verify={(pin) => markHome(pin)}
          onClose={() => setMarking(false)}
          onUnlocked={() => setMarking(false)}
        />
      )}
    </div>
  );
}
