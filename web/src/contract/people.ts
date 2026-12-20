import { z } from "zod";
import { hasControlCharacters, Uuid } from "./common.js";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

export const MAX_PERSON_NAME_LENGTH = 80;
export const MAX_PEOPLE_PER_ASSET = 50;

/** The stored, displayed form: NFC, single spaces, trimmed. */
export function normalizePersonName(name: string): string {
  return name.normalize("NFC").replace(/\s+/gu, " ").trim();
}

/** Two names with the same key are the same person. */
export function personKey(name: string): string {
  return normalizePersonName(name).normalize("NFKC").toLowerCase();
}

export const PersonName = z
  .string()
  .overwrite(normalizePersonName)
  .min(1, "Enter a name.")
  .max(MAX_PERSON_NAME_LENGTH, `Use at most ${MAX_PERSON_NAME_LENGTH} characters.`)
  .refine((name) => !hasControlCharacters(name), "Names cannot contain control characters.");

export const Person = z.object({
  id: Uuid,
  name: z.string(),
});
export type Person = ApiSchemas["Person"];

export const PeopleQuery = z.object({
  q: z.string().max(MAX_PERSON_NAME_LENGTH).optional(),
  limit: z.coerce.number().int().min(1).max(50).default(20),
});
export type PeopleQuery = z.infer<typeof PeopleQuery>;

export const PeopleListResponse = z.object({ people: z.array(Person) });
export type PeopleListResponse = ApiSchemas["PeopleListResponse"];
