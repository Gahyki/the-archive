import { ApiError, type ErrorCode } from "../contract/errors.js";

export type RequestSource = "api" | "store";
/** network: no answer at all. bad_response: an answer that doesn't match the contract. */
export type RequestErrorCode = ErrorCode | "network" | "bad_response";

/** A failed call to the api or the store. status is 0 when nothing answered. */
export class RequestError extends Error {
  readonly source: RequestSource;
  readonly status: number;
  readonly code: RequestErrorCode;
  /** The store's Upload-Offset on a 409, so an upload can carry on from there. */
  readonly offset: number | undefined;

  constructor(source: RequestSource, status: number, code: RequestErrorCode, message: string, offset?: number) {
    super(message);
    this.name = "RequestError";
    this.source = source;
    this.status = status;
    this.code = code;
    this.offset = offset;
  }
}

export function isAbortError(error: unknown): boolean {
  return error instanceof DOMException && error.name === "AbortError";
}

/** Builds a RequestError from an error answer, using its ApiError body when it has one. */
export function errorFromBody(source: RequestSource, status: number, bodyText: string, offset?: number): RequestError {
  let parsed: ApiError | null = null;
  try {
    const result = ApiError.safeParse(JSON.parse(bodyText));
    parsed = result.success ? result.data : null;
  } catch {
    parsed = null;
  }
  if (parsed) {
    return new RequestError(source, status, parsed.error.code, parsed.error.message, offset);
  }
  return new RequestError(source, status, codeForStatus(source, status), sentenceForStatus(source, status), offset);
}

/**
 * For answers without an ApiError body (HEAD, or a proxy's own page). A 413
 * there is something on the way refusing a request that large, not the store
 * or the api saying the file is too big.
 */
function codeForStatus(source: RequestSource, status: number): ErrorCode {
  switch (status) {
    case 401:
      return source === "store" ? "grant_refused" : "unauthenticated";
    case 403:
      return "forbidden";
    case 404:
      return "not_found";
    case 409:
      return "conflict";
    case 415:
      return "unsupported_type";
    case 502:
    case 503:
    case 504:
      return source === "store" ? "store_unavailable" : "internal";
    case 507:
      return "quota_exceeded";
    default:
      return status >= 500 ? "internal" : "invalid_request";
  }
}

/** The sentence for an answer without an ApiError body; describeError has its own for 401 and 5xx. */
function sentenceForStatus(source: RequestSource, status: number): string {
  const store = source === "store";
  switch (status) {
    case 403:
      return store ? "Your PC refused this request." : "Archive refused this request.";
    case 404:
      return store ? "Your PC doesn't have this any more." : "That isn't in Archive any more.";
    case 409:
      return store ? "Your PC refused this upload. Upload it again." : "That changed meanwhile. Reload and try again.";
    case 413:
      return "That was too large to send to your PC.";
    case 415:
      return "This type of file isn't accepted.";
    case 507:
      return "Your PC doesn't have room for this file right now.";
    default:
      return "Something went wrong. Try again.";
  }
}

/** Worth trying again: nothing answered, a chunk the store cut off (408), or a server-side failure that isn't about space. */
export function isRetryable(error: unknown): boolean {
  if (!(error instanceof RequestError)) {
    return false;
  }
  if (error.code === "network" || error.code === "store_unavailable" || error.code === "database_unavailable") {
    return true;
  }
  if (error.status === 408) {
    return true;
  }
  return error.status >= 500 && error.code !== "quota_exceeded" && error.code !== "not_implemented";
}

/** A sentence for people, not codes. */
export function describeError(error: unknown): string {
  if (isAbortError(error)) {
    return "Stopped.";
  }
  if (!(error instanceof RequestError)) {
    return error instanceof Error && error.message ? error.message : "Something went wrong.";
  }
  if (error.code === "network") {
    return error.source === "store"
      ? "Your PC can't be reached right now. It may be off."
      : "Can't reach Archive. Check your connection and try again.";
  }
  switch (error.code) {
    case "bad_response":
      return "Archive sent an answer this page doesn't understand. Reload and try again.";
    case "store_unavailable":
      return "Your PC can't be reached right now. It may be off.";
    case "database_unavailable":
      return "Archive's database isn't answering. Try again in a moment.";
    case "unauthenticated":
      return "You're signed out. Sign in again.";
    case "grant_refused":
      return "Access to this file ran out. Try again.";
    case "internal":
      return "Something went wrong. Try again.";
    default:
      return error.message || "Something went wrong.";
  }
}
