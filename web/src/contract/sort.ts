import type { Asset } from "./assets.js";
import { comparePartialDatesNewestFirst } from "./partialDate.js";

export type SortableAsset = Pick<Asset, "id" | "name" | "uploadedAt" | "capturedOn">;

/** Lower case, with accents and other marks dropped (NFKD). */
function foldName(name: string): string {
  return name.toLowerCase().normalize("NFKD").replace(/\p{M}+/gu, "");
}

function isDigit(code: number): boolean {
  return code >= 48 && code <= 57;
}

function digitsEnd(text: string, start: number): number {
  let end = start;
  while (end < text.length && isDigit(text.charCodeAt(end))) {
    end += 1;
  }
  return end;
}

function compareNumbers(x: string, y: string): number {
  const a = x.replace(/^0+/, "");
  const b = y.replace(/^0+/, "");
  if (a.length !== b.length) {
    return a.length - b.length;
  }
  return a < b ? -1 : a > b ? 1 : 0;
}

/**
 * The api's NameOrder, exactly: folded names character by character by UTF-16
 * code, except that runs of ASCII digits compare as numbers.
 */
export function compareNameOrder(left: string, right: string): number {
  const x = foldName(left);
  const y = foldName(right);
  let i = 0;
  let j = 0;
  while (i < x.length && j < y.length) {
    const c = x.charCodeAt(i);
    const d = y.charCodeAt(j);
    if (isDigit(c) && isDigit(d)) {
      const endX = digitsEnd(x, i);
      const endY = digitsEnd(y, j);
      const byNumber = compareNumbers(x.slice(i, endX), y.slice(j, endY));
      if (byNumber !== 0) {
        return byNumber;
      }
      i = endX;
      j = endY;
    } else {
      if (c !== d) {
        return c - d;
      }
      i += 1;
      j += 1;
    }
  }
  return x.length - i - (y.length - j);
}

function compareNames(a: SortableAsset, b: SortableAsset): number {
  const byName = compareNameOrder(a.name, b.name);
  if (byName !== 0) {
    return byName;
  }
  if (a.name !== b.name) {
    return a.name < b.name ? -1 : 1;
  }
  return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
}

function compareUploadsNewestFirst(a: SortableAsset, b: SortableAsset): number {
  return Date.parse(b.uploadedAt) - Date.parse(a.uploadedAt);
}

/**
 * The one listing order: assets with capturedOn first, newest first (a
 * year-only date after the full dates of that year); then assets without it.
 * Whenever capturedOn doesn't decide (equal dates, or none), the newest upload
 * comes first. Then the name (compareNameOrder), then the exact name, then id.
 */
export function compareAssets(a: SortableAsset, b: SortableAsset): number {
  if (a.capturedOn && b.capturedOn) {
    return (
      comparePartialDatesNewestFirst(a.capturedOn, b.capturedOn) || compareUploadsNewestFirst(a, b) || compareNames(a, b)
    );
  }
  if (a.capturedOn || b.capturedOn) {
    return a.capturedOn ? -1 : 1;
  }
  return compareUploadsNewestFirst(a, b) || compareNames(a, b);
}

export function sortAssets<T extends SortableAsset>(assets: readonly T[]): T[] {
  return [...assets].sort(compareAssets);
}
