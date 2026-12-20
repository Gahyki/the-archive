import { type Folder, PUBLIC_ROOT_FOLDER_ID, type Visibility } from "../contract/folders.js";

export type FolderNode = { folder: Folder; children: FolderNode[] };

const collator = new Intl.Collator("en", { sensitivity: "base", numeric: true });

export function compareFolderNames(a: Folder, b: Folder): number {
  return collator.compare(a.name, b.name) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0);
}

/**
 * Builds the tree from the flat list. A folder whose parent isn't in the list
 * (or a list with a loop) becomes a root, so nothing visible is ever dropped.
 * Roots: the public root first, then other public roots, then private ones, then shared ones.
 */
export function buildFolderTree(folders: readonly Folder[]): FolderNode[] {
  const byId = new Map(folders.map((folder) => [folder.id, folder]));
  const nodes = new Map(folders.map((folder) => [folder.id, { folder, children: [] as FolderNode[] }]));
  const roots: FolderNode[] = [];
  for (const node of nodes.values()) {
    const parentId = node.folder.parentId;
    const parent = parentId === null ? undefined : nodes.get(parentId);
    if (parent && !hasLoop(byId, node.folder.id)) {
      parent.children.push(node);
    } else {
      roots.push(node);
    }
  }
  const sortChildren = (list: FolderNode[]) => {
    list.sort((a, b) => compareFolderNames(a.folder, b.folder));
    for (const child of list) {
      sortChildren(child.children);
    }
  };
  sortChildren(roots);
  roots.sort((a, b) => rootRank(a.folder) - rootRank(b.folder));
  return roots;
}

const TIER_RANK: Record<Visibility, number> = { public: 1, private: 2, shared: 3 };

function rootRank(folder: Folder): number {
  return folder.id === PUBLIC_ROOT_FOLDER_ID ? 0 : TIER_RANK[folder.visibility];
}

function hasLoop(byId: ReadonlyMap<string, Folder>, startId: string): boolean {
  const seen = new Set<string>();
  let current = byId.get(startId);
  while (current) {
    if (seen.has(current.id)) {
      return true;
    }
    seen.add(current.id);
    current = current.parentId === null ? undefined : byId.get(current.parentId);
  }
  return false;
}

/** The folders from the top down to the given one; just [folder] when its parents aren't visible. */
export function folderPath(folders: readonly Folder[], folderId: string): Folder[] {
  const byId = new Map(folders.map((folder) => [folder.id, folder]));
  const path: Folder[] = [];
  const seen = new Set<string>();
  let current = byId.get(folderId);
  while (current && !seen.has(current.id)) {
    seen.add(current.id);
    path.unshift(current);
    current = current.parentId === null ? undefined : byId.get(current.parentId);
  }
  return path;
}

/** The folder's id and every folder below it. */
export function subtreeIds(folders: readonly Folder[], folderId: string): Set<string> {
  const children = new Map<string, string[]>();
  for (const folder of folders) {
    if (folder.parentId !== null) {
      const list = children.get(folder.parentId) ?? [];
      list.push(folder.id);
      children.set(folder.parentId, list);
    }
  }
  const ids = new Set<string>();
  const pending = [folderId];
  while (pending.length > 0) {
    const id = pending.pop() as string;
    if (ids.has(id)) {
      continue;
    }
    ids.add(id);
    pending.push(...(children.get(id) ?? []));
  }
  return ids;
}

export function childFolders(folders: readonly Folder[], parentId: string): Folder[] {
  return folders.filter((folder) => folder.parentId === parentId).sort(compareFolderNames);
}

/** "Public / Trips / 2010": used to tell apart folders with the same name. */
export function folderPathLabel(folders: readonly Folder[], folderId: string): string {
  return folderPath(folders, folderId)
    .map((folder) => folder.name)
    .join(" / ");
}
