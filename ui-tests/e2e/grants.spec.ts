import { randomBytes, randomUUID } from "node:crypto";
import type { APIRequestContext, APIResponse } from "@playwright/test";
import { ViewGrantResponse } from "../../web/src/contract/assets.ts";
import { storeUrl, webUrl } from "../ports.ts";
import { apiKey, otherKey, VIEW_TTL_SECONDS, viewGrant } from "./grants.ts";
import { apiHeaders, expect, expectNoLeak, fileList, fixture, newFolder, test, uniqueName, upload } from "./support.ts";

// The store checks every grant itself: one signed with another key, or one past its time, gets the
// same generic 401 as any refusal, and no answer, right or wrong, says where the store keeps files.

async function text(answer: APIResponse): Promise<string> {
  const headers = Object.entries(answer.headers())
    .map(([name, value]) => `${name}: ${value}`)
    .join("\n");
  return `${answer.status()}\n${headers}\n${(await answer.body()).toString("latin1")}`;
}

async function refused(answer: APIResponse, message: string, what: string) {
  expect(answer.status(), what).toBe(401);
  expect(await answer.json(), what).toEqual({ error: { code: "grant_refused", message } });
  expectNoLeak(await text(answer), what);
}

/** The view grant the api gives the signed-in owner for the only file in the open folder. */
async function viewOfOnlyFile(request: APIRequestContext, folderId: string): Promise<ViewGrantResponse> {
  const listing = await (await request.get(`/api/folders/${folderId}/assets`)).json();
  const assetId = listing.assets[0].id as string;
  return ViewGrantResponse.parse(await (await request.post(`/api/assets/${assetId}/view`, { headers: apiHeaders() })).json());
}

test("grants the api never gave are refused: another key, or past their time", async ({ watched: page, request }) => {
  const key = apiKey();
  test.skip(key === null, "needs ARCHIVE_GRANT_PRIVATE_KEY (scripts/ui.sh exports it)");
  await newFolder(page, uniqueName("Grants"));
  await upload(page, [await fixture("one-page.pdf", "application/pdf", "statement.pdf")]);
  const folderId = new URL(page.url()).searchParams.get("folder") ?? "";
  const view = await viewOfOnlyFile(page.request, folderId);
  const original = (grant: string) => `${storeUrl}/blobs/${view.blobId}/original?grant=${encodeURIComponent(grant)}`;
  const claims = { assetId: view.assetId, blobId: view.blobId, filename: "statement.pdf" };

  const good = await request.get(original(view.grant));
  expect(good.status()).toBe(200);
  expectNoLeak(await text(good), "a good grant");
  const ours = await request.get(original(viewGrant(key ?? otherKey(), claims)));
  expect(ours.status(), "a grant made here with the api's key is a real one").toBe(200);

  await refused(await request.get(original(viewGrant(otherKey(), claims))), "This grant is not valid.", "another key");
  const longAgo = Math.floor(Date.now() / 1000) - VIEW_TTL_SECONDS - 3600;
  await refused(
    await request.get(original(viewGrant(key ?? otherKey(), claims, longAgo))),
    "This grant has expired. Ask the app for a new one.",
    "expired",
  );
  const [header, payload] = view.grant.split(".");
  const swapped = JSON.parse(Buffer.from(payload ?? "", "base64url").toString());
  swapped.blobId = randomBytes(16).toString("hex");
  const tampered = `${header}.${Buffer.from(JSON.stringify(swapped)).toString("base64url")}.${view.grant.split(".")[2]}`;
  await refused(await request.get(original(tampered)), "This grant is not valid.", "a changed payload");
  await refused(
    await request.get(`${storeUrl}/blobs/${view.blobId}`, { headers: { authorization: `Bearer ${viewGrant(otherKey(), claims)}` } }),
    "This grant is not valid.",
    "blob info with another key",
  );

  // The page itself keeps working with the api's own grants.
  await expect(fileList(page).getByRole("button", { name: /statement\.pdf/ })).toBeVisible();
});

test("the store's error answers never name its data dir", async ({ request }) => {
  const key = apiKey();
  const missing = randomBytes(16).toString("hex");
  const grant = key ? viewGrant(key, { assetId: randomUUID(), blobId: missing, filename: "x.pdf" }) : "x.y.z";
  const attempts: [string, string, Record<string, string>][] = [
    ["GET", `/blobs/${missing}`, { authorization: `Bearer ${grant}` }],
    ["GET", `/blobs/${missing}/original?grant=${encodeURIComponent(grant)}`, {}],
    ["GET", `/blobs/${missing}/display?grant=${encodeURIComponent(grant)}`, { range: "bytes=99999999-" }],
    ["GET", `/blobs/${missing}/original?grant=not-a-grant`, {}],
    ["GET", "/blobs/..%2F..%2Fetc/original", {}],
    ["GET", `/uploads/${randomUUID()}`, {}],
    ["PATCH", `/uploads/${randomUUID()}`, { authorization: "Bearer x.y.z", "content-type": "application/offset+octet-stream" }],
    ["POST", `/uploads/${randomUUID()}/complete`, {}],
    ["DELETE", `/blobs/${missing}`, { authorization: `Bearer ${grant}` }],
    ["GET", "/nothing-here", { origin: webUrl }],
  ];
  for (const [method, path, headers] of attempts) {
    const answer = await request.fetch(`${storeUrl}${path}`, { method, headers });
    expect(answer.status(), `${method} ${path}`).toBeGreaterThanOrEqual(400);
    expectNoLeak(await text(answer), `${method} ${path}`);
    expect(answer.headers().server, `${method} ${path} names the server`).toBeUndefined();
  }
  const health = await request.get(`${storeUrl}/health`);
  expect(await health.text()).toBe('{"status":"ok"}');
});
