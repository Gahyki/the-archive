import type { ArchiveApi } from "../api/client.js";
import { RequestError } from "../lib/requestError.js";
import { timeoutSignal } from "../lib/timeout.js";
import { abortStoreUpload, fetchUploadOffset, sendUploadChunk } from "../store/client.js";
import type { UploadTransport } from "./engine.js";

/**
 * The api waits up to 30 s for the store to check the whole file, so this is
 * generous; past it the complete counts as no answer and is asked again.
 */
export const COMPLETE_TIMEOUT_MS = 90_000;

/** The browser's uploads: the api for grants and completion, the store directly for bytes. */
export function createUploadTransport(api: ArchiveApi, completeTimeoutMs = COMPLETE_TIMEOUT_MS): UploadTransport {
  return {
    create: (request, signal) => api.createUpload(request, signal),
    renew: (uploadId, signal) => api.renewUpload(uploadId, signal),
    complete: async (uploadId, signal) => {
      const timed = timeoutSignal(signal, completeTimeoutMs);
      try {
        return await api.completeUpload(uploadId, timed.signal);
      } catch (error) {
        // Ours, not the caller's: no answer, which the upload asks again, never a cancel.
        throw timed.signal.aborted && !signal.aborted ? new RequestError("api", 0, "network", "No answer from Archive.") : error;
      } finally {
        timed.done();
      }
    },
    cancel: async (uploadId) => {
      await api.cancelUpload(uploadId);
    },
    offset: (target, signal) => fetchUploadOffset(target, signal),
    sendChunk: sendUploadChunk,
    abort: (target) => abortStoreUpload(target),
  };
}
