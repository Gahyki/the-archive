import { createContext, type ReactNode, useContext } from "react";
import { type StatusValue, useStatus } from "../hooks/useStatus.js";

const StatusContext = createContext<StatusValue>({ status: null, problem: null });

/** One status poller for the whole page, on only while signed in; the chip and the hints read it. */
export function StatusProvider({ enabled, children }: { enabled: boolean; children: ReactNode }) {
  const value = useStatus(enabled);
  return <StatusContext value={value}>{children}</StatusContext>;
}

export function usePcStatus(): StatusValue {
  return useContext(StatusContext);
}
