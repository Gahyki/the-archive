import { z } from "zod";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

/** Error codes for both the api and the store. */
export const ERROR_CODES = [
  "invalid_request",
  "unauthenticated",
  "forbidden",
  "not_found",
  "no_route",
  "conflict",
  "origin_refused",
  "private_folders_not_supported",
  "shared_folders_not_supported",
  "payload_too_large",
  "quota_exceeded",
  "unsupported_type",
  "grant_refused",
  "store_unavailable",
  "database_unavailable",
  "sign_in_unavailable",
  "not_implemented",
  "internal",
] as const;
export const ErrorCode = z.enum(ERROR_CODES);
export type ErrorCode = ApiSchemas["ErrorCode"];

export const ApiError = z.object({
  error: z.object({
    code: ErrorCode,
    message: z.string(),
  }),
});
export type ApiError = ApiSchemas["ApiError"];

export function errorBody(code: ErrorCode, message: string): ApiError {
  return { error: { code, message } };
}
