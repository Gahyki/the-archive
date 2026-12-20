import { z } from "zod";
import { IsoDateTime } from "./common.js";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

/** on: the store answered /health. off: it didn't, in time. unknown: no entry is stored yet. */
export const STATUS_STATES = ["on", "off", "unknown"] as const;
export const StatusState = z.enum(STATUS_STATES);
export type StatusState = ApiSchemas["StatusState"];

/** An entry older than this triggers one new check. */
export const STATUS_MAX_AGE_SECONDS = 60;

export const StatusResponse = z.object({
  state: StatusState,
  /** When the stored entry was checked; null while there is none. */
  checkedAt: IsoDateTime.nullable(),
  maxAgeSeconds: z.int().positive(),
});
export type StatusResponse = ApiSchemas["StatusResponse"];
