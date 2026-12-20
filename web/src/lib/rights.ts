import type { AccessPolicy, AccessRequest } from "../contract/access.js";
import type { Account } from "../contract/accounts.js";
import type { Asset } from "../contract/assets.js";
import type { Folder } from "../contract/folders.js";
import { compareFolderNames, subtreeIds } from "./folderTree.js";

/**
 * What the page offers, asked of the web's copy of the access rules
 * (contract/access.ts). The api's own policy (archive.api.access) has the last
 * word; this only hides what it would refuse.
 */
export type FolderRights = { upload: boolean; createFolder: boolean; rename: boolean; move: boolean; delete: boolean };
export type AssetRights = { view: boolean; tag: boolean; rename: boolean; move: boolean; delete: boolean };

function asker(policy: AccessPolicy, account: Account) {
  return (request: AccessRequest) => policy.can(account, request).allowed;
}

export function folderRights(policy: AccessPolicy, account: Account, folder: Folder): FolderRights {
  const allowed = asker(policy, account);
  return {
    upload: allowed({ action: "upload", folder }),
    createFolder: allowed({ action: "create-folder", parent: folder, visibility: folder.visibility }),
    rename: allowed({ action: "rename-folder", folder }),
    move: allowed({ action: "move-folder", folder }),
    delete: allowed({ action: "delete-folder", folder }),
  };
}

export function assetRights(policy: AccessPolicy, account: Account, asset: Asset, folder: Folder): AssetRights {
  const allowed = asker(policy, account);
  return {
    view: allowed({ action: "view", asset, folder }),
    tag: allowed({ action: "tag", asset, folder }),
    rename: allowed({ action: "rename", asset, folder }),
    move: allowed({ action: "move", asset, folder }),
    delete: allowed({ action: "delete", asset, folder }),
  };
}

/** Folders an asset may move to: any other folder the account may upload to. */
export function assetMoveTargets(
  policy: AccessPolicy,
  account: Account,
  folders: readonly Folder[],
  asset: Asset,
): Folder[] {
  const allowed = asker(policy, account);
  return folders
    .filter((folder) => folder.id !== asset.folderId && allowed({ action: "upload", folder }))
    .sort(compareFolderNames);
}

/** New parents for a folder: not itself or below it, not its current parent, and allowed to hold it. */
export function folderMoveTargets(
  policy: AccessPolicy,
  account: Account,
  folders: readonly Folder[],
  moving: Folder,
): Folder[] {
  const allowed = asker(policy, account);
  const excluded = subtreeIds(folders, moving.id);
  return folders
    .filter(
      (folder) =>
        !excluded.has(folder.id) &&
        folder.id !== moving.parentId &&
        allowed({ action: "create-folder", parent: folder, visibility: moving.visibility }),
    )
    .sort(compareFolderNames);
}
