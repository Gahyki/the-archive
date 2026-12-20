import { randomBytes, randomUUID } from "node:crypto";
import { PUBLIC_ROOT_FOLDER_ID } from "../../web/src/contract/folders.ts";
import { memberApiPort, memberWebPort, signedOutApiPort, signedOutWebPort } from "../ports.ts";
import { startExtraSite } from "./servers.ts";
import { apiHeaders, expect, fileRows, newFolder, psql, test, uniqueName, uploadItem } from "./support.ts";

const TIERS = [
  { visibility: "private", code: "private_folders_not_supported", message: "Private folders aren't supported yet." },
  { visibility: "shared", code: "shared_folders_not_supported", message: "Shared folders aren't supported yet." },
] as const;

for (const { visibility, code, message } of TIERS) {
  test(`making a ${visibility} folder is refused with a clear error, and nothing is made`, async ({ watched: page }) => {
    const name = uniqueName("Mine only");
    const answer = await page.request.post("/api/folders", {
      headers: apiHeaders(),
      data: { parentId: PUBLIC_ROOT_FOLDER_ID, name, visibility },
    });
    expect(answer.status()).toBe(422);
    expect(await answer.json()).toEqual({ error: { code, message } });
    const folders = await (await page.request.get("/api/folders")).json();
    expect(JSON.stringify(folders)).not.toContain(name);
  });
}

test("state-changing calls without the app's Origin are refused", async ({ watched: page }) => {
  const data = { parentId: PUBLIC_ROOT_FOLDER_ID, name: uniqueName("Forged") };
  const none = await page.request.post("/api/folders", { data });
  expect(none.status()).toBe(403);
  expect((await none.json()).error.code).toBe("origin_refused");
  const other = await page.request.post("/api/folders", { headers: apiHeaders("http://127.0.0.1:1"), data });
  expect(other.status()).toBe(403);
});

for (const { visibility } of TIERS) {
  test(`someone else's ${visibility} folder stays out of sight: no listing, no details, no grant`, async ({ watched: page }) => {
    const folderId = randomUUID();
    const assetId = randomUUID();
    const ownerSub = `dev:someone-${randomUUID()}@example.com`;
    const made = psql(`
      insert into folders (id, parent_id, name, visibility, owner_sub) values ('${folderId}', null, 'Their ${visibility} things', '${visibility}', '${ownerSub}');
      insert into assets (id, folder_id, blob_id, name, kind, mime, size, uploader_sub, uploader_email, derivative)
        values ('${assetId}', '${folderId}', '${randomBytes(16).toString("hex")}', 'secret.pdf', 'pdf', 'application/pdf', 100, '${ownerSub}', 'someone@example.com', 'not-needed');
    `);
    test.skip(made === null, "needs the run's Postgres container (scripts/ui.sh sets ARCHIVE_E2E_PG_CONTAINER)");
    try {
      const folders = await (await page.request.get("/api/folders")).json();
      expect(JSON.stringify(folders)).not.toContain(folderId);
      expect((await page.request.get(`/api/folders/${folderId}/assets`)).status()).toBe(404);
      expect((await page.request.get(`/api/assets/${assetId}`)).status()).toBe(404);
      expect((await page.request.post(`/api/assets/${assetId}/view`, { headers: apiHeaders() })).status()).toBe(404);
      const upload = await page.request.post("/api/uploads", {
        headers: apiHeaders(),
        data: { folderId, name: "into theirs.pdf", size: 100, mime: "application/pdf" },
      });
      expect(upload.status()).toBe(404);

      await page.goto(`/?folder=${folderId}`);
      await expect(page.getByRole("navigation", { name: "Folders" })).toBeVisible();
      await expect(page.getByText(`Their ${visibility} things`)).toHaveCount(0);
    } finally {
      psql(`delete from assets where id = '${assetId}'; delete from folders where id = '${folderId}';`);
    }
  });
}

test("a member sees why, gets no PC status, no folders and no grants", async ({ watched: page }) => {
  const member = await startExtraSite("member@example.com:member", memberApiPort, memberWebPort);
  try {
    const statusCalls: string[] = [];
    page.on("request", (request) => {
      if (new URL(request.url()).pathname === "/api/status") {
        statusCalls.push(request.url());
      }
    });
    await page.goto(member.webUrl);
    await expect(page.getByRole("heading", { name: "Archive is for premium accounts" })).toBeVisible();
    await expect(page.getByRole("navigation", { name: "Folders" })).toHaveCount(0);
    await page.waitForTimeout(500);
    expect(statusCalls).toEqual([]);
    await expect(page.locator("[data-pc-state]")).toHaveCount(0);

    expect((await page.request.get(`${member.webUrl}/api/status`)).status()).toBe(403);
    expect((await page.request.get(`${member.webUrl}/api/folders`)).status()).toBe(403);
    const upload = await page.request.post(`${member.webUrl}/api/uploads`, {
      headers: apiHeaders(member.webUrl),
      data: { folderId: PUBLIC_ROOT_FOLDER_ID, name: "a.pdf", size: 100, mime: "application/pdf" },
    });
    expect(upload.status()).toBe(403);
    expect((await upload.json()).error.code).toBe("forbidden");
  } finally {
    await member.stop();
  }
});

test("without local sign-in, nobody is signed in, and Sign in says it isn't set up", async ({ watched: page }) => {
  const signedOut = await startExtraSite("", signedOutApiPort, signedOutWebPort);
  try {
    await page.goto(signedOut.webUrl);
    await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeVisible();
    await page.getByRole("link", { name: "Sign in" }).click();
    await expect(page.getByRole("alert")).toHaveText("Sign-in isn't set up yet.");
    await expect(page).toHaveURL(`${signedOut.webUrl}/`);
    expect((await page.request.get(`${signedOut.webUrl}/api/status`)).status()).toBe(401);
    expect((await page.request.get(`${signedOut.webUrl}/api/folders`)).status()).toBe(401);
    expect((await page.request.get(`${signedOut.webUrl}/api/me`)).status()).toBe(401);
  } finally {
    await signedOut.stop();
  }
});

test("a file bigger than the room left under the quota is refused before a byte is stored", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Too big"));
  const big = Buffer.concat([Buffer.from("%PDF-1.4\n"), Buffer.alloc(17 * 1024 * 1024 - 9, 32)]);
  const patches: number[] = [];
  page.on("response", (response) => {
    if (response.request().method() === "PATCH") {
      patches.push(response.status());
    }
  });
  await page.locator('input[type="file"]').setInputFiles({ name: "scan.pdf", mimeType: "application/pdf", buffer: big });
  const item = uploadItem(page, "scan.pdf");
  await expect(item).toHaveAttribute("data-upload-state", "failed", { timeout: 20_000 });
  await expect(item.getByRole("alert")).toHaveText("The archive doesn't have room for this file right now.");
  await expect(fileRows(page)).toHaveCount(0);
  expect(patches.length).toBeGreaterThan(0);
  expect(patches.every((status) => status === 507)).toBe(true);
});
