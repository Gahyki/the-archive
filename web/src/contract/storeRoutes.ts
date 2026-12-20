import { BlobInfo, type RenditionName } from "./blobs.js";
import { HealthResponse, type RouteDefinition, routePath } from "./routes.js";
import type { paths as StorePaths } from "./store.gen.js";

export const UPLOAD_OFFSET_HEADER = "Upload-Offset";
export const UPLOAD_CHUNK_CONTENT_TYPE = "application/offset+octet-stream";
/** Media elements can't send headers, so renditions also take the grant in the query. */
export const GRANT_QUERY_PARAM = "grant";
/** ?download=1 asks for Content-Disposition: attachment. */
export const DOWNLOAD_QUERY_PARAM = "download";

/** The grant a store route needs (x-grant in openapi/store.yaml). */
export type GrantAction = "upload" | "complete" | "view" | "delete";

export type StoreRoute = RouteDefinition & {
  path: keyof StorePaths;
  grant: GrantAction | null;
  /** Where the grant goes: "Authorization: Bearer <grant>", or that or ?grant=. */
  grantIn: "none" | "header" | "header-or-query";
  caller: "anyone" | "browser" | "api";
};

/**
 * Every store route. The store refuses any request without a valid grant for
 * the route's action and id. Errors are ApiError. openapi/store.yaml is the contract; checks.ts holds this table to it.
 *
 * Uploads: HEAD gives the current Upload-Offset (0 before the first chunk).
 * PATCH appends one chunk at Upload-Offset (409 with the real offset if it
 * doesn't match); the store refuses before writing when the declared size is
 * over the per-file cap or the quota. The api then calls complete, which
 * sniffs the bytes, files the blob under a new id and returns BlobInfo.
 */
export const storeRoutes = {
  health: {
    method: "GET",
    path: "/health",
    grant: null,
    grantIn: "none",
    caller: "anyone",
    response: HealthResponse,
    successStatus: 200,
  },
  uploadStatus: {
    method: "HEAD",
    path: "/uploads/{uploadId}",
    grant: "upload",
    grantIn: "header",
    caller: "browser",
    response: null,
    successStatus: 200,
  },
  uploadChunk: {
    method: "PATCH",
    path: "/uploads/{uploadId}",
    grant: "upload",
    grantIn: "header",
    caller: "browser",
    response: null,
    successStatus: 204,
  },
  uploadAbort: {
    method: "DELETE",
    path: "/uploads/{uploadId}",
    grant: "upload",
    grantIn: "header",
    caller: "browser",
    response: null,
    successStatus: 204,
  },
  uploadComplete: {
    method: "POST",
    path: "/uploads/{uploadId}/complete",
    grant: "complete",
    grantIn: "header",
    caller: "api",
    response: BlobInfo,
    successStatus: 200,
  },
  blobInfo: {
    method: "GET",
    path: "/blobs/{blobId}",
    grant: "view",
    grantIn: "header",
    caller: "browser",
    response: BlobInfo,
    successStatus: 200,
  },
  blobRendition: {
    method: "GET",
    path: "/blobs/{blobId}/{rendition}",
    grant: "view",
    grantIn: "header-or-query",
    caller: "browser",
    response: null,
    successStatus: 200,
  },
  blobDelete: {
    method: "DELETE",
    path: "/blobs/{blobId}",
    grant: "delete",
    grantIn: "header",
    caller: "api",
    response: null,
    successStatus: 204,
  },
} as const satisfies Record<string, StoreRoute>;

export type StoreRouteName = keyof typeof storeRoutes;

/** Joins a route path onto the store's base URL, keeping any base path. */
export function storeUrl(storeBaseUrl: string, path: string): string {
  const base = storeBaseUrl.endsWith("/") ? storeBaseUrl : `${storeBaseUrl}/`;
  return new URL(path.replace(/^\/+/, ""), base).toString();
}

/** A URL a media element or new tab can open; the grant rides in the query. */
export function renditionUrl(
  storeBaseUrl: string,
  blobId: string,
  rendition: RenditionName,
  grant: string,
  options: { download?: boolean } = {},
): string {
  const url = new URL(storeUrl(storeBaseUrl, routePath(storeRoutes.blobRendition.path, { blobId, rendition })));
  url.searchParams.set(GRANT_QUERY_PARAM, grant);
  if (options.download) {
    url.searchParams.set(DOWNLOAD_QUERY_PARAM, "1");
  }
  return url.toString();
}
