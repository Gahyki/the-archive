import { STATUS_MAX_AGE_SECONDS, type StatusResponse } from "../contract/status.js";
import { formatAgo, secondsSince } from "./format.js";

/** Never ask more often than this, whatever the answer says. */
export const MIN_STATUS_POLL_SECONDS = 15;
/** Ask this long after the answer goes stale, so the api has a new one by then. */
export const STATUS_POLL_SLACK_MS = 2000;

/**
 * How long to wait before asking /api/status again: until the answer is
 * maxAgeSeconds old, when the api checks the PC once for everyone. An answer
 * with the same checkedAt as the one before means this page asked early (its
 * clock is off), so it waits the full max age.
 */
export function statusPollDelayMs(status: StatusResponse | null, previousCheckedAt: string | null, nowMs: number): number {
  const maxAgeMs = (status?.maxAgeSeconds ?? STATUS_MAX_AGE_SECONDS) * 1000;
  const floorMs = MIN_STATUS_POLL_SECONDS * 1000;
  const checkedMs = status?.checkedAt ? Date.parse(status.checkedAt) : Number.NaN;
  if (Number.isNaN(checkedMs) || status?.checkedAt === previousCheckedAt) {
    return Math.max(floorMs, maxAgeMs);
  }
  const ageMs = Math.min(maxAgeMs, Math.max(0, nowMs - checkedMs));
  return Math.max(floorMs, maxAgeMs - ageMs + STATUS_POLL_SLACK_MS);
}

/** failed: the last /api/status call failed. signed-out: the api wants a sign-in first. */
export type StatusProblem = "failed" | "signed-out";

export type StatusView = {
  state: "loading" | "on" | "off" | "unknown" | "unavailable" | "signed-out";
  label: string;
  ago: string | null;
};

/** What the status chip says. */
export function describeStatus(status: StatusResponse | null, problem: StatusProblem | null, nowMs: number): StatusView {
  if (problem === "signed-out") {
    return { state: "signed-out", label: "Sign in to see your PC's status", ago: null };
  }
  if (!status) {
    return problem === "failed"
      ? { state: "unavailable", label: "PC status unavailable", ago: null }
      : { state: "loading", label: "Checking your PC…", ago: null };
  }
  const checked = status.checkedAt ? `checked ${formatAgo(secondsSince(status.checkedAt, nowMs))}` : null;
  const ago = problem === "failed" ? [checked, "couldn't refresh"].filter(Boolean).join(" · ") : checked;
  switch (status.state) {
    case "on":
      return { state: "on", label: "Your PC is on", ago };
    case "off":
      return { state: "off", label: "Your PC is off", ago };
    default:
      return { state: "unknown", label: "PC status not checked yet", ago };
  }
}
