import { z } from "zod";
import { DisplayName, HttpUrl, IsoDateTime, Uuid } from "./common.js";
import { AcceptedMime } from "./formats.js";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

/** The most one PATCH may carry, the store's limit. */
const MAX_UPLOAD_CHUNK_BYTES = 64 * 1024 ** 2;

export const UPLOAD_STATUSES = ["pending", "completed", "cancelled"] as const;
export const UploadStatus = z.enum(UPLOAD_STATUSES);
export type UploadStatus = ApiSchemas["UploadStatus"];

export const UploadRecord = z.object({
  id: Uuid,
  folderId: Uuid,
  name: z.string(),
  size: z.int().positive(),
  mime: AcceptedMime,
  status: UploadStatus,
  createdAt: IsoDateTime,
  expiresAt: IsoDateTime,
  assetId: Uuid.nullable(),
});
export type UploadRecord = ApiSchemas["UploadRecord"];

export const CreateUploadRequest = z.strictObject({
  folderId: Uuid,
  name: DisplayName,
  size: z.int().positive().max(Number.MAX_SAFE_INTEGER),
  /** Declared by the client (see declaredMimeFor in formats.ts); the store checks the bytes. */
  mime: AcceptedMime,
});
export type CreateUploadRequest = ApiSchemas["CreateUploadRequest"];

/** Returned by create and by renew (a fresh grant to resume the same upload). */
export const UploadGrantResponse = z.object({
  upload: UploadRecord,
  storeUrl: HttpUrl,
  grant: z.string().min(1),
  grantExpiresAt: IsoDateTime,
  chunkBytes: z.int().positive().max(MAX_UPLOAD_CHUNK_BYTES),
});
export type UploadGrantResponse = ApiSchemas["UploadGrantResponse"];
