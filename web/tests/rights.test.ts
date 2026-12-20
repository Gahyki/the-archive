import assert from "node:assert/strict";
import { test } from "node:test";
import type { AccessPolicy, AccessRequest } from "../src/contract/access.js";
import type { Account } from "../src/contract/accounts.js";
import { assetMoveTargets, assetRights, folderMoveTargets, folderRights } from "../src/lib/rights.js";
import { asset, folder, publicRoot } from "./fixtures.js";

const account: Account = { sub: "test:premium", email: "premium@example.com", role: "premium" };

function recordingPolicy(allow: (request: AccessRequest) => boolean) {
  const requests: AccessRequest[] = [];
  const policy: AccessPolicy = {
    admits: () => true,
    can: (who, request) => {
      assert.equal(who, account);
      requests.push(request);
      return allow(request) ? { allowed: true } : { allowed: false, reason: "not-permitted" };
    },
  };
  return { policy, requests };
}

test("folder rights ask the shared policy one question per action", () => {
  const trips = folder("Trips", publicRoot.id);
  const { policy, requests } = recordingPolicy((request) => request.action === "upload" || request.action === "create-folder");
  assert.deepEqual(folderRights(policy, account, trips), {
    upload: true,
    createFolder: true,
    rename: false,
    move: false,
    delete: false,
  });
  assert.deepEqual(requests, [
    { action: "upload", folder: trips },
    { action: "create-folder", parent: trips, visibility: "public" },
    { action: "rename-folder", folder: trips },
    { action: "move-folder", folder: trips },
    { action: "delete-folder", folder: trips },
  ]);
});

test("asset rights pass the asset and its folder", () => {
  const photo = asset("photo.jpg");
  const { policy, requests } = recordingPolicy((request) => request.action === "view" || request.action === "tag");
  assert.deepEqual(assetRights(policy, account, photo, publicRoot), {
    view: true,
    tag: true,
    rename: false,
    move: false,
    delete: false,
  });
  assert.deepEqual(
    requests.map((request) => request.action),
    ["view", "tag", "rename", "move", "delete"],
  );
  for (const request of requests) {
    assert.deepEqual(request, { action: request.action, asset: photo, folder: publicRoot });
  }
});

test("an asset moves only to other folders the account may upload to", () => {
  const trips = folder("Trips", publicRoot.id);
  const locked = folder("Locked", publicRoot.id);
  const photo = asset("photo.jpg", { folderId: trips.id });
  const { policy } = recordingPolicy((request) => request.action === "upload" && request.folder.id !== locked.id);
  assert.deepEqual(
    assetMoveTargets(policy, account, [publicRoot, trips, locked], photo).map((entry) => entry.name),
    ["Public"],
  );
});

test("a folder never moves into itself, below itself or to where it already is", () => {
  const trips = folder("Trips", publicRoot.id);
  const y10 = folder("2010", trips.id);
  const art = folder("Art", publicRoot.id);
  const artOld = folder("Old", art.id);
  const { policy, requests } = recordingPolicy(() => true);
  assert.deepEqual(
    folderMoveTargets(policy, account, [publicRoot, trips, y10, art, artOld], trips).map((entry) => entry.name),
    ["Art", "Old"],
  );
  assert.ok(requests.every((request) => request.action === "create-folder" && request.visibility === "public"));
});
