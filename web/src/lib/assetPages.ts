import type { Asset } from "../contract/assets.js";
import type { Folder } from "../contract/folders.js";
import { compareAssets, type SortableAsset, sortAssets } from "../contract/sort.js";

/**
 * The pages of a folder's assets loaded so far, in the shared order.
 * boundary: the last asset of the last page the api sent; nextCursor
 * continues after it. null nextCursor: everything is loaded.
 */
export type AssetPages = { folder: Folder; assets: Asset[]; nextCursor: string | null; boundary: SortableAsset | null };

/** The asset joins the loaded pages if it sorts before the next page starts; otherwise that page brings it. */
export function placeAsset(pages: AssetPages, asset: Asset): AssetPages {
  const others = pages.assets.filter((entry) => entry.id !== asset.id);
  const fits =
    asset.folderId === pages.folder.id &&
    (pages.nextCursor === null || pages.boundary === null || compareAssets(asset, pages.boundary) <= 0);
  return { ...pages, assets: fits ? sortAssets([...others, asset]) : others };
}

/** A further page joins what's loaded; an asset in both is taken from the page. */
export function appendPage(pages: AssetPages, page: { folder: Folder; assets: Asset[]; nextCursor?: string | null | undefined }): AssetPages {
  const incoming = new Set(page.assets.map((asset) => asset.id));
  return {
    folder: page.folder,
    assets: sortAssets([...pages.assets.filter((asset) => !incoming.has(asset.id)), ...page.assets]),
    nextCursor: page.nextCursor ?? null,
    boundary: page.assets.at(-1) ?? pages.boundary,
  };
}
