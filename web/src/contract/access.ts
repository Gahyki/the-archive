import { ARCHIVE_ROLES, type Account } from "./accounts.js";
import type { Asset } from "./assets.js";
import { type Folder, SYSTEM_SUB, type Visibility } from "./folders.js";

// The web's copy of the access rules, only to show the buttons the api would allow. The api's
// AccessPolicy (archive.api.access) decides; both run openapi/cases/access.json.

export type FolderRef = Pick<Folder, "id" | "parentId" | "visibility" | "ownerSub">;
export type AssetRef = Pick<Asset, "id" | "folderId" | "uploaderSub">;

export type FolderAction = "list" | "upload" | "rename-folder" | "move-folder" | "delete-folder";
export type AssetAction = "view" | "tag" | "rename" | "move" | "delete";

/**
 * list: see the folder and its assets. upload: add assets to it (also the
 * destination check of an asset move). create-folder: make a child of
 * parent. A move needs "move" (or "move-folder") on the thing moved and
 * "upload" (or "create-folder") on the destination.
 */
export type AccessRequest =
  | { action: FolderAction; folder: FolderRef }
  | { action: "create-folder"; parent: FolderRef; visibility: Visibility }
  | { action: AssetAction; asset: AssetRef; folder: FolderRef };

/**
 * not-admitted: not an Archive account (members). not-visible: answer 404.
 * not-permitted: answer 403. private-folders-not-supported and
 * shared-folders-not-supported: answer 422. root-folder: no root (parentId
 * null: the public root, or a private or shared root) can be renamed, moved
 * or deleted.
 */
export type AccessDenial =
  | "not-admitted"
  | "not-visible"
  | "not-permitted"
  | "private-folders-not-supported"
  | "shared-folders-not-supported"
  | "root-folder";

export type AccessDecision = { allowed: true } | { allowed: false; reason: AccessDenial };

export interface AccessPolicy {
  /** Whether the account may use Archive at all. */
  admits(account: Account): boolean;
  can(account: Account, request: AccessRequest): AccessDecision;
}

const ALLOWED: AccessDecision = { allowed: true };

function deny(reason: AccessDenial): AccessDecision {
  return { allowed: false, reason };
}

/** Owner and premium accounts. SYSTEM_SUB owns the public root, so no account may carry it. */
export function admits(account: Account): boolean {
  return ARCHIVE_ROLES.includes(account.role) && account.sub !== SYSTEM_SUB;
}

/**
 * Public: every admitted account. Private: only its owner, whatever the role. Shared: only its owner too, until
 * share lists exist. Upload follows the same rule.
 */
function isVisible(account: Account, folder: FolderRef): boolean {
  switch (folder.visibility) {
    case "public":
      return true;
    case "private":
    case "shared":
      return folder.ownerSub === account.sub;
  }
}

function mayManage(account: Account, creatorSub: string): boolean {
  return creatorSub === account.sub || account.role === "owner";
}

function decideFolder(account: Account, action: FolderAction, folder: FolderRef): AccessDecision {
  if (!isVisible(account, folder)) {
    return deny("not-visible");
  }
  switch (action) {
    case "list":
    case "upload":
      return ALLOWED;
    case "rename-folder":
    case "move-folder":
    case "delete-folder":
      if (folder.parentId === null) {
        return deny("root-folder");
      }
      return mayManage(account, folder.ownerSub) ? ALLOWED : deny("not-permitted");
    default:
      return unknownAction(action);
  }
}

/** Roots have no parent, so this never makes one; private and shared roots come with their own work. */
function decideCreateFolder(account: Account, parent: FolderRef, visibility: Visibility): AccessDecision {
  if (!isVisible(account, parent)) {
    return deny("not-visible");
  }
  if (visibility === "private") {
    return deny("private-folders-not-supported");
  }
  if (visibility === "shared") {
    return deny("shared-folders-not-supported");
  }
  // A child has its parent's visibility, so one folder's visibility speaks for its whole branch.
  return parent.visibility === visibility ? ALLOWED : deny("not-permitted");
}

function decideAsset(account: Account, action: AssetAction, asset: AssetRef, folder: FolderRef): AccessDecision {
  if (asset.folderId !== folder.id || !isVisible(account, folder)) {
    return deny("not-visible");
  }
  switch (action) {
    case "view":
    case "tag":
      return ALLOWED;
    case "rename":
    case "move":
    case "delete":
      return mayManage(account, asset.uploaderSub) ? ALLOWED : deny("not-permitted");
    default:
      return unknownAction(action);
  }
}

function unknownAction(_action: never): AccessDecision {
  return deny("not-permitted");
}

/**
 * The one place that decides what an admitted account can see and do.
 * folder in an asset request must be the asset's own folder; anything else
 * is refused as not visible.
 */
export function can(account: Account, request: AccessRequest): AccessDecision {
  if (!admits(account)) {
    return deny("not-admitted");
  }
  if (request.action === "create-folder") {
    return decideCreateFolder(account, request.parent, request.visibility);
  }
  if ("asset" in request) {
    return decideAsset(account, request.action, request.asset, request.folder);
  }
  return decideFolder(account, request.action, request.folder);
}

export const accessPolicy: AccessPolicy = { admits, can };
