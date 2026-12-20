import assert from "node:assert/strict";
import { test } from "node:test";
import { isInTheFuture, PartialDate, samePartialDate } from "../../src/contract/partialDate.js";

test("accepts a year, a year and month, or a full date", () => {
  assert.ok(PartialDate.safeParse({ year: 2010 }).success);
  assert.ok(PartialDate.safeParse({ year: 2010, month: 6 }).success);
  assert.ok(PartialDate.safeParse({ year: 2010, month: 6, day: 15 }).success);
  assert.ok(PartialDate.safeParse({ year: 2024, month: 2, day: 29 }).success);
});

test("refuses impossible or partial-in-the-middle dates", () => {
  for (const value of [
    { year: 2010, day: 15 },
    { year: 2023, month: 2, day: 29 },
    { year: 2010, month: 4, day: 31 },
    { year: 2010, month: 13 },
    { year: 2010, month: 0 },
    { year: 999 },
    { year: 10000 },
    { year: 2010.5 },
    { year: "2010" },
    { year: 2010, month: 6, day: 15, hour: 3 },
    { month: 6 },
    null,
  ]) {
    assert.equal(PartialDate.safeParse(value).success, false, JSON.stringify(value));
  }
});

test("partial dates: equal only when every part is", () => {
  assert.ok(samePartialDate(null, null));
  assert.ok(samePartialDate({ year: 2010, month: 6 }, { year: 2010, month: 6 }));
  assert.ok(!samePartialDate({ year: 2010 }, { year: 2010, month: 6 }));
  assert.ok(!samePartialDate(null, { year: 2010 }));
});

test("a date is in the future only when even its first day is after tomorrow", () => {
  const now = new Date("2026-06-01T23:00:00.000Z");
  assert.ok(!isInTheFuture({ year: 2026, month: 6, day: 2 }, now));
  assert.ok(isInTheFuture({ year: 2026, month: 6, day: 4 }, now));
  assert.ok(!isInTheFuture({ year: 2026 }, now));
  assert.ok(!isInTheFuture({ year: 2026, month: 6 }, now));
  assert.ok(isInTheFuture({ year: 2026, month: 7 }, now));
  assert.ok(isInTheFuture({ year: 2027 }, now));
});
