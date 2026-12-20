import { useNow } from "../hooks/useNow.js";
import { describeStatus } from "../lib/statusPoll.js";
import { usePcStatus } from "./StatusProvider.js";

const DOT: Record<string, string> = {
  on: "bg-emerald-400",
  off: "bg-rose-400",
  unknown: "bg-white/30",
  loading: "bg-white/30 animate-pulse",
  unavailable: "bg-amber-300",
  "signed-out": "bg-white/30",
};

/** "Your PC is on · checked 12 s ago". Only the state is a live region, so the ticking age isn't read out. */
export function StatusChip() {
  const { status, problem } = usePcStatus();
  const now = useNow(1000);
  const view = describeStatus(status, problem, now);
  return (
    <div
      data-pc-state={view.state}
      className="flex min-w-0 items-center gap-2 rounded-full border border-white/10 px-3 py-1.5 text-xs text-white/75"
    >
      <span aria-hidden="true" className={`size-2 shrink-0 rounded-full ${DOT[view.state] ?? DOT.unknown}`} />
      <span role="status" className="whitespace-nowrap">
        {view.label}
      </span>
      {view.ago ? <span className="truncate text-white/55">· {view.ago}</span> : null}
    </div>
  );
}
