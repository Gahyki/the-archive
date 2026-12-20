import assert from "node:assert/strict";
import { test } from "node:test";
import { type AssetPages, appendPage, placeAsset } from "../src/lib/assetPages.js";
import { asset, folder, publicRoot } from "./fixtures.js";

const at = (day: number) => `2026-01-${String(day).padStart(2, "0")}T00:00:00.000Z`;
const names = (pages: AssetPages) => pages.assets.map((entry) => entry.name);

function firstPage(): AssetPages {
  const assets = [asset("d9", { uploadedAt: at(9) }), asset("d8", { uploadedAt: at(8) })];
  return { folder: publicRoot, assets, nextCursor: "after-d8", boundary: assets[1] ?? null };
}

test("an asset that sorts inside the loaded pages takes its place; one past them waits for its page", () => {
  const pages = firstPage();
  assert.deepEqual(names(placeAsset(pages, asset("d10", { uploadedAt: at(10) }))), ["d10", "d9", "d8"]);
  assert.deepEqual(names(placeAsset(pages, asset("d1", { uploadedAt: at(1) }))), ["d9", "d8"]);
  assert.deepEqual(names(placeAsset({ ...pages, nextCursor: null }, asset("d1", { uploadedAt: at(1) }))), ["d9", "d8", "d1"]);
});

test("an asset changed so it sorts past the loaded pages, or moved away, leaves them", () => {
  const pages = firstPage();
  const d9 = pages.assets[0];
  assert.ok(d9);
  assert.deepEqual(names(placeAsset(pages, { ...d9, uploadedAt: at(2) })), ["d8"]);
  assert.deepEqual(names(placeAsset(pages, { ...d9, folderId: folder("Trips", publicRoot.id).id })), ["d8"]);
});

test("the next page joins in order, takes the page's copy of an asset in both, and moves the boundary", () => {
  const pages = firstPage();
  const d7 = asset("d7", { uploadedAt: at(7) });
  const d8 = pages.assets[1];
  assert.ok(d8);
  const renamed = { ...d8, name: "d8 renamed" };
  const joined = appendPage(pages, { folder: publicRoot, assets: [renamed, d7], nextCursor: null });
  assert.deepEqual(names(joined), ["d9", "d8 renamed", "d7"]);
  assert.equal(joined.nextCursor, null);
  assert.equal(joined.boundary, d7);
});
