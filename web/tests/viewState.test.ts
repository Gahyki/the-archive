import assert from "node:assert/strict";
import { test } from "node:test";
import { PUBLIC_ROOT_FOLDER_ID } from "../src/contract/folders.js";
import { folderHref, readViewState, viewStateSearch } from "../src/lib/viewState.js";
import { uuid } from "./fixtures.js";

test("the address bar round-trips the open folder and the selected asset", () => {
  const folderId = uuid();
  const assetId = uuid();
  const search = viewStateSearch({ folderId, assetId });
  assert.deepEqual(readViewState(search), { folderId, assetId });
  assert.equal(viewStateSearch({ folderId: PUBLIC_ROOT_FOLDER_ID, assetId: null }), "");
  assert.equal(folderHref(PUBLIC_ROOT_FOLDER_ID), "/");
  assert.equal(folderHref(folderId), `/?folder=${folderId}`);
});

test("anything that isn't an id falls back to the public root and no selection", () => {
  assert.deepEqual(readViewState(""), { folderId: PUBLIC_ROOT_FOLDER_ID, assetId: null });
  assert.deepEqual(readViewState("?folder=../../etc&asset=<script>"), { folderId: PUBLIC_ROOT_FOLDER_ID, assetId: null });
});
