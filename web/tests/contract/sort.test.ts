import assert from "node:assert/strict";
import { test } from "node:test";
import { compareAssets, type SortableAsset, sortAssets } from "../../src/contract/sort.js";

let next = 0;
function asset(name: string, uploadedAt: string, capturedOn: SortableAsset["capturedOn"] = null): SortableAsset {
  next += 1;
  return { id: `00000000-0000-4000-8000-${String(next).padStart(12, "0")}`, name, uploadedAt, capturedOn };
}

test("capturedOn newest first, then no capturedOn by upload time, newest first", () => {
  const assets = [
    asset("no-date-old.jpg", "2024-01-01T00:00:00.000Z"),
    asset("year-2010.jpg", "2020-01-01T00:00:00.000Z", { year: 2010 }),
    asset("full-2010.jpg", "2020-01-01T00:00:00.000Z", { year: 2010, month: 6, day: 15 }),
    asset("no-date-new.jpg", "2025-01-01T00:00:00.000Z"),
    asset("month-2010-06.jpg", "2020-01-01T00:00:00.000Z", { year: 2010, month: 6 }),
    asset("full-2012.jpg", "2019-01-01T00:00:00.000Z", { year: 2012, month: 1, day: 1 }),
  ];
  assert.deepEqual(
    sortAssets(assets).map((entry) => entry.name),
    ["full-2012.jpg", "full-2010.jpg", "month-2010-06.jpg", "year-2010.jpg", "no-date-new.jpg", "no-date-old.jpg"],
  );
});

test("equal capturedOn falls back to upload time, newest first", () => {
  const sameDay = { year: 2010, month: 6, day: 15 };
  const assets = [
    asset("a-day-old.jpg", "2020-01-01T00:00:00.000Z", sameDay),
    asset("b-day-new.jpg", "2021-01-01T00:00:00.000Z", sameDay),
    asset("c-year-old.jpg", "2020-01-01T00:00:00.000Z", { year: 2010 }),
    asset("d-year-new.jpg", "2022-01-01T00:00:00.000Z", { year: 2010 }),
    asset("e-day-mid.jpg", "2020-06-01T00:00:00.000Z", sameDay),
  ];
  assert.deepEqual(
    sortAssets(assets).map((entry) => entry.name),
    ["b-day-new.jpg", "e-day-mid.jpg", "a-day-old.jpg", "d-year-new.jpg", "c-year-old.jpg"],
  );
});

test("equal capturedOn and upload time go by name, numbers in names compare as numbers", () => {
  const sameDay = { year: 2010, month: 6, day: 15 };
  const sameUpload = "2020-01-01T00:00:00.000Z";
  const assets = [
    asset("IMG_10.jpg", sameUpload, sameDay),
    asset("img_2.jpg", sameUpload, sameDay),
    asset("IMG_1.jpg", sameUpload, sameDay),
  ];
  assert.deepEqual(
    sortAssets(assets).map((entry) => entry.name),
    ["IMG_1.jpg", "img_2.jpg", "IMG_10.jpg"],
  );

  assert.deepEqual(
    sortAssets([asset("b.pdf", sameUpload), asset("a.pdf", sameUpload)]).map((entry) => entry.name),
    ["a.pdf", "b.pdf"],
  );
});

test("the order is total: identical names fall back to id", () => {
  const a = asset("same.jpg", "2020-01-01T00:00:00.000Z");
  const b = { ...a, id: "ffffffff-0000-4000-8000-000000000000" };
  assert.ok(compareAssets(a, b) < 0);
  assert.ok(compareAssets(b, a) > 0);
  assert.equal(compareAssets(a, a), 0);
});

test("sortAssets doesn't change its input", () => {
  const assets = [asset("b", "2020-01-01T00:00:00.000Z"), asset("a", "2021-01-01T00:00:00.000Z")];
  const before = assets.map((entry) => entry.name);
  sortAssets(assets);
  assert.deepEqual(
    assets.map((entry) => entry.name),
    before,
  );
});
