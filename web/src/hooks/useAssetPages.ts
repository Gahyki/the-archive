import { useCallback, useEffect, useRef, useState } from "react";
import { api } from "../api/instance.js";
import { type AssetPages, appendPage } from "../lib/assetPages.js";
import { isAbortError } from "../lib/requestError.js";
import { type Resource, useResource } from "./useResource.js";

export type MoreState = { loading: boolean; error: unknown };

export type AssetPageControls = {
  reload: () => void;
  update: (change: (data: AssetPages) => AssetPages) => void;
  loadMore: () => void;
  more: MoreState;
};

/** The open folder's assets, a page at a time: the first on open, the next on loadMore(). */
export function useAssetPages(folderId: string) {
  const [pages, { reload: reloadFirst, update }] = useResource<AssetPages>(async (signal) => {
    const page = await api.listAssets(folderId, {}, signal);
    return { folder: page.folder, assets: page.assets, nextCursor: page.nextCursor ?? null, boundary: page.assets.at(-1) ?? null };
  }, folderId);
  const [more, setMore] = useState<MoreState & { folderId: string }>({ folderId, loading: false, error: null });
  const moreController = useRef<AbortController | null>(null);
  const current: MoreState = more.folderId === folderId ? more : { loading: false, error: null };

  // biome-ignore lint/correctness/useExhaustiveDependencies: a new folder drops the page still loading for the old one.
  useEffect(
    () => () => {
      moreController.current?.abort();
      moreController.current = null;
    },
    [folderId],
  );

  const nextCursor = pages.status === "ready" ? pages.data.nextCursor : null;
  const loadMore = useCallback(() => {
    if (!nextCursor) {
      return;
    }
    // A second ask (scrolling and Show more at once) replaces the first, so one answer lands.
    moreController.current?.abort();
    const controller = new AbortController();
    moreController.current = controller;
    setMore({ folderId, loading: true, error: null });
    const settle = (next: MoreState) => {
      if (moreController.current === controller) {
        moreController.current = null;
        setMore({ folderId, ...next });
      }
    };
    api.listAssets(folderId, { cursor: nextCursor }, controller.signal).then(
      (page) => {
        if (controller.signal.aborted) {
          return;
        }
        update((data) => (data.folder.id === folderId && data.nextCursor === nextCursor ? appendPage(data, page) : data));
        settle({ loading: false, error: null });
      },
      (error: unknown) => {
        if (!controller.signal.aborted && !isAbortError(error)) {
          settle({ loading: false, error });
        }
      },
    );
  }, [update, folderId, nextCursor]);

  const reload = useCallback(() => {
    moreController.current?.abort();
    moreController.current = null;
    setMore({ folderId, loading: false, error: null });
    reloadFirst();
  }, [reloadFirst, folderId]);

  const result: [Resource<AssetPages>, AssetPageControls] = [pages, { reload, update, loadMore, more: current }];
  return result;
}
