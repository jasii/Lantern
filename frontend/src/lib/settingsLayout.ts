export const TIP_URL = "https://ko-fi.com/lololdev";

export interface SettingsContext {
  /** The signed-in account is a child (role "kid"). */
  kid: boolean;
  /** This browser shows the profile picker. */
  home: boolean;
  offlineSupported: boolean;
  /** The Lantern Recap can be turned on or off here. */
  recapAvailable: boolean;
  /** A dismissed Lantern Recap can be shown again. */
  recapRestorable: boolean;
  /** The account belongs to more than one household. */
  manyHouseholds: boolean;
  /** The account is in a household (needed to show profiles on this browser). */
  inHousehold: boolean;
}

export interface SettingsLayout {
  appearance: { scrollTitles: boolean };
  listening: { offline: boolean; recap: boolean; restoreRecap: boolean };
  device: { households: boolean; autoOpen: boolean; showProfiles: boolean; stopProfiles: boolean };
  /** The open source licenses page: never shown to a child. */
  licenses: boolean;
  /** The Ko-fi link: never shown to a child. */
  tip: boolean;
}

/** Which Settings rows each person sees. A child only gets appearance. A locked session has no Settings. */
export function settingsLayout(c: SettingsContext): SettingsLayout {
  const adult = !c.kid;
  return {
    appearance: { scrollTitles: adult },
    listening: { offline: adult && c.offlineSupported, recap: adult && c.recapAvailable, restoreRecap: adult && c.recapAvailable && c.recapRestorable },
    device: {
      households: adult && c.manyHouseholds,
      autoOpen: adult && c.home,
      showProfiles: adult && !c.home && c.inHousehold,
      stopProfiles: adult && c.home,
    },
    licenses: adult,
    tip: adult,
  };
}

export const hasListening = (l: SettingsLayout) => l.listening.offline || l.listening.recap;
export const hasDevice = (l: SettingsLayout) => Object.values(l.device).some(Boolean);
