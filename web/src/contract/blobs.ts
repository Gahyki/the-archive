import { z } from "zod";
import { AcceptedMime, AssetKind } from "./formats.js";
import { PartialDate } from "./partialDate.js";
import type { components } from "./store.gen.js";

type StoreSchemas = components["schemas"];

/** Store-generated: 128 random bits as lowercase hex. Never derived from a user's name or path. */
export const BLOB_ID_PATTERN = /^[0-9a-f]{32}$/;
export const BlobId = z.string().regex(BLOB_ID_PATTERN);

/**
 * not-needed: the original plays in every browser.
 * pending: the store is making a playable copy.
 * ready: a playable copy exists (rendition "display").
 * failed: making the copy failed; the original is kept.
 * no-transcoder: the store has no ffmpeg; the original is kept ("no playable copy yet").
 */
export const DERIVATIVE_STATES = ["not-needed", "pending", "ready", "failed", "no-transcoder"] as const;
export const DerivativeState = z.enum(DERIVATIVE_STATES);
export type DerivativeState = StoreSchemas["DerivativeState"];

/** original: the uploaded bytes. display: the browser-friendly copy. poster: a small JPEG. */
export const RENDITION_NAMES = ["original", "display", "poster"] as const;
export const RenditionName = z.enum(RENDITION_NAMES);
export type RenditionName = StoreSchemas["RenditionName"];

export const RenditionInfo = z.object({
  mime: z.string(),
  size: z.int().nonnegative(),
});
export type RenditionInfo = StoreSchemas["RenditionInfo"];

/** What the store knows about one blob. */
export const BlobInfo = z.object({
  blobId: BlobId,
  kind: AssetKind,
  mime: AcceptedMime,
  size: z.int().nonnegative(),
  /** The local day it was taken, from the file's own metadata, if any (docs/architecture.md, store). */
  capturedOn: PartialDate.nullable(),
  derivative: DerivativeState,
  renditions: z.object({
    original: RenditionInfo,
    display: RenditionInfo.optional(),
    poster: RenditionInfo.optional(),
  }),
});
export type BlobInfo = StoreSchemas["BlobInfo"];
