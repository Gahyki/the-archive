import { useCallback, useEffect, useState } from "react";
import { readViewState, type ViewState, viewStateSearch } from "../lib/viewState.js";

/**
 * A history entry this page pushed for something that covers the page (the
 * phone details, the viewer), so Back closes it and closing it goes back.
 */
export type HistoryMark = "details" | "viewer";

function markOf(state: unknown): HistoryMark | null {
  const mark = (state as { archiveMark?: unknown } | null)?.archiveMark;
  return mark === "details" || mark === "viewer" ? mark : null;
}

export type ViewHistory = {
  navigate: (next: ViewState, options?: { replace?: boolean; mark?: HistoryMark }) => void;
  /** Same address, a new entry marked as covered by mark. */
  pushMark: (mark: HistoryMark) => void;
  /** Goes back if the current entry is mark's; false when it isn't (opened by a link or a reload). */
  backFrom: (mark: HistoryMark) => boolean;
};

/** The open folder and selected asset, kept in the address bar so Back and links work. */
export function useViewState(): [ViewState, ViewHistory] {
  const [view, setView] = useState(() => readViewState(window.location.search));

  useEffect(() => {
    const onPop = () => setView(readViewState(window.location.search));
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  const navigate = useCallback<ViewHistory["navigate"]>((next, options = {}) => {
    const url = `${window.location.pathname}${viewStateSearch(next)}`;
    const state = options.mark ? { archiveMark: options.mark } : null;
    if (options.replace) {
      window.history.replaceState(state, "", url);
    } else {
      window.history.pushState(state, "", url);
    }
    setView(next);
  }, []);
  const pushMark = useCallback((mark: HistoryMark) => {
    window.history.pushState({ archiveMark: mark }, "", window.location.href);
  }, []);
  const backFrom = useCallback((mark: HistoryMark) => {
    if (markOf(window.history.state) !== mark) {
      return false;
    }
    window.history.back();
    return true;
  }, []);

  return [view, { navigate, pushMark, backFrom }];
}
