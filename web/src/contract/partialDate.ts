import { z } from "zod";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

export const MIN_YEAR = 1000;
export const MAX_YEAR = 9999;
const DAY_MS = 24 * 60 * 60 * 1000;

export function daysInMonth(year: number, month: number): number {
  return new Date(Date.UTC(year, month, 0)).getUTCDate();
}

/** When an asset was created: a year, a year and month, or a full date. Never a time. */
export const PartialDate = z
  .strictObject({
    year: z.int().min(MIN_YEAR).max(MAX_YEAR),
    month: z.int().min(1).max(12).optional(),
    day: z.int().min(1).max(31).optional(),
  })
  .refine((date) => date.day === undefined || date.month !== undefined, {
    message: "A day needs a month.",
    path: ["day"],
  })
  .refine(
    (date) => date.day === undefined || date.month === undefined || date.day <= daysInMonth(date.year, date.month),
    { message: "That month has fewer days.", path: ["day"] },
  );
export type PartialDate = ApiSchemas["PartialDate"];

export function samePartialDate(a: PartialDate | null, b: PartialDate | null): boolean {
  return a?.year === b?.year && a?.month === b?.month && a?.day === b?.day;
}

/** Whether even the first day the date could mean is after tomorrow (UTC), so no time zone makes it today. */
export function isInTheFuture(date: PartialDate, now: Date): boolean {
  return Date.UTC(date.year, (date.month ?? 1) - 1, date.day ?? 1) > now.getTime() + DAY_MS;
}

/** Newest first; a less precise date sorts after the more precise dates it contains. */
export function comparePartialDatesNewestFirst(a: PartialDate, b: PartialDate): number {
  if (a.year !== b.year) {
    return b.year - a.year;
  }
  if (a.month === undefined || b.month === undefined) {
    return a.month === b.month ? 0 : a.month === undefined ? 1 : -1;
  }
  if (a.month !== b.month) {
    return b.month - a.month;
  }
  if (a.day === undefined || b.day === undefined) {
    return a.day === b.day ? 0 : a.day === undefined ? 1 : -1;
  }
  return b.day - a.day;
}
