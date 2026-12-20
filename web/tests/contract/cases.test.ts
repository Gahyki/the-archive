import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { formatByteCount, formatBytes } from "../../src/contract/bytes.js";
import { DisplayName } from "../../src/contract/common.js";
import { comparePartialDatesNewestFirst, isInTheFuture, PartialDate } from "../../src/contract/partialDate.js";
import { normalizePersonName, PersonName, personKey } from "../../src/contract/people.js";
import { type SortableAsset, sortAssets } from "../../src/contract/sort.js";

// The same cases the api's Kotlin tests run (openapi/cases), so the two sides keep one set of rules.
function cases<T>(name: string): T {
  return JSON.parse(readFileSync(new URL(`../../../openapi/cases/${name}`, import.meta.url), "utf8")) as T;
}

type SortCase = { name: string; assets: SortableAsset[]; expected: string[]; expectedIds?: string[] };

test("the listing order follows the shared cases", () => {
  for (const entry of cases<{ cases: SortCase[] }>("sort.json").cases) {
    const sorted = sortAssets(entry.assets);
    assert.deepEqual(
      sorted.map((asset) => asset.name),
      entry.expected,
      entry.name,
    );
    if (entry.expectedIds) {
      assert.deepEqual(
        sorted.map((asset) => asset.id),
        entry.expectedIds,
        entry.name,
      );
    }
    assert.deepEqual(sortAssets([...entry.assets].reverse()), sorted, `${entry.name}: the order is total`);
  }
});

type DateCases = {
  valid: unknown[];
  invalid: unknown[];
  newestFirst: { input: PartialDate[]; expected: PartialDate[] };
  future: { now: string; cases: { date: PartialDate; future: boolean }[] };
};

test("partial dates follow the shared cases", () => {
  const dates = cases<DateCases>("partial-dates.json");
  for (const value of dates.valid) {
    assert.ok(PartialDate.safeParse(value).success, JSON.stringify(value));
  }
  for (const value of dates.invalid) {
    assert.equal(PartialDate.safeParse(value).success, false, JSON.stringify(value));
  }
  assert.deepEqual([...dates.newestFirst.input].sort(comparePartialDatesNewestFirst), dates.newestFirst.expected);
});

type NameCases = {
  displayNames: { valid: { input: string; output: string }[]; invalid: string[] };
  personNames: {
    normalize: { input: string; output: string }[];
    sameKey: [string, string][];
    differentKey: [string, string][];
    valid: string[];
    invalid: string[];
  };
};

test("names follow the shared cases", () => {
  const names = cases<NameCases>("names.json");
  for (const entry of names.displayNames.valid) {
    assert.equal(DisplayName.parse(entry.input), entry.output);
  }
  for (const bad of names.displayNames.invalid) {
    assert.equal(DisplayName.safeParse(bad).success, false, JSON.stringify(bad));
  }
  for (const entry of names.personNames.normalize) {
    assert.equal(normalizePersonName(entry.input), entry.output);
  }
  for (const [a, b] of names.personNames.sameKey) {
    assert.equal(personKey(a), personKey(b), `${a} / ${b}`);
  }
  for (const [a, b] of names.personNames.differentKey) {
    assert.notEqual(personKey(a), personKey(b), `${a} / ${b}`);
  }
  for (const good of names.personNames.valid) {
    assert.ok(PersonName.safeParse(good).success, good);
  }
  for (const bad of names.personNames.invalid) {
    assert.equal(PersonName.safeParse(bad).success, false, JSON.stringify(bad));
  }
});

test("future dates follow the shared cases", () => {
  const { future } = cases<DateCases>("partial-dates.json");
  for (const entry of future.cases) {
    assert.equal(isInTheFuture(entry.date, new Date(future.now)), entry.future, JSON.stringify(entry.date));
  }
});

test("sizes follow the shared cases", () => {
  const bytes = cases<{ sizes: { bytes: number; text: string }[]; counts: { bytes: number; text: string }[] }>("bytes.json");
  for (const entry of bytes.sizes) {
    assert.equal(formatBytes(entry.bytes), entry.text, String(entry.bytes));
  }
  for (const entry of bytes.counts) {
    assert.equal(formatByteCount(entry.bytes), entry.text, String(entry.bytes));
  }
});
