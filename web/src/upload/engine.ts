import type { Asset } from "../contract/assets.js";
import { DisplayName } from "../contract/common.js";
import { declaredMimeFor } from "../contract/formats.js";
import type { CreateUploadRequest, UploadGrantResponse } from "../contract/uploads.js";
import { describeError, isAbortError, isRetryable, RequestError } from "../lib/requestError.js";
import type { StoreUploadTarget } from "../store/client.js";

/** The parts of a File an upload reads. */
export type UploadFile = {
  readonly name: string;
  readonly size: number;
  readonly type: string;
  slice(start?: number, end?: number): Blob;
};

/** The api and store calls an upload makes; the browser one is in transport.ts. */
export interface UploadTransport {
  create(request: CreateUploadRequest, signal: AbortSignal): Promise<UploadGrantResponse>;
  renew(uploadId: string, signal: AbortSignal): Promise<UploadGrantResponse>;
  complete(uploadId: string, signal: AbortSignal): Promise<Asset>;
  cancel(uploadId: string): Promise<void>;
  offset(target: StoreUploadTarget, signal: AbortSignal): Promise<number>;
  sendChunk(
    target: StoreUploadTarget,
    offset: number,
    chunk: Blob,
    onProgress: (loaded: number) => void,
    signal: AbortSignal,
  ): Promise<number>;
  abort(target: StoreUploadTarget): Promise<void>;
}

export type UploadPhase = "starting" | "sending" | "finishing";

export type UploadOptions = {
  signal: AbortSignal;
  onPhase?: (phase: UploadPhase) => void;
  onProgress?: (sent: number, total: number) => void;
  /** A failed upload to carry on from where the store has it. */
  resume?: UploadGrantResponse | null;
  sleep?: (ms: number, signal: AbortSignal) => Promise<void>;
  now?: () => number;
  /** Tries per step before giving up; each wait doubles from 1 s. */
  attempts?: number;
};

/** Renew the upload grant when less than this is left. */
export const GRANT_RENEW_MARGIN_MS = 2 * 60 * 1000;
const DEFAULT_ATTEMPTS = 5;
const MAX_BACKOFF_MS = 15_000;

/** resume is set when trying again can carry on from where this stopped. */
export class UploadFailedError extends Error {
  readonly resume: UploadGrantResponse | null;

  constructor(message: string, cause: unknown, resume: UploadGrantResponse | null) {
    super(message, { cause });
    this.name = "UploadFailedError";
    this.resume = resume;
  }
}

const UPLOAD_REFUSED = "Your PC kept refusing this upload. Try again.";

export const ACCEPTED_SUMMARY = "Archive takes PDFs, photos (JPEG, PNG, HEIC/HEIF, WebP), videos (MP4, MOV) and audio (MP3, M4A, AAC).";
/** As the api and the store say it; ACCEPTED_SUMMARY is already on the page. */
export const TYPE_REFUSED = "This type of file isn't accepted.";

export type PreparedUpload = { ok: true; request: CreateUploadRequest } | { ok: false; message: string };

/** Checks a picked file before asking the api. The store still checks the bytes. */
export function prepareUpload(file: Pick<UploadFile, "name" | "size" | "type">, folderId: string): PreparedUpload {
  if (file.size <= 0) {
    return { ok: false, message: "This file is empty." };
  }
  const mime = declaredMimeFor(file.type, file.name);
  if (!mime) {
    return { ok: false, message: TYPE_REFUSED };
  }
  const name = DisplayName.safeParse(file.name);
  if (!name.success) {
    return { ok: false, message: name.error.issues[0]?.message ?? "This file's name can't be used." };
  }
  return { ok: true, request: { folderId, name: name.data, size: file.size, mime } };
}

export function backoffMs(failures: number): number {
  return Math.min(MAX_BACKOFF_MS, 1000 * 2 ** Math.max(0, failures - 1));
}

export function abortableSleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException("Cancelled.", "AbortError"));
      return;
    }
    const timer = setTimeout(() => {
      signal.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      clearTimeout(timer);
      reject(new DOMException("Cancelled.", "AbortError"));
    };
    signal.addEventListener("abort", onAbort, { once: true });
  });
}

function isOffsetConflict(error: unknown): error is RequestError & { offset: number } {
  return error instanceof RequestError && error.source === "store" && error.status === 409 && error.offset !== undefined;
}

function isGrantRefused(error: unknown): boolean {
  return error instanceof RequestError && error.source === "store" && error.code === "grant_refused";
}

function storeTarget(upload: UploadGrantResponse): StoreUploadTarget {
  return { storeUrl: upload.storeUrl, uploadId: upload.upload.id, grant: upload.grant };
}

/** Lets the upload go on both sides. */
export function releaseUpload(transport: UploadTransport, upload: UploadGrantResponse) {
  void Promise.allSettled([transport.abort(storeTarget(upload)), transport.cancel(upload.upload.id)]);
}

/**
 * Sends one file to the store in chunks, then asks the api to finish it.
 * A wrong offset (409) carries on from the store's offset; no answer, a chunk
 * the store cut off (408) or a server failure waits, asks the store how much
 * it has (HEAD) and carries on; a refused grant is renewed. Cancelling, or a
 * failure trying again can't fix, releases the upload on both sides; a cancel
 * that comes after the api filed the file gives the file.
 */
export async function runUpload(
  file: UploadFile,
  folderId: string,
  transport: UploadTransport,
  options: UploadOptions,
): Promise<Asset> {
  const prepared = prepareUpload(file, folderId);
  if (!prepared.ok) {
    throw new UploadFailedError(prepared.message, null, null);
  }
  const { signal } = options;
  const sleep = options.sleep ?? abortableSleep;
  const now = options.now ?? Date.now;
  const attempts = options.attempts ?? DEFAULT_ATTEMPTS;
  const total = file.size;

  options.onPhase?.("starting");
  let grant: UploadGrantResponse;
  try {
    grant = options.resume
      ? await transport.renew(options.resume.upload.id, signal)
      : await transport.create(prepared.request, signal);
  } catch (error) {
    if (isAbortError(error) || signal.aborted) {
      if (options.resume) {
        releaseUpload(transport, options.resume);
      }
      throw new DOMException("Cancelled.", "AbortError");
    }
    const resume = options.resume && isRetryable(error) ? options.resume : null;
    throw new UploadFailedError(describeError(error), error, resume);
  }
  const uploadId = grant.upload.id;
  const target = () => storeTarget(grant);
  let finishing = false;

  try {
    options.onPhase?.("sending");
    let offset: number | null = options.resume ? null : 0;
    let failures = 0;
    let renewals = 0;
    while (true) {
      if (signal.aborted) {
        throw new DOMException("Cancelled.", "AbortError");
      }
      try {
        if (Date.parse(grant.grantExpiresAt) - now() < GRANT_RENEW_MARGIN_MS) {
          grant = await transport.renew(uploadId, signal);
        }
        if (offset === null) {
          offset = await transport.offset(target(), signal);
        }
        options.onProgress?.(Math.min(offset, total), total);
        if (offset >= total) {
          break;
        }
        const start = offset;
        const end = Math.min(total, start + grant.chunkBytes);
        const next = await transport.sendChunk(
          target(),
          start,
          file.slice(start, end),
          (loaded) => options.onProgress?.(Math.min(total, start + loaded), total),
          signal,
        );
        if (next <= start) {
          throw new RequestError("store", 0, "bad_response", "Your PC didn't take the chunk.");
        }
        offset = next;
        failures = 0;
        renewals = 0;
      } catch (error) {
        if (isAbortError(error) || signal.aborted) {
          throw new DOMException("Cancelled.", "AbortError");
        }
        if (isOffsetConflict(error)) {
          failures += 1;
          if (failures >= attempts) {
            throw error;
          }
          offset = error.offset;
          continue;
        }
        if (isGrantRefused(error) && renewals < 2) {
          renewals += 1;
          grant = await transport.renew(uploadId, signal);
          continue;
        }
        if (!isRetryable(error)) {
          throw error;
        }
        failures += 1;
        if (failures >= attempts) {
          throw error;
        }
        await sleep(backoffMs(failures), signal);
        offset = null;
      }
    }

    options.onPhase?.("finishing");
    finishing = true;
    for (let tries = 1; ; tries += 1) {
      try {
        return await transport.complete(uploadId, signal);
      } catch (error) {
        if (isAbortError(error) || signal.aborted || !isRetryable(error) || tries >= attempts) {
          throw error;
        }
        await sleep(backoffMs(tries), signal);
      }
    }
  } catch (error) {
    if (isAbortError(error) || signal.aborted) {
      if (finishing) {
        return await cancelFinishing(transport, grant);
      }
      releaseUpload(transport, grant);
      throw new DOMException("Cancelled.", "AbortError");
    }
    if (isRetryable(error)) {
      throw new UploadFailedError(describeError(error), error, grant);
    }
    releaseUpload(transport, grant);
    throw new UploadFailedError(isGrantRefused(error) ? UPLOAD_REFUSED : describeError(error), error, null);
  }
}

/** Once the api has filed the file, its cancel is refused (409): ask complete again, which gives the file. */
async function cancelFinishing(transport: UploadTransport, upload: UploadGrantResponse): Promise<Asset> {
  try {
    await transport.cancel(upload.upload.id);
  } catch (error) {
    if (error instanceof RequestError && error.status === 409) {
      try {
        return await transport.complete(upload.upload.id, new AbortController().signal);
      } catch (again) {
        throw new UploadFailedError(error.message, again, null);
      }
    }
  }
  void transport.abort(storeTarget(upload)).catch(() => undefined);
  throw new DOMException("Cancelled.", "AbortError");
}
