import { MAX_PEOPLE_PER_ASSET, type Person, PersonName, personKey } from "../contract/people.js";

export type AddPeopleResult = { ok: true; names: string[] } | { ok: false; message: string };

/** Adds one or more names (split on commas), skipping ones already there. */
export function addPeople(current: readonly string[], text: string): AddPeopleResult {
  const names = [...current];
  const keys = new Set(names.map(personKey));
  const pieces = text.split(/[,;]/u).filter((piece) => piece.trim() !== "");
  if (pieces.length === 0) {
    return { ok: false, message: "Enter a name." };
  }
  for (const piece of pieces) {
    const parsed = PersonName.safeParse(piece);
    if (!parsed.success) {
      return { ok: false, message: parsed.error.issues[0]?.message ?? "Check the name." };
    }
    const key = personKey(parsed.data);
    if (keys.has(key)) {
      continue;
    }
    if (names.length >= MAX_PEOPLE_PER_ASSET) {
      return { ok: false, message: `Add at most ${MAX_PEOPLE_PER_ASSET} people.` };
    }
    keys.add(key);
    names.push(parsed.data);
  }
  return { ok: true, names };
}

export function removePerson(current: readonly string[], name: string): string[] {
  const key = personKey(name);
  return current.filter((entry) => personKey(entry) !== key);
}

/** Suggestions minus the people already on the asset. */
export function freshSuggestions(people: readonly Person[], current: readonly string[]): Person[] {
  const keys = new Set(current.map(personKey));
  return people.filter((person) => !keys.has(personKey(person.name)));
}
