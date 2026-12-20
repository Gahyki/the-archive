import { type KeyboardEvent, useEffect, useId, useRef, useState } from "react";
import type { Asset } from "../contract/assets.js";
import { formatBytes } from "../contract/bytes.js";
import type { Folder } from "../contract/folders.js";
import { type AssetKind, FORMATS } from "../contract/formats.js";
import type { MoreState } from "../hooks/useAssetPages.js";
import { formatDate, formatPartialDateLong } from "../lib/format.js";
import { describeError } from "../lib/requestError.js";
import { folderHref } from "../lib/viewState.js";
import { openOnPlainClick } from "./FolderTree.js";
import { buttonClass, focusRingClass } from "./ui.js";

const KIND_MARK: Record<AssetKind, string> = { image: "IMG", video: "VID", audio: "AUD", pdf: "PDF" };

export function KindMark({ kind }: { kind: AssetKind }) {
  return (
    <span
      aria-hidden="true"
      className="inline-flex h-8 w-10 shrink-0 items-center justify-center rounded border border-white/10 text-[9px] tracking-[0.15em] text-white/55"
    >
      {KIND_MARK[kind]}
    </span>
  );
}

export function assetWhen(asset: Asset): string {
  return asset.capturedOn ? formatPartialDateLong(asset.capturedOn) : `Uploaded ${formatDate(asset.uploadedAt)}`;
}

function moveRowFocus(event: KeyboardEvent<HTMLElement>) {
  const keys = ["ArrowDown", "ArrowUp", "Home", "End"];
  if (!keys.includes(event.key)) {
    return;
  }
  const list = event.currentTarget.closest("[data-row-list]");
  const rows = list ? Array.from(list.querySelectorAll<HTMLElement>("[data-row]")) : [];
  const index = rows.indexOf(event.currentTarget);
  const next =
    event.key === "Home"
      ? 0
      : event.key === "End"
        ? rows.length - 1
        : index + (event.key === "ArrowDown" ? 1 : -1);
  const target = rows[Math.max(0, Math.min(rows.length - 1, next))];
  if (target) {
    event.preventDefault();
    target.focus();
  }
}

type AssetListProps = {
  assets: readonly Asset[];
  subfolders: readonly Folder[];
  selectedId: string | null;
  onSelect: (asset: Asset) => void;
  onOpenFolder: (folderId: string) => void;
  emptyHint: string;
  /** The api has more pages; scrolling to the end (or Show more) asks for the next. */
  hasMore: boolean;
  more: MoreState;
  onLoadMore: () => void;
};

/** Subfolders, then the folder's assets in the api's order. Selecting shows details; nothing opens. */
export function AssetList(props: AssetListProps) {
  const { assets, subfolders, selectedId, onSelect, onOpenFolder, emptyHint, hasMore, more, onLoadMore } = props;
  const [focusedKey, setFocusedKey] = useState<string | null>(null);
  const sentinel = useRef<HTMLDivElement>(null);
  const moreButton = useRef<HTMLButtonElement>(null);
  /** Files listed when Show more was pressed; once that page is in, focus goes to the first new one. */
  const pendingFocus = useRef<{ from: number; loading: boolean } | null>(null);
  const hintId = useId();
  const canAsk = hasMore && !more.loading && !more.error;

  useEffect(() => {
    const pending = pendingFocus.current;
    if (!pending) {
      return;
    }
    if (more.loading) {
      pending.loading = true;
      return;
    }
    if (!pending.loading) {
      return;
    }
    pendingFocus.current = null;
    const from = pending.from;
    const active = document.activeElement;
    if (more.error || (active !== moreButton.current && active !== document.body && active !== null)) {
      return;
    }
    const target = assets[from] ?? assets.at(-1);
    if (target) {
      document.querySelector<HTMLElement>(`[data-asset-id="${target.id}"]`)?.focus();
    }
  }, [assets, more.loading, more.error]);

  const showMore = () => {
    if (more.loading) {
      return;
    }
    pendingFocus.current = { from: assets.length, loading: false };
    onLoadMore();
  };

  useEffect(() => {
    const target = sentinel.current;
    if (!target || !canAsk || typeof IntersectionObserver === "undefined") {
      return;
    }
    const observer = new IntersectionObserver((entries) => {
      if (entries.some((entry) => entry.isIntersecting)) {
        onLoadMore();
      }
    });
    observer.observe(target);
    return () => observer.disconnect();
  }, [canAsk, onLoadMore]);

  if (assets.length === 0 && subfolders.length === 0 && !hasMore) {
    return (
      <div className="rounded-lg border border-dashed border-white/10 px-6 py-12 text-center">
        <p className="text-sm text-white/70">This folder is empty.</p>
        <p className="mt-1 text-xs text-white/55">{emptyHint}</p>
      </div>
    );
  }

  const keys = [...subfolders.map((folder) => `folder:${folder.id}`), ...assets.map((asset) => `asset:${asset.id}`)];
  const selectedKey = selectedId ? `asset:${selectedId}` : null;
  // One Tab stop for the whole list: the selected row, else the row focused last, else the first.
  const tabStop =
    (selectedKey && keys.includes(selectedKey) ? selectedKey : null) ??
    (focusedKey && keys.includes(focusedKey) ? focusedKey : null) ??
    keys[0];
  const tabIndexFor = (key: string) => (key === tabStop ? 0 : -1);
  const rowClass = `flex w-full min-h-14 items-center gap-3 rounded-md px-3 py-2 text-left transition ${focusRingClass}`;
  return (
    <div className="space-y-4">
      <p id={hintId} className="sr-only">
        Use the arrow keys to move between rows.
      </p>
      <ul data-row-list aria-label="Folders and files" aria-describedby={hintId} className="divide-y divide-white/5">
        {subfolders.map((folder) => (
          <li key={folder.id}>
            <a
              data-row
              data-folder-id={folder.id}
              tabIndex={tabIndexFor(`folder:${folder.id}`)}
              href={folderHref(folder.id)}
              onClick={(event) => openOnPlainClick(event, () => onOpenFolder(folder.id))}
              onKeyDown={moveRowFocus}
              onFocus={() => setFocusedKey(`folder:${folder.id}`)}
              className={`${rowClass} text-white/80 hover:bg-white/5`}
            >
              <span
                aria-hidden="true"
                className="inline-flex h-8 w-10 shrink-0 items-center justify-center rounded border border-white/10 text-white/55"
              >
                ▭
              </span>
              <span className="min-w-0 flex-1 text-sm wrap-anywhere">{folder.name}</span>
              <span className="text-xs text-white/55">Folder</span>
            </a>
          </li>
        ))}
        {assets.map((asset) => {
          const selected = asset.id === selectedId;
          return (
            <li key={asset.id}>
              <button
                type="button"
                data-row
                data-asset-id={asset.id}
                tabIndex={tabIndexFor(`asset:${asset.id}`)}
                aria-current={selected ? "true" : undefined}
                onClick={() => onSelect(asset)}
                onKeyDown={moveRowFocus}
                onFocus={() => setFocusedKey(`asset:${asset.id}`)}
                className={`${rowClass} ${selected ? "bg-white/10 text-white" : "text-white/80 hover:bg-white/5"}`}
              >
                <KindMark kind={asset.kind} />
                <span className="min-w-0 flex-1">
                  <span className="block text-sm wrap-anywhere">{asset.name}</span>
                  {/* The line breaks only between its parts, so a size never leaves its unit behind. */}
                  <span className="block text-xs text-white/55">
                    <span className="whitespace-nowrap">{assetWhen(asset)}</span> ·{" "}
                    <span className="whitespace-nowrap">{FORMATS[asset.mime].label}</span> ·{" "}
                    <span className="whitespace-nowrap">{formatBytes(asset.size)}</span>
                  </span>
                </span>
              </button>
            </li>
          );
        })}
      </ul>
      {hasMore ? (
        <div ref={sentinel} className="flex flex-col items-center gap-2">
          {more.error ? (
            <p role="alert" className="text-sm text-rose-200">
              {describeError(more.error)}
            </p>
          ) : null}
          {/* aria-disabled, not disabled: a disabled button drops keyboard focus to the page. */}
          <button
            ref={moreButton}
            type="button"
            onClick={showMore}
            aria-disabled={more.loading || undefined}
            className={`${buttonClass} aria-disabled:opacity-60`}
          >
            {more.loading ? "Loading more…" : more.error ? "Try again" : "Show more"}
          </button>
        </div>
      ) : null}
    </div>
  );
}
