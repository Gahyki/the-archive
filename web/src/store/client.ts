import type { ViewGrantResponse } from "../contract/assets.js";
import { BlobInfo, type RenditionName } from "../contract/blobs.js";
import { routePath } from "../contract/routes.js";
import {
  storeRoutes,
  storeUrl,
  UPLOAD_CHUNK_CONTENT_TYPE,
  UPLOAD_OFFSET_HEADER,
} from "../contract/storeRoutes.js";
import { errorFromBody, isAbortError, RequestError } from "../lib/requestError.js";
import { timeoutSignal } from "../lib/timeout.js";

/** Where one pending upload's bytes go, and the grant that lets them in. */
export type StoreUploadTarget = { storeUrl: string; uploadId: string; grant: string };

const NO_ANSWER = "No answer from your PC.";
const STOPPED_ANSWERING = "Your PC stopped answering.";
/** A chunk with no progress for this long is given up and sent again from the store's offset. */
export const CHUNK_STALL_MS = 60_000;
/** A HEAD with no answer in this long counts as no answer, so the retry path takes over. */
export const OFFSET_TIMEOUT_MS = 15_000;
/** Blob info with no answer in this long counts as no answer, so the viewer can say so and offer Try again. */
export const BLOB_INFO_TIMEOUT_MS = 15_000;

function bearer(grant: string): Record<string, string> {
  return { Authorization: `Bearer ${grant}` };
}

// Grants ride in the Authorization header; no cookies go to the store, and nothing is cached.
const STORE_FETCH: RequestInit = { credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer" };

async function storeFetch(fetcher: typeof fetch, url: string, init: RequestInit): Promise<Response> {
  try {
    return await fetcher(url, { ...STORE_FETCH, ...init });
  } catch (error) {
    if (isAbortError(error)) {
      throw error;
    }
    throw new RequestError("store", 0, "network", NO_ANSWER);
  }
}

function parseOffset(value: string | null): number | null {
  if (value === null || !/^\d+$/.test(value.trim())) {
    return null;
  }
  const offset = Number(value);
  return Number.isSafeInteger(offset) ? offset : null;
}

/** The store's live BlobInfo; the viewer picks what to show from this. */
export async function fetchBlobInfo(
  view: ViewGrantResponse,
  signal?: AbortSignal,
  fetcher: typeof fetch = (input, init) => globalThis.fetch(input, init),
  timeoutMs = BLOB_INFO_TIMEOUT_MS,
): Promise<BlobInfo> {
  const timed = timeoutSignal(signal, timeoutMs);
  try {
    return await readBlobInfo(view, timed.signal, fetcher);
  } catch (error) {
    // Ours, not the caller's: count it as no answer, whatever the browser calls the abort.
    throw timed.signal.aborted && !signal?.aborted ? new RequestError("store", 0, "network", NO_ANSWER) : error;
  } finally {
    timed.done();
  }
}

async function readBlobInfo(view: ViewGrantResponse, signal: AbortSignal, fetcher: typeof fetch): Promise<BlobInfo> {
  const url = storeUrl(view.storeUrl, routePath(storeRoutes.blobInfo.path, { blobId: view.blobId }));
  const response = await storeFetch(fetcher, url, {
    headers: { ...bearer(view.grant), Accept: "application/json" },
    signal,
  });
  if (!response.ok) {
    throw errorFromBody("store", response.status, await response.text().catch(() => ""));
  }
  let json: unknown;
  try {
    json = await response.json();
  } catch {
    throw new RequestError("store", response.status, "bad_response", "Your PC's answer wasn't JSON.");
  }
  const parsed = BlobInfo.safeParse(json);
  if (!parsed.success || parsed.data.blobId !== view.blobId) {
    throw new RequestError("store", response.status, "bad_response", "Your PC's answer didn't match the file.");
  }
  return parsed.data;
}

/** How much of a rendition readRenditionAt asks for. */
const READ_BYTES = 1024;

/**
 * Resolves once the store sends a rendition's bytes from offset on; throws a
 * RequestError when it can't. A player that failed on bytes the store does
 * send failed on the file, not the connection.
 */
export async function readRenditionAt(
  view: ViewGrantResponse,
  rendition: RenditionName,
  offset: number,
  signal?: AbortSignal,
  fetcher: typeof fetch = (input, init) => globalThis.fetch(input, init),
  timeoutMs = BLOB_INFO_TIMEOUT_MS,
): Promise<void> {
  const timed = timeoutSignal(signal, timeoutMs);
  try {
    const url = storeUrl(view.storeUrl, routePath(storeRoutes.blobRendition.path, { blobId: view.blobId, rendition }));
    const response = await storeFetch(fetcher, url, {
      headers: { ...bearer(view.grant), Range: `bytes=${offset}-${offset + READ_BYTES - 1}` },
      signal: timed.signal,
    });
    if (!response.ok) {
      throw errorFromBody("store", response.status, await response.text().catch(() => ""));
    }
    const reader = response.body?.getReader();
    try {
      await reader?.read();
    } catch (error) {
      throw isAbortError(error) ? error : new RequestError("store", 0, "network", STOPPED_ANSWERING);
    }
    await reader?.cancel().catch(() => {});
  } catch (error) {
    throw timed.signal.aborted && !signal?.aborted ? new RequestError("store", 0, "network", NO_ANSWER) : error;
  } finally {
    timed.done();
  }
}

function uploadUrl(target: StoreUploadTarget): string {
  return storeUrl(target.storeUrl, routePath(storeRoutes.uploadChunk.path, { uploadId: target.uploadId }));
}

/** How many bytes of the upload the store already has. */
export async function fetchUploadOffset(
  target: StoreUploadTarget,
  signal: AbortSignal,
  fetcher: typeof fetch = (input, init) => globalThis.fetch(input, init),
  timeoutMs = OFFSET_TIMEOUT_MS,
): Promise<number> {
  const timed = timeoutSignal(signal, timeoutMs);
  let response: Response;
  try {
    response = await storeFetch(fetcher, uploadUrl(target), {
      method: storeRoutes.uploadStatus.method,
      headers: bearer(target.grant),
      signal: timed.signal,
    });
  } catch (error) {
    // Ours, not the caller's: count it as no answer, whatever the browser calls the abort.
    throw timed.signal.aborted && !signal.aborted ? new RequestError("store", 0, "network", STOPPED_ANSWERING) : error;
  } finally {
    timed.done();
  }
  if (!response.ok) {
    throw errorFromBody("store", response.status, "");
  }
  const offset = parseOffset(response.headers.get(UPLOAD_OFFSET_HEADER));
  if (offset === null) {
    throw new RequestError("store", response.status, "bad_response", "Your PC didn't say how much it has.");
  }
  return offset;
}

/** Frees the store's space for an upload that won't finish. Best effort. */
export async function abortStoreUpload(
  target: StoreUploadTarget,
  fetcher: typeof fetch = (input, init) => globalThis.fetch(input, init),
): Promise<void> {
  await storeFetch(fetcher, uploadUrl(target), { method: storeRoutes.uploadAbort.method, headers: bearer(target.grant) });
}

/**
 * Sends one chunk starting at offset and gives the store's new offset. XHR,
 * not fetch, because only XHR reports upload progress. A 409 carries the
 * store's real offset in RequestError.offset.
 */
export function sendUploadChunk(
  target: StoreUploadTarget,
  offset: number,
  chunk: Blob,
  onProgress: (loaded: number) => void,
  signal: AbortSignal,
): Promise<number> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException("Cancelled.", "AbortError"));
      return;
    }
    const xhr = new XMLHttpRequest();
    let stalled = false;
    let watchdog: ReturnType<typeof setTimeout> | undefined;
    const arm = () => {
      clearTimeout(watchdog);
      watchdog = setTimeout(() => {
        stalled = true;
        xhr.abort();
      }, CHUNK_STALL_MS);
    };
    const onAbort = () => xhr.abort();
    signal.addEventListener("abort", onAbort, { once: true });
    const settle = () => {
      clearTimeout(watchdog);
      signal.removeEventListener("abort", onAbort);
    };
    xhr.open(storeRoutes.uploadChunk.method, uploadUrl(target));
    xhr.setRequestHeader("Authorization", `Bearer ${target.grant}`);
    xhr.setRequestHeader(UPLOAD_OFFSET_HEADER, String(offset));
    xhr.setRequestHeader("Content-Type", UPLOAD_CHUNK_CONTENT_TYPE);
    xhr.upload.onprogress = (event) => {
      arm();
      onProgress(event.loaded);
    };
    xhr.onload = () => {
      settle();
      const next = parseOffset(xhr.getResponseHeader(UPLOAD_OFFSET_HEADER));
      if (xhr.status >= 200 && xhr.status < 300) {
        if (next === null) {
          reject(new RequestError("store", xhr.status, "bad_response", "Your PC didn't say how much it has."));
        } else {
          resolve(next);
        }
        return;
      }
      reject(errorFromBody("store", xhr.status, xhr.responseText, next ?? undefined));
    };
    xhr.onerror = () => {
      settle();
      reject(new RequestError("store", 0, "network", NO_ANSWER));
    };
    xhr.onabort = () => {
      settle();
      reject(stalled ? new RequestError("store", 0, "network", STOPPED_ANSWERING) : new DOMException("Cancelled.", "AbortError"));
    };
    arm();
    xhr.send(chunk);
  });
}
