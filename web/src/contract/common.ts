import { z } from "zod";

export const Uuid = z.uuid();

export const IsoDateTime = z.iso.datetime({ offset: true });

export const HttpUrl = z.url({ protocol: /^https?$/ });

const CONTROL_CHARACTERS = /[\p{Cc}\p{Cs}]/u;

/** Control characters, and half of a UTF-16 pair, which the api refuses too. */
export function hasControlCharacters(text: string): boolean {
  return CONTROL_CHARACTERS.test(text);
}

export const MAX_NAME_LENGTH = 255;

/** A folder or asset name. Display only: never used as a path anywhere. */
export const DisplayName = z
  .string()
  .normalize("NFC")
  .trim()
  .min(1, "Enter a name.")
  .max(MAX_NAME_LENGTH, `Use at most ${MAX_NAME_LENGTH} characters.`)
  .refine(
    (name) => !hasControlCharacters(name) && !/[/\\]/.test(name),
    "Names cannot contain / or \\ or control characters.",
  )
  .refine((name) => name !== "." && name !== "..", "Choose a different name.");
