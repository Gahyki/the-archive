import assert from "node:assert/strict";
import { test } from "node:test";
import { apiRoutes } from "../../src/contract/apiRoutes.js";
import { CreateFolderRequest, UpdateFolderRequest } from "../../src/contract/folders.js";
import { DisplayName } from "../../src/contract/common.js";
import { routeParams, routePath } from "../../src/contract/routes.js";
import { renditionUrl, storeRoutes, storeUrl } from "../../src/contract/storeRoutes.js";
import { SetTagsRequest } from "../../src/contract/assets.js";

test("route tables: one route per method and path, all api routes under /api/", () => {
  const apiKeys = Object.values(apiRoutes).map((route) => `${route.method} ${route.path}`);
  assert.equal(new Set(apiKeys).size, apiKeys.length);
  for (const route of Object.values(apiRoutes)) {
    assert.ok(route.path.startsWith("/api/"), route.path);
  }
  const storeKeys = Object.values(storeRoutes).map((route) => `${route.method} ${route.path}`);
  assert.equal(new Set(storeKeys).size, storeKeys.length);
});

test("state-changing api routes all need an account, but sign-out, which anyone may send", () => {
  for (const route of Object.values(apiRoutes)) {
    if (route.method !== "GET") {
      assert.equal(route.auth, route.path === "/api/auth/sign-out" ? "sign-in" : "account", `${route.method} ${route.path}`);
    }
  }
  const signIn = Object.values(apiRoutes).filter((route) => route.auth === "sign-in");
  assert.deepEqual(
    signIn.map((route) => `${route.method} ${route.path}`),
    ["POST /api/auth/sign-out"],
  );
});

test("every store route but health needs a grant", () => {
  for (const [name, route] of Object.entries(storeRoutes)) {
    assert.equal(route.grant === null, name === "health", name);
  }
});

test("routePath fills and encodes parameters", () => {
  assert.equal(routePath("/api/assets/{assetId}/view", { assetId: "a/b" }), "/api/assets/a%2Fb/view");
  assert.deepEqual(routeParams(storeRoutes.blobRendition.path), ["blobId", "rendition"]);
  assert.throws(() => routePath("/api/assets/{assetId}", {}));
});

test("store URLs keep a base path and carry the grant in the query", () => {
  assert.equal(storeUrl("https://store.example/base", "/health"), "https://store.example/base/health");
  const url = new URL(
    renditionUrl("https://store.example", "0123456789abcdef0123456789abcdef", "original", "g.t.s", { download: true }),
  );
  assert.equal(url.pathname, "/blobs/0123456789abcdef0123456789abcdef/original");
  assert.equal(url.searchParams.get("grant"), "g.t.s");
  assert.equal(url.searchParams.get("download"), "1");
});

test("display names: trimmed, no separators, no control characters", () => {
  assert.equal(DisplayName.parse("  Trip 2010 "), "Trip 2010");
  for (const bad of ["", "   ", "a/b", "a\\b", "..", ".", "a\u0007b", "x".repeat(256)]) {
    assert.equal(DisplayName.safeParse(bad).success, false, JSON.stringify(bad));
  }
});

test("folder requests: public by default, unknown fields refused", () => {
  const parentId = "00000000-0000-4000-8000-000000000001";
  assert.equal(CreateFolderRequest.parse({ parentId, name: "Trips" }).visibility, "public");
  assert.equal(CreateFolderRequest.parse({ parentId, name: "Mine", visibility: "private" }).visibility, "private");
  assert.equal(CreateFolderRequest.parse({ parentId, name: "Ours", visibility: "shared" }).visibility, "shared");
  assert.equal(CreateFolderRequest.safeParse({ parentId, name: "Trips", ownerSub: "x" }).success, false);
  assert.equal(UpdateFolderRequest.safeParse({}).success, false);
});

test("tag requests: a partial date or null, up to 50 people", () => {
  assert.ok(SetTagsRequest.safeParse({ capturedOn: { year: 2010, month: 6 }, people: ["Ana"] }).success);
  assert.ok(SetTagsRequest.safeParse({ capturedOn: null, people: [] }).success);
  assert.equal(SetTagsRequest.safeParse({ capturedOn: { year: 2010, day: 3 }, people: [] }).success, false);
  assert.equal(SetTagsRequest.safeParse({ capturedOn: null, people: Array(51).fill("A") }).success, false);
  assert.equal(SetTagsRequest.safeParse({ people: [] }).success, false);
});
