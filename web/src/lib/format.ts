import type { AssetKind } from "../contract/formats.js";
import type { PartialDate } from "../contract/partialDate.js";

/** Under this many seconds is "just now". */
const JUST_NOW_SECONDS = 5;

/** "just now", "12 s ago", "3 min ago", "5 h ago", "2 days ago". */
export function formatAgo(seconds: number): string {
  const whole = Math.max(0, Math.floor(seconds));
  if (whole < JUST_NOW_SECONDS) {
    return "just now";
  }
  if (whole < 60) {
    return `${whole} s ago`;
  }
  const minutes = Math.floor(whole / 60);
  if (minutes < 60) {
    return `${minutes} min ago`;
  }
  const hours = Math.floor(minutes / 60);
  if (hours < 48) {
    return `${hours} h ago`;
  }
  const days = Math.floor(hours / 24);
  return `${days} days ago`;
}

/** Seconds since an ISO time, never negative (the server's clock may be ahead). */
export function secondsSince(iso: string, nowMs: number): number {
  const then = Date.parse(iso);
  return Number.isNaN(then) ? 0 : Math.max(0, Math.floor((nowMs - then) / 1000));
}

/** "2010", "June 2010", "15 June 2010" (in the given locale). No time zone can move it. */
export function formatPartialDateLong(date: PartialDate, locale?: string): string {
  if (date.month === undefined) {
    return String(date.year);
  }
  const utc = new Date(Date.UTC(date.year, date.month - 1, date.day ?? 1));
  // Years below 100 aren't allowed, so Date.UTC's 19xx mapping never applies.
  const options: Intl.DateTimeFormatOptions =
    date.day === undefined
      ? { timeZone: "UTC", year: "numeric", month: "long" }
      : { timeZone: "UTC", year: "numeric", month: "long", day: "numeric" };
  return new Intl.DateTimeFormat(locale, options).format(utc);
}

export function formatDateTime(iso: string, locale?: string, timeZone?: string): string {
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeStyle: "short", timeZone }).format(new Date(iso));
}

/** The day of a time, as formatPartialDateLong writes a full date: "June 15, 2010". */
export function formatDate(iso: string, locale?: string, timeZone?: string): string {
  return new Intl.DateTimeFormat(locale, { year: "numeric", month: "long", day: "numeric", timeZone }).format(new Date(iso));
}

/** What the capturedOn field is called for this kind of file. */
export function capturedOnLabel(kind: AssetKind): string {
  return kind === "image" || kind === "video" ? "Date taken" : "Date made";
}

const MONTH_NAMES = Array.from({ length: 12 }, (_, index) =>
  new Intl.DateTimeFormat("en", { month: "long", timeZone: "UTC" }).format(new Date(Date.UTC(2000, index, 1))),
);

export function monthName(month: number): string {
  return MONTH_NAMES[month - 1] ?? String(month);
}
