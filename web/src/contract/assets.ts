import { z } from "zod";
import { BlobId, DerivativeState } from "./blobs.js";
import { DisplayName, HttpUrl, IsoDateTime, Uuid } from "./common.js";
import { Folder } from "./folders.js";
import { AcceptedMime, AssetKind } from "./formats.js";
import { PartialDate } from "./partialDate.js";
import { MAX_PEOPLE_PER_ASSET, Person, PersonName } from "./people.js";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

/** file: pre-filled from the file's own metadata. user: set or edited by someone. */
export const CAPTURED_ON_SOURCES = ["file", "user"] as const;
export const CapturedOnSource = z.enum(CAPTURED_ON_SOURCES);
export type CapturedOnSource = ApiSchemas["CapturedOnSource"];

export const Asset = z.object({
  id: Uuid,
  folderId: Uuid,
  name: z.string(),
  kind: AssetKind,
  mime: AcceptedMime,
  size: z.int().nonnegative(),
  uploadedAt: IsoDateTime,
  uploaderSub: z.string().min(1),
  uploaderEmail: z.string(),
  capturedOn: PartialDate.nullable(),
  capturedOnSource: CapturedOnSource.nullable(),
  people: z.array(Person),
  derivative: DerivativeState,
});
export type Asset = ApiSchemas["Asset"];

export const DEFAULT_ASSET_PAGE_SIZE = 100;
export const MAX_ASSET_PAGE_SIZE = 500;

/** cursor: nextCursor from the previous page, as is. */
export const AssetListQuery = z.object({
  cursor: z.string().min(1).max(2048).optional(),
  limit: z.coerce.number().int().min(1).max(MAX_ASSET_PAGE_SIZE).default(DEFAULT_ASSET_PAGE_SIZE),
});
export type AssetListQuery = z.infer<typeof AssetListQuery>;

/** One page of a folder's assets in the order of sort.ts. nextCursor null (or absent): the last page. */
export const AssetListResponse = z.object({
  folder: Folder,
  assets: z.array(Asset),
  nextCursor: z.string().min(1).nullable().optional(),
});
export type AssetListResponse = ApiSchemas["AssetListResponse"];

/** Rename and move. Tags have their own route because their rights differ. */
export const UpdateAssetRequest = z
  .strictObject({
    name: DisplayName.optional(),
    folderId: Uuid.optional(),
  })
  .refine((body) => body.name !== undefined || body.folderId !== undefined, "Send a new name or a new folder.");
export type UpdateAssetRequest = ApiSchemas["UpdateAssetRequest"];

/** Replaces the asset's tags. people are names; the api finds or creates each person. */
export const SetTagsRequest = z.strictObject({
  capturedOn: PartialDate.nullable(),
  people: z.array(PersonName).max(MAX_PEOPLE_PER_ASSET),
});
export type SetTagsRequest = ApiSchemas["SetTagsRequest"];

/** What the browser needs to fetch one asset's bytes from the store. */
export const ViewGrantResponse = z.object({
  assetId: Uuid,
  blobId: BlobId,
  storeUrl: HttpUrl,
  grant: z.string().min(1),
  expiresAt: IsoDateTime,
});
export type ViewGrantResponse = ApiSchemas["ViewGrantResponse"];
