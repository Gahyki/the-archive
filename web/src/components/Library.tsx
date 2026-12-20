import { type ChangeEvent, type DragEvent, useCallback, useEffect, useId, useRef, useState } from "react";
import { accessPolicy } from "../contract/access.js";
import type { Account } from "../contract/accounts.js";
import type { Asset } from "../contract/assets.js";
import type { Folder } from "../contract/folders.js";
import { PUBLIC_ROOT_FOLDER_ID } from "../contract/folders.js";
import { ACCEPTED_MIMES, FORMATS } from "../contract/formats.js";
import { api } from "../api/instance.js";
import { useAssetPages } from "../hooks/useAssetPages.js";
import { useMediaQuery, WIDE_QUERY } from "../hooks/useMediaQuery.js";
import { useResource } from "../hooks/useResource.js";
import { useViewState } from "../hooks/useViewState.js";
import { placeAsset } from "../lib/assetPages.js";
import { childFolders, folderPath } from "../lib/folderTree.js";
import { describeError, RequestError } from "../lib/requestError.js";
import { assetMoveTargets, assetRights, folderMoveTargets, folderRights } from "../lib/rights.js";
import { folderHref } from "../lib/viewState.js";
import { ACCEPTED_SUMMARY } from "../upload/engine.js";
import { useUploads } from "../upload/useUploads.js";
import { useAnnounce } from "./Announcer.js";
import { AssetDetails } from "./AssetDetails.js";
import { AssetList } from "./AssetList.js";
import { ConfirmDialog, MoveDialog, NameDialog } from "./EditDialogs.js";
import { FolderTree, openOnPlainClick } from "./FolderTree.js";
import { usePcStatus } from "./StatusProvider.js";
import { buttonClass, dangerButtonClass, focusRingClass, linkClass, primaryButtonClass, sectionHeadingClass } from "./ui.js";
import { UploadPanel } from "./UploadPanel.js";
import { Viewer } from "./Viewer.js";

type DialogState =
  | { type: "create-folder"; parent: Folder }
  | { type: "rename-folder"; folder: Folder }
  | { type: "move-folder"; folder: Folder }
  | { type: "delete-folder"; folder: Folder }
  | { type: "rename-asset"; asset: Asset }
  | { type: "move-asset"; asset: Asset }
  | { type: "delete-asset"; asset: Asset }
  | { type: "view"; asset: Asset };

/** Where focus goes once a panel or dialog is gone: a file's row, or the folder's heading. */
type FocusTarget = { assetId: string } | { heading: true };

const ACCEPT = [
  ...ACCEPTED_MIMES,
  ...ACCEPTED_MIMES.flatMap((mime) => FORMATS[mime].extensions.map((extension) => `.${extension}`)),
].join(",");

function replaceFolder(folders: readonly Folder[], folder: Folder): Folder[] {
  return folders.map((entry) => (entry.id === folder.id ? folder : entry));
}

/** The row after the asset, else the one before: where focus goes when it leaves the list. */
function neighbourOf(assets: readonly Asset[], assetId: string): FocusTarget {
  const index = assets.findIndex((asset) => asset.id === assetId);
  const next = index >= 0 ? (assets[index + 1] ?? assets[index - 1]) : undefined;
  return next ? { assetId: next.id } : { heading: true };
}

/** Files dragged anywhere but a drop area mustn't open in the tab and leave Archive. */
function refuseStrayDrops(event: globalThis.DragEvent) {
  if (event.dataTransfer?.types.includes("Files") && !event.defaultPrevented) {
    event.preventDefault();
    event.dataTransfer.dropEffect = "none";
  }
}

type LibraryProps = {
  account: Account;
  /** Phones: true while the details cover the page, so the page shell goes inert too. */
  onCover: (covered: boolean) => void;
};

/** The signed-in page: folder tree, the open folder's assets, the selected asset's details. */
export function Library({ account, onCover }: LibraryProps) {
  const announce = useAnnounce();
  const wide = useMediaQuery(WIDE_QUERY);
  const { status } = usePcStatus();
  const [view, { navigate, pushMark, backFrom }] = useViewState();
  const [foldersResource, folderControls] = useResource(
    async (signal) => (await api.listFolders(signal)).folders,
    "folders",
  );
  const [listing, listingControls] = useAssetPages(view.folderId);
  const [dialog, setDialog] = useState<DialogState | null>(null);
  // A selected asset that isn't in the loaded pages (a link to it, or tags that sort it further on).
  const [detached, setDetached] = useState<Asset | null>(null);
  const [focusTarget, setFocusTarget] = useState<FocusTarget | null>(null);
  const [navOpen, setNavOpen] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [panelHeight, setPanelHeight] = useState(0);
  const [moreOpen, setMoreOpen] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const headingRef = useRef<HTMLHeadingElement>(null);
  const leaving = useRef<string | null>(null);
  const treeId = useId();
  const headingId = useId();
  const moreId = useId();

  const folders = foldersResource.status === "ready" ? foldersResource.data : [];
  const folder =
    listing.status === "ready" ? listing.data.folder : (folders.find((entry) => entry.id === view.folderId) ?? null);
  const assets = listing.status === "ready" ? listing.data.assets : [];
  const inList = view.assetId ? assets.find((asset) => asset.id === view.assetId) : undefined;
  const selected =
    inList ?? (detached && detached.id === view.assetId && detached.folderId === view.folderId ? detached : null);
  const rights = folder ? folderRights(accessPolicy, account, folder) : null;
  const overlayOpen = selected !== null && !wide;
  // Handlers that finish after an await read these, not what they saw when they started.
  const latest = useRef({ view, dialog, assets });
  latest.current = { view, dialog, assets };

  const openFolder = useCallback(
    (folderId: string) => {
      navigate({ folderId, assetId: null });
      setNavOpen(false);
    },
    [navigate],
  );
  // Phones: the details cover the page, so they get their own history entry and Back closes them.
  const select = useCallback(
    (assetId: string) => {
      const current = latest.current.view;
      navigate({ folderId: current.folderId, assetId }, !wide && !current.assetId ? { mark: "details" } : { replace: true });
    },
    [navigate, wide],
  );
  const closeDetails = useCallback(() => {
    if (!backFrom("details")) {
      navigate({ folderId: latest.current.view.folderId, assetId: null }, { replace: true });
    }
  }, [backFrom, navigate]);
  /** Closes the dialog only if it is still the one open: a late answer never closes the next one. */
  const finish = (mine: DialogState): boolean => {
    if (latest.current.dialog !== mine) {
      return false;
    }
    setDialog(null);
    return true;
  };
  const openViewer = (asset: Asset) => {
    setDialog({ type: "view", asset });
    pushMark("viewer");
  };
  const closeViewer = () => {
    if (!backFrom("viewer")) {
      setDialog(null);
    }
  };

  useEffect(() => {
    onCover(overlayOpen);
  }, [overlayOpen, onCover]);

  // biome-ignore lint/correctness/useExhaustiveDependencies: another folder starts with its other actions folded.
  useEffect(() => {
    setMoreOpen(false);
  }, [view.folderId]);
  useEffect(() => () => onCover(false), [onCover]);

  // Back (or Forward) closes whatever dialog is open; the page under it has changed.
  useEffect(() => {
    const onPop = () => setDialog(null);
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  useEffect(() => {
    window.addEventListener("dragover", refuseStrayDrops);
    window.addEventListener("drop", refuseStrayDrops);
    return () => {
      window.removeEventListener("dragover", refuseStrayDrops);
      window.removeEventListener("drop", refuseStrayDrops);
    };
  }, []);

  // A selected asset past the loaded pages is asked for on its own; one that's gone is dropped from the link.
  // One just deleted or moved away is left alone while its details close.
  const missingId = listing.status === "ready" && view.assetId && !selected ? view.assetId : null;
  if (!view.assetId) {
    leaving.current = null;
  }
  useEffect(() => {
    if (!missingId || missingId === leaving.current) {
      return;
    }
    const controller = new AbortController();
    const { folderId } = latest.current.view;
    api.getAsset(missingId, controller.signal).then(
      (asset) => {
        if (controller.signal.aborted) {
          return;
        }
        if (asset.folderId === folderId) {
          setDetached(asset);
        } else {
          navigate({ folderId, assetId: null }, { replace: true });
        }
      },
      (error: unknown) => {
        if (!controller.signal.aborted && error instanceof RequestError && error.status === 404) {
          navigate({ folderId, assetId: null }, { replace: true });
        }
      },
    );
    return () => controller.abort();
  }, [missingId, navigate]);

  // Details that close (×, Esc, Back) take the focus with them; it goes back to the file's row.
  const shownId = selected?.id ?? null;
  const lastShown = useRef<string | null>(null);
  useEffect(() => {
    const previous = lastShown.current;
    lastShown.current = shownId;
    if (previous && !shownId && document.activeElement === document.body) {
      setFocusTarget((current) => current ?? { assetId: previous });
    }
  }, [shownId]);

  // Focus moves only once nothing covers the page (inert content can't take it).
  useEffect(() => {
    if (!focusTarget || overlayOpen || dialog) {
      return;
    }
    const row =
      "assetId" in focusTarget
        ? document.querySelector<HTMLElement>(`[data-asset-id="${focusTarget.assetId}"]`)
        : null;
    (row ?? headingRef.current)?.focus();
    setFocusTarget(null);
  }, [focusTarget, overlayOpen, dialog]);

  /** An asset the api changed: it takes its place in the order, and stays shown if selected. */
  const applyAsset = useCallback(
    (asset: Asset) => {
      listingControls.update((pages) => placeAsset(pages, asset));
      if (asset.id === latest.current.view.assetId) {
        setDetached(asset);
      }
    },
    [listingControls.update],
  );
  const uploads = useUploads((asset) => {
    listingControls.update((pages) => placeAsset(pages, asset));
    announce(`Uploaded ${asset.name}.`);
  });

  const pickFiles = (event: ChangeEvent<HTMLInputElement>) => {
    if (folder && event.target.files) {
      uploads.add(Array.from(event.target.files), folder.id);
    }
    event.target.value = "";
  };
  const canDrop = (event: DragEvent) => Boolean(rights?.upload) && event.dataTransfer.types.includes("Files");

  const renderListing = () => {
    if (listing.status === "loading") {
      return <p className="py-8 text-sm text-white/55">Loading files…</p>;
    }
    if (listing.status === "error") {
      const missing = listing.error instanceof RequestError && listing.error.status === 404;
      return (
        <div className="space-y-3 py-8">
          <p role="alert" className="text-sm text-rose-200">
            {missing ? "This folder isn't here. It may have been moved or deleted." : describeError(listing.error)}
          </p>
          {missing ? (
            <a
              href={folderHref(PUBLIC_ROOT_FOLDER_ID)}
              onClick={(event) => openOnPlainClick(event, () => openFolder(PUBLIC_ROOT_FOLDER_ID))}
              className={linkClass}
            >
              Go to Public
            </a>
          ) : (
            <button type="button" onClick={listingControls.reload} className={buttonClass}>
              Try again
            </button>
          )}
        </div>
      );
    }
    return (
      <AssetList
        key={view.folderId}
        assets={assets}
        subfolders={childFolders(folders, view.folderId)}
        selectedId={selected?.id ?? null}
        onSelect={(asset) => select(asset.id)}
        onOpenFolder={openFolder}
        emptyHint={rights?.upload ? "Upload files here, or drop them on this area." : ""}
        hasMore={listing.data.nextCursor !== null}
        more={listingControls.more}
        onLoadMore={listingControls.loadMore}
      />
    );
  };

  const path = folder ? folderPath(folders, folder.id) : [];
  // The upload panel floats over the files and the details, so they keep room at their end; the columns still reach the bottom.
  const room = panelHeight > 0 ? panelHeight + 32 : undefined;
  const folderEdits = rights ? rights.rename || rights.move || rights.delete : false;
  // Tighter folder actions on phones, so Upload, New folder and More share one row down to 320 px.
  const tight = "max-sm:px-3 max-sm:tracking-[0.12em]";
  return (
    <>
      <main className="grid min-h-0 flex-1 grid-cols-1 content-start md:grid-cols-[16rem_minmax(0,1fr)] md:content-stretch lg:grid-cols-[16rem_minmax(0,1fr)_24rem]">
        <nav inert={overlayOpen} aria-label="Folders" className="border-b border-white/10 md:border-r md:border-b-0">
          <div className="flex items-center justify-between px-4 py-2 md:py-4">
            <h2 className={sectionHeadingClass}>Folders</h2>
            <button
              type="button"
              aria-expanded={navOpen}
              aria-controls={treeId}
              onClick={() => setNavOpen((open) => !open)}
              className={`${buttonClass} md:hidden`}
            >
              {navOpen ? "Hide folders" : "Show folders"}
            </button>
          </div>
          <div id={treeId} className={`${navOpen ? "block" : "hidden"} px-2 pb-4 md:block`}>
            {foldersResource.status === "loading" ? (
              <p className="px-2 text-sm text-white/55">Loading folders…</p>
            ) : foldersResource.status === "error" ? (
              <div className="space-y-2 px-2">
                <p role="alert" className="text-sm text-rose-200">
                  {describeError(foldersResource.error)}
                </p>
                <button type="button" onClick={folderControls.reload} className={buttonClass}>
                  Try again
                </button>
              </div>
            ) : (
              <FolderTree folders={folders} currentId={view.folderId} onOpen={openFolder} />
            )}
          </div>
        </nav>

        <section
          id="files"
          inert={overlayOpen}
          aria-labelledby={headingId}
          className={`min-w-0 p-4 sm:p-6 ${dragging ? "outline-1 -outline-offset-8 outline-white/40 outline-dashed" : ""}`}
          style={room ? { paddingBottom: room } : undefined}
          onDragOver={(event) => {
            if (canDrop(event)) {
              event.preventDefault();
              setDragging(true);
            }
          }}
          onDragLeave={(event) => {
            if (!event.currentTarget.contains(event.relatedTarget as Node | null)) {
              setDragging(false);
            }
          }}
          onDrop={(event) => {
            setDragging(false);
            if (canDrop(event) && folder) {
              event.preventDefault();
              uploads.add(Array.from(event.dataTransfer.files), folder.id);
            }
          }}
        >
          {path.length > 1 ? (
            <nav aria-label="Breadcrumb" className="mb-2">
              <ol className="flex flex-wrap items-center gap-1 text-xs text-white/55">
                {path.map((entry, index) => (
                  <li key={entry.id} className="flex items-center gap-1">
                    {index > 0 ? <span aria-hidden="true">/</span> : null}
                    {index === path.length - 1 ? (
                      <span aria-current="page" className="text-white/70">
                        {entry.name}
                      </span>
                    ) : (
                      <a
                        href={folderHref(entry.id)}
                        onClick={(event) => openOnPlainClick(event, () => openFolder(entry.id))}
                        className={`hover:text-white ${focusRingClass}`}
                      >
                        {entry.name}
                      </a>
                    )}
                  </li>
                ))}
              </ol>
            </nav>
          ) : null}
          <div className="mb-4 flex flex-wrap items-center justify-between gap-3">
            <h2
              id={headingId}
              ref={headingRef}
              tabIndex={-1}
              className="min-w-0 truncate text-xl font-light text-white focus:outline-hidden"
            >
              {folder?.name ?? "Folder"}
            </h2>
            {folder && rights ? (
              <div className="flex flex-wrap gap-2">
                {rights.upload ? (
                  <>
                    <input ref={fileInput} type="file" multiple accept={ACCEPT} hidden onChange={pickFiles} />
                    <button type="button" onClick={() => fileInput.current?.click()} className={`${primaryButtonClass} ${tight}`}>
                      Upload
                    </button>
                  </>
                ) : null}
                {rights.createFolder ? (
                  <button
                    type="button"
                    onClick={() => setDialog({ type: "create-folder", parent: folder })}
                    className={`${buttonClass} ${tight}`}
                  >
                    New folder
                  </button>
                ) : null}
                {folderEdits ? (
                  <button
                    type="button"
                    aria-expanded={moreOpen}
                    aria-controls={moreId}
                    aria-label="More folder actions"
                    onClick={() => setMoreOpen((open) => !open)}
                    className={`${buttonClass} ${tight} sm:hidden`}
                  >
                    More
                  </button>
                ) : null}
                {/* Phones fold these behind More, so the files start near the top; wider screens show them in the row. */}
                <div id={moreId} className={`${moreOpen ? "flex" : "hidden"} w-full flex-wrap gap-2 sm:contents`}>
                  {rights.rename ? (
                    <button type="button" onClick={() => setDialog({ type: "rename-folder", folder })} className={`${buttonClass} ${tight}`}>
                      Rename folder
                    </button>
                  ) : null}
                  {rights.move ? (
                    <button type="button" onClick={() => setDialog({ type: "move-folder", folder })} className={`${buttonClass} ${tight}`}>
                      Move folder
                    </button>
                  ) : null}
                  {rights.delete ? (
                    <button
                      type="button"
                      onClick={() => setDialog({ type: "delete-folder", folder })}
                      className={`${dangerButtonClass} ${tight}`}
                    >
                      Delete folder
                    </button>
                  ) : null}
                </div>
              </div>
            ) : null}
          </div>
          {rights?.upload ? (
            <p className="mb-4 text-xs text-white/55">
              {status?.state === "off" ? "Your PC is off. Uploads need it on. " : ""}
              {ACCEPTED_SUMMARY}
            </p>
          ) : null}
          {renderListing()}
        </section>

        {selected && folder ? (
          <AssetDetails
            key={selected.id}
            asset={selected}
            rights={assetRights(accessPolicy, account, selected, folder)}
            overlay={!wide}
            onClose={closeDetails}
            onView={() => openViewer(selected)}
            onRename={() => setDialog({ type: "rename-asset", asset: selected })}
            onMove={() => setDialog({ type: "move-asset", asset: selected })}
            onDelete={() => setDialog({ type: "delete-asset", asset: selected })}
            onUpdated={applyAsset}
            room={wide ? room : undefined}
          />
        ) : wide ? (
          <aside aria-label="Details" className="border-l border-white/10 p-5">
            <p className="text-sm text-white/55">Select a file to see its details. Nothing opens until you press View.</p>
          </aside>
        ) : null}
      </main>

      <UploadPanel
        items={uploads.items}
        inert={overlayOpen}
        onCancel={uploads.cancel}
        onRetry={uploads.retry}
        onDismiss={uploads.dismiss}
        onClearFinished={uploads.clearFinished}
        onHeightChange={setPanelHeight}
      />

      {dialog?.type === "view" ? <Viewer asset={dialog.asset} onClose={closeViewer} /> : null}
      {dialog?.type === "create-folder" ? (
        <NameDialog
          title={`New folder in ${dialog.parent.name}`}
          label="Folder name"
          initial=""
          submitLabel="Make folder"
          onClose={() => finish(dialog)}
          onSubmit={async (name) => {
            const created = await api.createFolder({
              parentId: dialog.parent.id,
              name,
              visibility: dialog.parent.visibility,
            });
            folderControls.update((list) => [...list, created]);
            finish(dialog);
            announce(`Made folder ${created.name}.`);
          }}
        />
      ) : null}
      {dialog?.type === "rename-folder" ? (
        <NameDialog
          title="Rename folder"
          label="Folder name"
          initial={dialog.folder.name}
          submitLabel="Rename"
          onClose={() => finish(dialog)}
          onSubmit={async (name) => {
            const updated = await api.updateFolder(dialog.folder.id, { name });
            folderControls.update((list) => replaceFolder(list, updated));
            listingControls.update((data) => (data.folder.id === updated.id ? { ...data, folder: updated } : data));
            finish(dialog);
            announce(`Renamed the folder to ${updated.name}.`);
          }}
        />
      ) : null}
      {dialog?.type === "move-folder" ? (
        <MoveDialog
          title={`Move ${dialog.folder.name}`}
          targets={folderMoveTargets(accessPolicy, account, folders, dialog.folder)}
          folders={folders}
          onClose={() => finish(dialog)}
          onSubmit={async (parentId) => {
            const updated = await api.updateFolder(dialog.folder.id, { parentId });
            folderControls.update((list) => replaceFolder(list, updated));
            listingControls.update((data) => (data.folder.id === updated.id ? { ...data, folder: updated } : data));
            finish(dialog);
            announce(`Moved ${updated.name}.`);
          }}
        />
      ) : null}
      {dialog?.type === "delete-folder" ? (
        <ConfirmDialog
          title={`Delete ${dialog.folder.name}?`}
          message="Only an empty folder can be deleted. This can't be undone."
          confirmLabel="Delete folder"
          onClose={() => finish(dialog)}
          onConfirm={async () => {
            const gone = dialog.folder;
            await api.deleteFolder(gone.id);
            folderControls.update((list) => list.filter((entry) => entry.id !== gone.id));
            if (finish(dialog)) {
              setFocusTarget({ heading: true });
            }
            announce(`Deleted ${gone.name}.`);
            if (latest.current.view.folderId === gone.id) {
              openFolder(gone.parentId ?? PUBLIC_ROOT_FOLDER_ID);
            }
          }}
        />
      ) : null}
      {dialog?.type === "rename-asset" ? (
        <NameDialog
          title="Rename file"
          label="File name"
          initial={dialog.asset.name}
          submitLabel="Rename"
          onClose={() => finish(dialog)}
          onSubmit={async (name) => {
            const updated = await api.updateAsset(dialog.asset.id, { name });
            applyAsset(updated);
            finish(dialog);
            announce(`Renamed to ${updated.name}.`);
          }}
        />
      ) : null}
      {dialog?.type === "move-asset" && folder ? (
        <MoveDialog
          title={`Move ${dialog.asset.name}`}
          targets={assetMoveTargets(accessPolicy, account, folders, dialog.asset)}
          folders={folders}
          onClose={() => finish(dialog)}
          onSubmit={async (folderId) => {
            const moved = dialog.asset;
            const updated = await api.updateAsset(moved.id, { folderId });
            const next = neighbourOf(latest.current.assets, moved.id);
            leaving.current = moved.id;
            listingControls.update((pages) => placeAsset(pages, updated));
            if (finish(dialog)) {
              setFocusTarget(next);
            }
            if (latest.current.view.assetId === moved.id) {
              closeDetails();
            }
            announce(`Moved ${updated.name}.`);
          }}
        />
      ) : null}
      {dialog?.type === "delete-asset" ? (
        <ConfirmDialog
          title={`Delete ${dialog.asset.name}?`}
          message="The file is removed from Archive and from your PC. This can't be undone."
          confirmLabel="Delete"
          onClose={() => finish(dialog)}
          onConfirm={async () => {
            const gone = dialog.asset;
            await api.deleteAsset(gone.id);
            const next = neighbourOf(latest.current.assets, gone.id);
            leaving.current = gone.id;
            listingControls.update((data) => ({ ...data, assets: data.assets.filter((entry) => entry.id !== gone.id) }));
            if (finish(dialog)) {
              setFocusTarget(next);
            }
            if (latest.current.view.assetId === gone.id) {
              closeDetails();
            }
            announce(`Deleted ${gone.name}.`);
          }}
        />
      ) : null}
    </>
  );
}
