import { MeResponse } from "./accounts.js";
import {
  Asset,
  AssetListQuery,
  AssetListResponse,
  SetTagsRequest,
  UpdateAssetRequest,
  ViewGrantResponse,
} from "./assets.js";
import { CreateFolderRequest, DeleteFolderQuery, Folder, FolderListResponse, UpdateFolderRequest } from "./folders.js";
import { PeopleListResponse, PeopleQuery } from "./people.js";
import { HealthResponse, type RouteDefinition } from "./routes.js";
import type { paths as ApiPaths } from "./api.gen.js";
import { StatusResponse } from "./status.js";
import { CreateUploadRequest, UploadGrantResponse } from "./uploads.js";

export type ApiRoute = RouteDefinition & {
  path: keyof ApiPaths & `/api/${string}`;
  /** none: anyone. account: an admitted Archive account (owner or premium). sign-in: anyone, signed in or not. */
  auth: "none" | "account" | "sign-in";
};

/**
 * Every api route the app fetches. All "account" routes need a signed-in owner
 * or premium account; every POST, PUT, PATCH and DELETE also needs an allowed
 * Origin. Errors are ApiError. Sign-in's start and callback are page
 * navigations, not fetches (auth.ts). openapi/api.yaml is the contract;
 * checks.ts holds this table to it.
 */
export const apiRoutes = {
  health: {
    method: "GET",
    path: "/api/health",
    auth: "none",
    response: HealthResponse,
    successStatus: 200,
  },
  status: {
    method: "GET",
    path: "/api/status",
    auth: "account",
    response: StatusResponse,
    successStatus: 200,
  },
  me: { method: "GET", path: "/api/me", auth: "account", response: MeResponse, successStatus: 200 },
  signOut: { method: "POST", path: "/api/auth/sign-out", auth: "sign-in", response: null, successStatus: 204 },
  listFolders: {
    method: "GET",
    path: "/api/folders",
    auth: "account",
    response: FolderListResponse,
    successStatus: 200,
  },
  createFolder: {
    method: "POST",
    path: "/api/folders",
    auth: "account",
    body: CreateFolderRequest,
    response: Folder,
    successStatus: 201,
  },
  updateFolder: {
    method: "PATCH",
    path: "/api/folders/{folderId}",
    auth: "account",
    body: UpdateFolderRequest,
    response: Folder,
    successStatus: 200,
  },
  deleteFolder: {
    method: "DELETE",
    path: "/api/folders/{folderId}",
    auth: "account",
    query: DeleteFolderQuery,
    response: null,
    successStatus: 204,
  },
  listAssets: {
    method: "GET",
    path: "/api/folders/{folderId}/assets",
    auth: "account",
    query: AssetListQuery,
    response: AssetListResponse,
    successStatus: 200,
  },
  getAsset: {
    method: "GET",
    path: "/api/assets/{assetId}",
    auth: "account",
    response: Asset,
    successStatus: 200,
  },
  updateAsset: {
    method: "PATCH",
    path: "/api/assets/{assetId}",
    auth: "account",
    body: UpdateAssetRequest,
    response: Asset,
    successStatus: 200,
  },
  deleteAsset: {
    method: "DELETE",
    path: "/api/assets/{assetId}",
    auth: "account",
    response: null,
    successStatus: 204,
  },
  viewAsset: {
    method: "POST",
    path: "/api/assets/{assetId}/view",
    auth: "account",
    response: ViewGrantResponse,
    successStatus: 200,
  },
  setTags: {
    method: "PUT",
    path: "/api/assets/{assetId}/tags",
    auth: "account",
    body: SetTagsRequest,
    response: Asset,
    successStatus: 200,
  },
  listPeople: {
    method: "GET",
    path: "/api/people",
    auth: "account",
    query: PeopleQuery,
    response: PeopleListResponse,
    successStatus: 200,
  },
  createUpload: {
    method: "POST",
    path: "/api/uploads",
    auth: "account",
    body: CreateUploadRequest,
    response: UploadGrantResponse,
    successStatus: 201,
  },
  renewUpload: {
    method: "POST",
    path: "/api/uploads/{uploadId}/grant",
    auth: "account",
    response: UploadGrantResponse,
    successStatus: 200,
  },
  completeUpload: {
    method: "POST",
    path: "/api/uploads/{uploadId}/complete",
    auth: "account",
    response: Asset,
    successStatus: 201,
  },
  cancelUpload: {
    method: "DELETE",
    path: "/api/uploads/{uploadId}",
    auth: "account",
    response: null,
    successStatus: 204,
  },
} as const satisfies Record<string, ApiRoute>;

export type ApiRouteName = keyof typeof apiRoutes;
