import type { z } from "zod";
import type { ApiRoute } from "../contract/apiRoutes.js";
import { apiRoutes } from "../contract/apiRoutes.js";
import type { CreateFolderRequest, UpdateFolderRequest } from "../contract/folders.js";
import type { SetTagsRequest, UpdateAssetRequest } from "../contract/assets.js";
import type { PeopleQuery } from "../contract/people.js";
import { routePath } from "../contract/routes.js";
import type { CreateUploadRequest } from "../contract/uploads.js";
import { errorFromBody, isAbortError, RequestError } from "../lib/requestError.js";

type ResponseOf<R extends ApiRoute> = R["response"] extends z.ZodType ? z.output<R["response"]> : undefined;

export type CallOptions = {
  params?: Readonly<Record<string, string>>;
  body?: unknown;
  query?: Readonly<Record<string, string | number | undefined>>;
  signal?: AbortSignal | undefined;
};

export type ApiClientOptions = {
  /** Same-origin by default: the app and its /api share one origin (Vite's proxy now, Vercel later). */
  baseUrl?: string;
  fetch?: typeof fetch;
};

/**
 * Calls one api route from contract/apiRoutes.ts. The body is checked against
 * the route's schema before sending, and the answer against its response
 * schema; anything else is a RequestError.
 */
export function createApiCaller(options: ApiClientOptions = {}) {
  const baseUrl = options.baseUrl ?? "";
  const fetcher = options.fetch ?? ((input, init) => globalThis.fetch(input, init));
  return async function call<R extends ApiRoute>(route: R, callOptions: CallOptions = {}): Promise<ResponseOf<R>> {
    let url = `${baseUrl}${routePath(route.path, callOptions.params)}`;
    if (callOptions.query) {
      const search = new URLSearchParams();
      for (const [key, value] of Object.entries(callOptions.query)) {
        if (value !== undefined) {
          search.set(key, String(value));
        }
      }
      const text = search.toString();
      url = text ? `${url}?${text}` : url;
    }
    const headers: Record<string, string> = { Accept: "application/json" };
    let body: string | undefined;
    if (route.body) {
      const checked = route.body.safeParse(callOptions.body);
      if (!checked.success) {
        throw new RequestError("api", 0, "invalid_request", checked.error.issues[0]?.message ?? "Check what you entered.");
      }
      body = JSON.stringify(checked.data);
      headers["Content-Type"] = "application/json";
    }
    let response: Response;
    try {
      response = await fetcher(url, {
        method: route.method,
        headers,
        body,
        credentials: "same-origin",
        signal: callOptions.signal,
      });
    } catch (error) {
      if (isAbortError(error)) {
        throw error;
      }
      throw new RequestError("api", 0, "network", "No answer from Archive.");
    }
    if (!response.ok) {
      throw errorFromBody("api", response.status, await safeText(response));
    }
    if (route.response === null) {
      return undefined as ResponseOf<R>;
    }
    let json: unknown;
    try {
      json = await response.json();
    } catch (error) {
      if (isAbortError(error)) {
        throw error;
      }
      throw new RequestError("api", response.status, "bad_response", "The answer wasn't JSON.");
    }
    const parsed = route.response.safeParse(json);
    if (!parsed.success) {
      throw new RequestError("api", response.status, "bad_response", "The answer didn't match the contract.");
    }
    return parsed.data as ResponseOf<R>;
  };
}

async function safeText(response: Response): Promise<string> {
  try {
    return await response.text();
  } catch {
    return "";
  }
}

/** One function per api route, typed from openapi/api.yaml (contract/). */
export function createArchiveApi(options: ApiClientOptions = {}) {
  const call = createApiCaller(options);
  const r = apiRoutes;
  return {
    me: (signal?: AbortSignal) => call(r.me, { signal }),
    signOut: () => call(r.signOut),
    status: (signal?: AbortSignal) => call(r.status, { signal }),
    listFolders: (signal?: AbortSignal) => call(r.listFolders, { signal }),
    createFolder: (body: CreateFolderRequest) => call(r.createFolder, { body }),
    updateFolder: (folderId: string, body: UpdateFolderRequest) =>
      call(r.updateFolder, { params: { folderId }, body }),
    deleteFolder: (folderId: string) => call(r.deleteFolder, { params: { folderId } }),
    listAssets: (folderId: string, page: { cursor?: string | undefined }, signal?: AbortSignal) =>
      call(r.listAssets, { params: { folderId }, query: { cursor: page.cursor }, signal }),
    getAsset: (assetId: string, signal?: AbortSignal) => call(r.getAsset, { params: { assetId }, signal }),
    updateAsset: (assetId: string, body: UpdateAssetRequest) => call(r.updateAsset, { params: { assetId }, body }),
    deleteAsset: (assetId: string) => call(r.deleteAsset, { params: { assetId } }),
    viewAsset: (assetId: string, signal?: AbortSignal) => call(r.viewAsset, { params: { assetId }, signal }),
    setTags: (assetId: string, body: SetTagsRequest) => call(r.setTags, { params: { assetId }, body }),
    listPeople: (query: Partial<PeopleQuery>, signal?: AbortSignal) => call(r.listPeople, { query, signal }),
    createUpload: (body: CreateUploadRequest, signal?: AbortSignal) => call(r.createUpload, { body, signal }),
    renewUpload: (uploadId: string, signal?: AbortSignal) => call(r.renewUpload, { params: { uploadId }, signal }),
    completeUpload: (uploadId: string, signal?: AbortSignal) =>
      call(r.completeUpload, { params: { uploadId }, signal }),
    cancelUpload: (uploadId: string) => call(r.cancelUpload, { params: { uploadId } }),
  };
}

export type ArchiveApi = ReturnType<typeof createArchiveApi>;
