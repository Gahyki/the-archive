import { useEffect, useState } from "react";
import type { StatusResponse } from "../contract/status.js";
import { api } from "../api/instance.js";
import { isAbortError, RequestError } from "../lib/requestError.js";
import { type StatusProblem, statusPollDelayMs } from "../lib/statusPoll.js";

export type StatusValue = { status: StatusResponse | null; problem: StatusProblem | null };

const NOTHING: StatusValue = { status: null, problem: null };

/**
 * Asks /api/status while enabled (signed in): on load, then when the answer
 * goes stale, and not at all while the page is hidden. A 401 or 403 stops the
 * asking. The api checks the PC at most once a minute for everyone.
 */
export function useStatus(enabled: boolean): StatusValue {
  const [value, setValue] = useState<StatusValue>(NOTHING);

  useEffect(() => {
    if (!enabled) {
      return;
    }
    let timer: ReturnType<typeof setTimeout> | undefined;
    let controller: AbortController | null = null;
    let last: StatusResponse | null = null;
    let dueMs = 0;
    let stopped = false;

    const schedule = (ms: number) => {
      clearTimeout(timer);
      dueMs = Date.now() + ms;
      timer = setTimeout(() => void poll(), ms);
    };
    const poll = async () => {
      if (document.hidden || stopped) {
        return;
      }
      controller?.abort();
      controller = new AbortController();
      const previous = last;
      try {
        last = await api.status(controller.signal);
        setValue({ status: last, problem: null });
      } catch (error) {
        if (isAbortError(error)) {
          return;
        }
        if (error instanceof RequestError && error.source === "api" && (error.status === 401 || error.status === 403)) {
          stopped = true;
          setValue({ status: null, problem: "signed-out" });
          return;
        }
        setValue({ status: last, problem: "failed" });
      }
      if (!stopped) {
        schedule(statusPollDelayMs(last, previous?.checkedAt ?? null, Date.now()));
      }
    };
    // A poll that comes due while hidden does nothing (see poll); showing the page asks if one is due.
    const onVisibility = () => {
      if (!document.hidden && !stopped) {
        schedule(Math.max(0, dueMs - Date.now()));
      }
    };

    document.addEventListener("visibilitychange", onVisibility);
    void poll();
    return () => {
      stopped = true;
      clearTimeout(timer);
      controller?.abort();
      document.removeEventListener("visibilitychange", onVisibility);
      setValue(NOTHING);
    };
  }, [enabled]);

  return enabled ? value : NOTHING;
}
