import assert from "node:assert/strict";
import { test } from "node:test";
import {
  dayChoices,
  EMPTY_FIELDS,
  fieldsFromPartialDate,
  futureDateError,
  partialDateFromFields,
} from "../src/lib/partialDateFields.js";

test("empty fields mean no date; a year, a month or a day narrow it", () => {
  assert.deepEqual(partialDateFromFields(EMPTY_FIELDS), { ok: true, date: null });
  assert.deepEqual(partialDateFromFields({ year: " 2010 ", month: "", day: "" }), { ok: true, date: { year: 2010 } });
  assert.deepEqual(partialDateFromFields({ year: "2010", month: "6", day: "" }), {
    ok: true,
    date: { year: 2010, month: 6 },
  });
  assert.deepEqual(partialDateFromFields({ year: "2010", month: "6", day: "15" }), {
    ok: true,
    date: { year: 2010, month: 6, day: 15 },
  });
});

test("bad dates name the field to fix", () => {
  const cases: [Parameters<typeof partialDateFromFields>[0], string, RegExp][] = [
    [{ year: "", month: "6", day: "" }, "year", /Enter a year/],
    [{ year: "999", month: "", day: "" }, "year", /1000 to 9999/],
    [{ year: "20101", month: "", day: "" }, "year", /1000 to 9999/],
    [{ year: "abcd", month: "", day: "" }, "year", /1000 to 9999/],
    [{ year: "2010", month: "", day: "3" }, "month", /month for that day/],
    [{ year: "2010", month: "13", day: "" }, "month", /Choose a month/],
    [{ year: "2010", month: "2", day: "29" }, "day", /February 2010 has 28 days/],
    [{ year: "2010", month: "4", day: "31" }, "day", /April 2010 has 30 days/],
  ];
  for (const [fields, field, message] of cases) {
    const result = partialDateFromFields(fields);
    assert.equal(result.ok, false, JSON.stringify(fields));
    if (!result.ok) {
      assert.equal(result.field, field, JSON.stringify(fields));
      assert.match(result.message, message);
    }
  }
  assert.deepEqual(partialDateFromFields({ year: "2012", month: "2", day: "29" }), {
    ok: true,
    date: { year: 2012, month: 2, day: 29 },
  });
});

test("the day picker offers the days of the chosen month", () => {
  assert.equal(dayChoices({ year: "2010", month: "2", day: "" }).length, 28);
  assert.equal(dayChoices({ year: "2012", month: "2", day: "" }).length, 29);
  assert.equal(dayChoices({ year: "2010", month: "4", day: "" }).length, 30);
  assert.equal(dayChoices({ year: "", month: "2", day: "" }).length, 31);
  assert.equal(dayChoices({ year: "2010", month: "", day: "" }).length, 31);
});

test("fields round-trip a partial date", () => {
  for (const date of [null, { year: 2010 }, { year: 2010, month: 6 }, { year: 2010, month: 6, day: 15 }]) {
    assert.deepEqual(partialDateFromFields(fieldsFromPartialDate(date)), { ok: true, date });
  }
});

test("a date after tomorrow is refused at the field that puts it there, by the api's rule", () => {
  const now = new Date("2026-06-01T23:00:00.000Z");
  const future = (field: string) => ({ field, message: "That date hasn't happened yet." });
  assert.equal(futureDateError({ year: 2026, month: 6, day: 2 }, now), null);
  assert.equal(futureDateError({ year: 2026 }, now), null);
  assert.deepEqual(futureDateError({ year: 2030 }, now), future("year"));
  assert.deepEqual(futureDateError({ year: 2030, month: 1, day: 1 }, now), future("year"));
  assert.deepEqual(futureDateError({ year: 2026, month: 7 }, now), future("month"));
  assert.deepEqual(futureDateError({ year: 2026, month: 7, day: 1 }, now), future("month"));
  assert.deepEqual(futureDateError({ year: 2026, month: 6, day: 4 }, now), future("day"));
});
