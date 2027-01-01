import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { aiFor, fetchAiStatus, type Ai, type AiFeature, type AiStatus } from "../lib/ai";

interface Value {
  /** Only the server admin has AI tools. */
  admin: boolean;
  status: AiStatus | null | "unknown";
  /** Asks again, after the settings changed. */
  reload: () => void;
}

export const AiContext = createContext<Value>({ admin: false, status: null, reload: () => {} });

/** Knows which AI features are set up. Asks the server only for the server admin. */
export function AiProvider({ admin, children }: { admin: boolean; children: ReactNode }) {
  const [status, setStatus] = useState<Value["status"]>(null);
  const latest = useRef(0);
  const reload = useCallback(() => {
    const ticket = ++latest.current;
    const put = (next: Value["status"]) => ticket === latest.current && setStatus(next);
    fetchAiStatus().then(put, () => put("unknown"));
  }, []);
  useEffect(() => {
    if (admin) reload();
  }, [admin, reload]);
  const value = useMemo(() => ({ admin, status, reload }), [admin, status, reload]);
  return <AiContext.Provider value={value}>{children}</AiContext.Provider>;
}

export function useAi(feature: AiFeature): Ai {
  const { admin, status } = useContext(AiContext);
  return aiFor(feature, admin, status);
}

export const useAiReload = () => useContext(AiContext).reload;

/** A link to the settings that set an AI feature up. */
export function AiSetupLink({ ai, children }: { ai: Ai; children?: ReactNode }) {
  return (
    <a
      className="ai-setup"
      href={`#/admin/system/${ai.section}`}
      title={ai.problem || undefined}
      // A dialog would stay on top of the settings.
      onClick={() => document.querySelectorAll<HTMLDialogElement>("dialog[open]").forEach((d) => d.close())}
    >
      {children ?? (ai.problem ? "Fix AI setup" : "Set up AI")}
    </a>
  );
}

interface ButtonProps {
  feature: AiFeature;
  disabled?: boolean;
  onClick: () => void;
  children: ReactNode;
}

/** A button for something the AI does: nothing for people without AI, grayed out with a setup link until it is set up. */
export function AiButton({ feature, disabled = false, onClick, children }: ButtonProps) {
  const ai = useAi(feature);
  if (ai.state === "none") return null;
  return (
    <span className="ai-action">
      <button type="button" className="back-btn" disabled={disabled || ai.state !== "ready"} onClick={onClick}>{children}</button>
      {ai.state === "off" && <AiSetupLink ai={ai} />}
    </span>
  );
}
