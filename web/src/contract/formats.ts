import { z } from "zod";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

export const ASSET_KINDS = ["image", "video", "audio", "pdf"] as const;
export const AssetKind = z.enum(ASSET_KINDS);
export type AssetKind = ApiSchemas["AssetKind"];

/**
 * Every accepted type. The store decides the real type by sniffing the bytes;
 * a declared type is only a hint used to refuse early and to scope the grant.
 */
export const ACCEPTED_MIMES = [
  "application/pdf",
  "image/jpeg",
  "image/png",
  "image/heic",
  "image/heif",
  "image/webp",
  "video/mp4",
  "video/quicktime",
  "audio/mpeg",
  "audio/mp4",
  "audio/aac",
] as const;
export const AcceptedMime = z.enum(ACCEPTED_MIMES);
export type AcceptedMime = ApiSchemas["AcceptedMime"];

type FormatInfo = { kind: AssetKind; extensions: readonly string[]; label: string };

export const FORMATS: Readonly<Record<AcceptedMime, FormatInfo>> = {
  "application/pdf": { kind: "pdf", extensions: ["pdf"], label: "PDF" },
  "image/jpeg": { kind: "image", extensions: ["jpg", "jpeg"], label: "JPEG image" },
  "image/png": { kind: "image", extensions: ["png"], label: "PNG image" },
  "image/heic": { kind: "image", extensions: ["heic"], label: "HEIC image" },
  "image/heif": { kind: "image", extensions: ["heif", "hif"], label: "HEIF image" },
  "image/webp": { kind: "image", extensions: ["webp"], label: "WebP image" },
  "video/mp4": { kind: "video", extensions: ["mp4", "m4v"], label: "MP4 video" },
  "video/quicktime": { kind: "video", extensions: ["mov", "qt"], label: "QuickTime video" },
  "audio/mpeg": { kind: "audio", extensions: ["mp3"], label: "MP3 audio" },
  "audio/mp4": { kind: "audio", extensions: ["m4a"], label: "M4A audio" },
  "audio/aac": { kind: "audio", extensions: ["aac"], label: "AAC audio" },
};

const MIME_ALIASES: Readonly<Record<string, AcceptedMime>> = {
  "image/jpg": "image/jpeg",
  "image/pjpeg": "image/jpeg",
  "image/heic-sequence": "image/heic",
  "image/heif-sequence": "image/heif",
  "video/x-m4v": "video/mp4",
  "audio/mp3": "audio/mpeg",
  "audio/x-mp3": "audio/mpeg",
  "audio/x-mpeg": "audio/mpeg",
  "audio/m4a": "audio/mp4",
  "audio/x-m4a": "audio/mp4",
  "audio/x-aac": "audio/aac",
  "audio/aacp": "audio/aac",
};

export function isAcceptedMime(value: string): value is AcceptedMime {
  return (ACCEPTED_MIMES as readonly string[]).includes(value);
}

export function kindOfMime(mime: AcceptedMime): AssetKind {
  return FORMATS[mime].kind;
}

/** Maps a type name, including common aliases, to an accepted type; null otherwise. */
export function toAcceptedMime(type: string): AcceptedMime | null {
  const base = type.split(";")[0]?.trim().toLowerCase() ?? "";
  if (isAcceptedMime(base)) {
    return base;
  }
  return MIME_ALIASES[base] ?? null;
}

export function mimeFromFileName(fileName: string): AcceptedMime | null {
  const dot = fileName.lastIndexOf(".");
  if (dot < 0) {
    return null;
  }
  const extension = fileName.slice(dot + 1).toLowerCase();
  for (const mime of ACCEPTED_MIMES) {
    if (FORMATS[mime].extensions.includes(extension)) {
      return mime;
    }
  }
  return null;
}

/**
 * The type a browser declares for a picked file. Browsers often report HEIC
 * and some audio as "" or application/octet-stream, so those fall back to the
 * extension. Any other type that isn't accepted is refused.
 */
export function declaredMimeFor(type: string, fileName: string): AcceptedMime | null {
  const base = type.split(";")[0]?.trim().toLowerCase() ?? "";
  if (base === "" || base === "application/octet-stream") {
    return mimeFromFileName(fileName);
  }
  return toAcceptedMime(base);
}
