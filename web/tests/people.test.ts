import assert from "node:assert/strict";
import { test } from "node:test";
import { MAX_PEOPLE_PER_ASSET } from "../src/contract/people.js";
import { addPeople, freshSuggestions, removePerson } from "../src/lib/people.js";
import { uuid } from "./fixtures.js";

test("names are normalized, split on commas and added once each", () => {
  assert.deepEqual(addPeople([], "  Ana   María "), { ok: true, names: ["Ana María"] });
  assert.deepEqual(addPeople(["Ana María"], "ana maría, Bo;  Cy "), { ok: true, names: ["Ana María", "Bo", "Cy"] });
  assert.deepEqual(addPeople(["Bo"], "BO"), { ok: true, names: ["Bo"] });
});

test("empty, too long and too many names are refused", () => {
  assert.equal(addPeople([], "  ,  ").ok, false);
  assert.equal(addPeople([], "x".repeat(81)).ok, false);
  const full = Array.from({ length: MAX_PEOPLE_PER_ASSET }, (_, index) => `Person ${index}`);
  const result = addPeople(full, "One more");
  assert.equal(result.ok, false);
  assert.deepEqual(addPeople(full, "person 3"), { ok: true, names: full });
});

test("removing and suggesting match names by person key", () => {
  assert.deepEqual(removePerson(["Ana", "Bo"], "ANA"), ["Bo"]);
  const people = [
    { id: uuid(), name: "Ana" },
    { id: uuid(), name: "Bo" },
  ];
  assert.deepEqual(
    freshSuggestions(people, ["ana"]).map((person) => person.name),
    ["Bo"],
  );
});
