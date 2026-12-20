import { type MouseEvent, useMemo, useState } from "react";
import type { Folder, Visibility } from "../contract/folders.js";
import { buildFolderTree, type FolderNode, folderPath } from "../lib/folderTree.js";
import { folderHref } from "../lib/viewState.js";
import { focusRingClass, sectionHeadingClass } from "./ui.js";

type TreeProps = {
  folders: readonly Folder[];
  currentId: string;
  onOpen: (folderId: string) => void;
};

/** Opens in place on a plain click; a modified click opens a new tab like any link. */
export function openOnPlainClick(event: MouseEvent, open: () => void): void {
  if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
    return;
  }
  event.preventDefault();
  open();
}

const TIER_HEADINGS: Record<Exclude<Visibility, "public">, string> = { private: "Private", shared: "Shared" };

/**
 * The folder tree. Public folders first; private and shared ones (not offered
 * yet, but the api may list them later) under their own headings, marked
 * private or shared.
 */
export function FolderTree({ folders, currentId, onOpen }: TreeProps) {
  const roots = useMemo(() => buildFolderTree(folders), [folders]);
  const [toggled, setToggled] = useState<ReadonlyMap<string, boolean>>(new Map());
  const onPath = useMemo(() => new Set(folderPath(folders, currentId).map((folder) => folder.id)), [folders, currentId]);

  const isOpen = (node: FolderNode) => toggled.get(node.folder.id) ?? (node.folder.parentId === null || onPath.has(node.folder.id));
  const toggle = (node: FolderNode) =>
    setToggled((current) => new Map(current).set(node.folder.id, !isOpen(node)));

  const renderNode = (node: FolderNode) => {
    const { folder } = node;
    const open = isOpen(node);
    const current = folder.id === currentId;
    return (
      <li key={folder.id}>
        <div className="flex items-center">
          {node.children.length > 0 ? (
            <button
              type="button"
              aria-expanded={open}
              aria-label={`Subfolders of ${folder.name}`}
              onClick={() => toggle(node)}
              className={`inline-flex size-8 shrink-0 items-center justify-center rounded text-white/55 hover:text-white ${focusRingClass}`}
            >
              <span aria-hidden="true" className={`text-[10px] transition-transform ${open ? "rotate-90" : ""}`}>
                ▶
              </span>
            </button>
          ) : (
            <span aria-hidden="true" className="size-8 shrink-0" />
          )}
          <a
            href={folderHref(folder.id)}
            aria-current={current ? "page" : undefined}
            onClick={(event) => openOnPlainClick(event, () => onOpen(folder.id))}
            className={`flex min-h-8 min-w-0 flex-1 items-center gap-2 rounded px-2 text-sm ${
              current ? "bg-white/10 text-white" : "text-white/65 hover:text-white"
            } ${focusRingClass}`}
          >
            <span className="truncate">{folder.name}</span>
            {folder.visibility !== "public" ? (
              <span className="shrink-0 text-[10px] uppercase tracking-widest text-amber-200/70">{folder.visibility}</span>
            ) : null}
          </a>
        </div>
        {node.children.length > 0 && open ? <ul className="ml-4 border-l border-white/10">{node.children.map(renderNode)}</ul> : null}
      </li>
    );
  };

  const publicRoots = roots.filter((node) => node.folder.visibility === "public");
  return (
    <div className="space-y-4">
      <ul>{publicRoots.map(renderNode)}</ul>
      {Object.entries(TIER_HEADINGS).map(([visibility, heading]) => {
        const tierRoots = roots.filter((node) => node.folder.visibility === visibility);
        return tierRoots.length > 0 ? (
          <div key={visibility} className="space-y-2">
            <h3 className={sectionHeadingClass}>{heading}</h3>
            <ul>{tierRoots.map(renderNode)}</ul>
          </div>
        ) : null;
      })}
    </div>
  );
}
