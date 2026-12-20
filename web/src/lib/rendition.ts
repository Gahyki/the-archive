import type { BlobInfo } from "../contract/blobs.js";
import type { AssetKind } from "../contract/formats.js";

/**
 * Which copy the viewer shows, from the store's live BlobInfo (never the
 * api's Asset.derivative, which can lag). show: play or show that rendition.
 * pending: the store is still making a copy. none: there is no copy every
 * browser can show; the original can still be tried or downloaded.
 */
export type RenditionChoice =
  | { kind: "show"; rendition: "original" | "display"; mime: string }
  | { kind: "pending" }
  | { kind: "none"; reason: "failed" | "no-transcoder" | "missing" };

export function chooseRendition(info: BlobInfo): RenditionChoice {
  const display = info.renditions.display;
  if (display) {
    return { kind: "show", rendition: "display", mime: display.mime };
  }
  switch (info.derivative) {
    case "not-needed":
      return { kind: "show", rendition: "original", mime: info.mime };
    case "pending":
      return { kind: "pending" };
    case "ready":
      return { kind: "none", reason: "missing" };
    default:
      return { kind: "none", reason: info.derivative };
  }
}

/** Photos are shown, recordings played: "viewable copy" or "playable copy". */
export function copyName(kind: AssetKind): string {
  return kind === "image" ? "viewable copy" : "playable copy";
}

export function noCopyMessage(reason: "failed" | "no-transcoder" | "missing", kind: AssetKind): string {
  const copy = copyName(kind);
  switch (reason) {
    case "failed":
      return `Making a ${copy} failed. The original is kept.`;
    case "no-transcoder":
      return `No ${copy} yet. Your PC can't convert this file until ffmpeg is installed.`;
    default:
      return `No ${copy} yet.`;
  }
}
