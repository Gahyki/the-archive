import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";
import { publicRoot } from "./mock/archive.ts";

type Pick = { name: string; mimeType: string; buffer: Buffer };
const file = (name: string, mimeType: string, size: number): Pick => ({ name, mimeType, buffer: Buffer.alloc(size, 7) });

async function pick(page: Page, files: Pick | Pick[]) {
  await page.locator('input[type="file"]').setInputFiles(files);
}

const uploadsRegion = (page: Page) => page.getByRole("region", { name: "Uploads" });

test("an upload goes to the store in chunks, shows progress and joins the list in order", async ({ page, archive }) => {
  archive.asset("older.jpg", { capturedOn: { year: 2010 }, capturedOnSource: "user" });
  archive.nextCapturedOn = { year: 2011, month: 3 };
  archive.chunkFaults = ["slow"];
  await page.goto("/");
  await pick(page, file("beach.png", "image/png", 5000));

  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("progressbar", { name: "Upload of beach.png" })).toBeVisible();
  await expect(uploads.getByText("Uploaded", { exact: true })).toBeVisible();
  expect(archive.count(/^store PATCH \/uploads\//)).toBe(5);
  expect(archive.bodies.find((entry) => entry.route === "createUpload")?.body).toEqual({
    folderId: publicRoot.id,
    name: "beach.png",
    size: 5000,
    mime: "image/png",
  });

  const rows = page.getByRole("list", { name: "Folders and files" }).getByRole("button");
  await expect(rows).toHaveCount(2);
  await expect(rows.first()).toContainText("beach.png");
  await expect(rows.first()).toContainText("March 2011");
  await expect(page.locator('[aria-live="polite"]')).toHaveText("Uploaded beach.png.");

  await uploads.getByRole("button", { name: "Clear finished" }).click();
  await expect(uploads).toHaveCount(0);
});

test("a dropped chunk, a refused grant and a wrong offset don't stop an upload", async ({ page, archive }) => {
  archive.chunkFaults = ["ok", "drop", "refuse", "conflict"];
  await page.goto("/");
  await pick(page, file("clip.mp4", "video/mp4", 4000));
  await expect(uploadsRegion(page).getByText("Uploaded", { exact: true })).toBeVisible({ timeout: 10_000 });
  expect(archive.count(/^store HEAD \/uploads\//)).toBe(1);
  expect(archive.count(/^api POST \/api\/uploads\/[^/]+\/grant$/)).toBe(1);
  await expect(page.getByRole("button", { name: /clip\.mp4/ })).toBeVisible();
});

test("files Archive doesn't take are refused before anything is sent", async ({ page, archive }) => {
  await page.goto("/");
  await pick(page, [
    file("page.html", "text/html", 10),
    file("logo.svg", "image/svg+xml", 10),
    file("empty.jpg", "image/jpeg", 0),
  ]);
  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("alert")).toHaveText([
    "This type of file isn't accepted.",
    "This type of file isn't accepted.",
    "This file is empty.",
  ]);
  await expect(uploads.getByRole("button", { name: /^Retry/ })).toHaveCount(0);
  expect(archive.count("api POST /api/uploads")).toBe(0);
  await uploads.getByRole("button", { name: "Dismiss empty.jpg" }).click();
  await expect(uploads.getByRole("alert")).toHaveCount(2);
});

test("a full archive stops the upload and releases it; Retry starts a new one", async ({ page, archive }) => {
  archive.chunkFaults = ["full"];
  await page.goto("/");
  await pick(page, file("big.jpg", "image/jpeg", 3000));
  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("alert")).toHaveText("The archive is full.");
  await expect.poll(() => archive.count(/^api DELETE \/api\/uploads\//)).toBe(1);
  expect(archive.count(/^store DELETE \/uploads\//)).toBe(1);

  await uploads.getByRole("button", { name: "Retry upload of big.jpg" }).click();
  await expect(uploads.getByText("Uploaded", { exact: true })).toBeVisible();
  expect(archive.count("api POST /api/uploads")).toBe(2);
});

test("a file too big or of a type Archive refuses, from the api or the store, offers no Retry", async ({ page, archive }) => {
  archive.fail("POST", /^\/api\/uploads$/, 413, "payload_too_large", "This file is 6 GB; the limit is 5 GB per file.");
  archive.chunkFaults = ["too-big", "not-accepted"];
  await page.goto("/");
  await pick(page, [file("huge.jpg", "image/jpeg", 3000), file("big.jpg", "image/jpeg", 3000), file("odd.mp4", "video/mp4", 3000)]);
  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("alert")).toHaveText([
    "This file is 6 GB; the limit is 5 GB per file.",
    "This file is 25 MB; the limit is 20 MB per file.",
    "This type of file isn't accepted.",
  ]);
  await expect(uploads.getByRole("button", { name: /^Retry/ })).toHaveCount(0);
  await expect(uploads.getByRole("button", { name: /^Dismiss/ })).toHaveCount(3);
  await expect.poll(() => archive.count(/^store DELETE \/uploads\//)).toBe(2);
  await expect.poll(() => archive.count(/^api DELETE \/api\/uploads\//)).toBe(2);
});

test("Retry starts again after the api fails, and cancelling releases the upload", async ({ page, archive }) => {
  archive.fail("POST", /^\/api\/uploads$/, 503, "database_unavailable", "Down.");
  await page.goto("/");
  await pick(page, file("a.jpg", "image/jpeg", 2000));
  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("alert")).toHaveText("Archive's database isn't answering. Try again in a moment.");
  await uploads.getByRole("button", { name: "Retry upload of a.jpg" }).click();
  await expect(uploads.getByText("Uploaded", { exact: true })).toBeVisible();

  archive.chunkFaults = ["slow", "slow"];
  await pick(page, file("b.jpg", "image/jpeg", 2000));
  await expect(uploads.getByText(/^0% · /)).toBeVisible();
  await uploads.getByRole("button", { name: "Cancel upload of b.jpg" }).click();
  await expect(uploads.getByText("Cancelled", { exact: true })).toBeVisible();
  await expect.poll(() => archive.count(/^api DELETE \/api\/uploads\//)).toBe(1);
  expect(archive.count(/^store DELETE \/uploads\//)).toBe(1);
  await expect(page.getByRole("button", { name: /b\.jpg/ })).toHaveCount(0);
});

test("files dropped on the folder upload into it", async ({ page, archive }) => {
  const trips = archive.folder("Trips");
  await page.goto(`/?folder=${trips.id}`);
  const dataTransfer = await page.evaluateHandle(() => {
    const transfer = new DataTransfer();
    transfer.items.add(new File([new Uint8Array(1500)], "dropped.jpg", { type: "image/jpeg" }));
    return transfer;
  });
  const area = page.locator("#files");
  await area.dispatchEvent("dragover", { dataTransfer });
  await area.dispatchEvent("drop", { dataTransfer });
  await expect(uploadsRegion(page).getByText("Uploaded", { exact: true })).toBeVisible();
  expect(archive.bodies.find((entry) => entry.route === "createUpload")?.body).toMatchObject({ folderId: trips.id });
  await expect(page.getByRole("button", { name: /dropped\.jpg/ })).toBeVisible();
});

test("with the PC off the upload area says uploads need it", async ({ page, archive }) => {
  archive.status = { state: "off", checkedAt: new Date().toISOString(), maxAgeSeconds: 60 };
  await page.goto("/");
  await expect(page.getByText(/Your PC is off\. Uploads need it on\./)).toBeVisible();
});

/** Moves the page's clock on until done() holds; backoffs, stall and time limits all run on it. */
async function runClockUntil(page: Page, done: () => Promise<boolean>, stepMs = 2000, maxSteps = 200) {
  for (let step = 0; step < maxSteps; step += 1) {
    if (await done()) {
      return;
    }
    await page.clock.runFor(stepMs);
  }
  throw new Error("the page never got there");
}

const stateOf = (page: Page, name: string) =>
  uploadsRegion(page).locator("li").filter({ hasText: name }).getAttribute("data-upload-state");

const isBeforeUnloadWarned = (page: Page) =>
  page.evaluate(() => {
    const event = new Event("beforeunload", { cancelable: true });
    window.dispatchEvent(event);
    return event.defaultPrevented;
  });

test("a PC that stops answering mid-chunk, on HEAD and on complete doesn't hang the upload", async ({ page, archive }) => {
  await page.clock.install();
  archive.chunkFaults = ["ok", "hold"];
  archive.hold("HEAD", /^\/uploads\//);
  archive.hold("POST", /^\/api\/uploads\/[^/]+\/complete$/);
  await page.goto("/");
  await pick(page, file("clip.mp4", "video/mp4", 3000));
  const states = new Set<string | null>();
  await runClockUntil(page, async () => {
    const state = await stateOf(page, "clip.mp4");
    states.add(state);
    return state === "done" || state === "failed" || state === "cancelled";
  });
  expect(await stateOf(page, "clip.mp4")).toBe("done");
  expect(states.has("cancelled")).toBe(false);
  expect(archive.count(/^store HEAD \/uploads\//)).toBe(2);
  expect(archive.count(/^api POST \/api\/uploads\/[^/]+\/complete$/)).toBe(2);
  expect(archive.count("api POST /api/uploads")).toBe(1);
  await expect(page.getByRole("button", { name: /clip\.mp4/ })).toBeVisible();
});

test("Retry carries on from where the store has it; Dismiss releases a failed upload", async ({ page, archive }) => {
  await page.clock.install();
  archive.chunkFaults = ["ok", "drop", "drop", "drop", "drop", "drop"];
  await page.goto("/");
  await pick(page, file("a.jpg", "image/jpeg", 4000));
  await runClockUntil(page, async () => (await stateOf(page, "a.jpg")) === "failed");
  await expect(uploadsRegion(page).getByRole("alert")).toHaveText("Your PC can't be reached right now. It may be off.");
  expect(archive.count(/^api DELETE /)).toBe(0);
  const heads = archive.count(/^store HEAD \/uploads\//);

  await uploadsRegion(page).getByRole("button", { name: "Retry upload of a.jpg" }).click();
  await runClockUntil(page, async () => (await stateOf(page, "a.jpg")) === "done");
  expect(archive.count("api POST /api/uploads")).toBe(1);
  expect(archive.count(/^api POST \/api\/uploads\/[^/]+\/grant$/)).toBe(1);
  expect(archive.count(/^store HEAD \/uploads\//)).toBe(heads + 1);
  expect(archive.count(/^store PATCH \/uploads\//)).toBe(1 + 5 + 3);

  archive.chunkFaults = ["drop", "drop", "drop", "drop", "drop"];
  await pick(page, file("b.jpg", "image/jpeg", 2000));
  await runClockUntil(page, async () => (await stateOf(page, "b.jpg")) === "failed");
  await uploadsRegion(page).getByRole("button", { name: "Dismiss b.jpg" }).click();
  await expect.poll(() => archive.count(/^api DELETE \/api\/uploads\//)).toBe(1);
  await expect.poll(() => archive.count(/^store DELETE \/uploads\//)).toBe(1);
});

test("uploads go one at a time; one waiting can be cancelled and is released; leaving warns meanwhile", async ({ page, archive }) => {
  await page.clock.install();
  archive.chunkFaults = ["drop", "drop", "drop", "drop", "drop"];
  await page.goto("/");
  await pick(page, file("first.jpg", "image/jpeg", 2000));
  await runClockUntil(page, async () => (await stateOf(page, "first.jpg")) === "failed");
  expect(await isBeforeUnloadWarned(page)).toBe(false);

  archive.chunkFaults = ["hold"];
  await pick(page, file("second.jpg", "image/jpeg", 2000));
  await expect.poll(() => stateOf(page, "second.jpg")).toBe("sending");
  expect(await isBeforeUnloadWarned(page)).toBe(true);
  await uploadsRegion(page).getByRole("button", { name: "Retry upload of first.jpg" }).click();
  await expect.poll(() => stateOf(page, "first.jpg")).toBe("queued");
  await uploadsRegion(page).getByRole("button", { name: "Cancel upload of first.jpg" }).click();
  await expect.poll(() => stateOf(page, "first.jpg")).toBe("cancelled");
  await expect.poll(() => archive.count(/^api DELETE \/api\/uploads\//)).toBe(1);
  expect(archive.count(/^store DELETE \/uploads\//)).toBe(1);

  await uploadsRegion(page).getByRole("button", { name: "Cancel upload of second.jpg" }).click();
  await expect.poll(() => stateOf(page, "second.jpg")).toBe("cancelled");
  expect(await isBeforeUnloadWarned(page)).toBe(false);

  await page.clock.resume();
  await pick(page, [file("third.jpg", "image/jpeg", 2000), file("fourth.jpg", "image/jpeg", 2000)]);
  await expect.poll(() => stateOf(page, "fourth.jpg")).toBe("done");
  const creates = archive.log.flatMap((line, index) => (line === "api POST /api/uploads" ? [index] : []));
  const completes = archive.log.flatMap((line, index) => (/\/complete$/.test(line) ? [index] : []));
  const lastCreate = creates.at(-1) ?? -1;
  expect(completes.some((index) => index < lastCreate && index > (creates.at(-2) ?? 0))).toBe(true);
});

test("a grant refused every time gives up, says so, and Retry starts a new upload", async ({ page, archive }) => {
  archive.chunkFaults = ["refuse", "refuse", "refuse"];
  await page.goto("/");
  await pick(page, file("a.jpg", "image/jpeg", 2000));
  const uploads = uploadsRegion(page);
  await expect(uploads.getByRole("alert")).toHaveText("Your PC kept refusing this upload. Try again.");
  expect(archive.count(/^api POST \/api\/uploads\/[^/]+\/grant$/)).toBe(2);
  await uploads.getByRole("button", { name: "Retry upload of a.jpg" }).click();
  await expect(uploads.getByText("Uploaded", { exact: true })).toBeVisible();
  expect(archive.count("api POST /api/uploads")).toBe(2);
});

test("phones: the last rows can still be reached while the Uploads panel is up", async ({ page, archive, isMobile }) => {
  test.skip(!isMobile, "phones only");
  for (let index = 0; index < 12; index += 1) {
    archive.asset(`file-${String(index).padStart(2, "0")}.jpg`, { uploadedAt: new Date(Date.UTC(2026, 0, 12 - index)).toISOString() });
  }
  await page.goto("/");
  await pick(page, [file("a.html", "text/html", 10), file("b.html", "text/html", 10)]);
  await expect(uploadsRegion(page).getByRole("alert")).toHaveCount(2);
  const last = page.getByRole("button", { name: /file-11\.jpg/ });
  // The listing can arrive after the refusals; scroll once its last row is there.
  await expect(last).toBeAttached();
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
  const box = await last.boundingBox();
  if (!box) {
    throw new Error("no row");
  }
  const hit = await page.evaluate(
    ({ x, y }) => Boolean(document.elementFromPoint(x, y)?.closest("[data-asset-id]")),
    { x: box.x + box.width / 2, y: box.y + box.height / 2 },
  );
  expect(hit).toBe(true);
  await last.click();
  await expect(page.getByRole("complementary", { name: "file-11.jpg" })).toBeVisible();
});

test("the upload panel keeps room under the files and details, and every column still reaches the bottom", async ({ page, archive, isMobile }) => {
  test.skip(isMobile, "on phones the panel spans the page and the details cover it");
  archive.folder("Trips");
  for (let index = 0; index < 12; index += 1) {
    archive.asset(`photo-${String(index).padStart(2, "0")}.jpg`);
  }
  archive.chunkFaults = ["hold"];
  await page.goto("/");
  await page.getByRole("button", { name: /photo-00\.jpg/ }).click();
  await page.getByRole("complementary", { name: "photo-00.jpg" }).getByRole("button", { name: "Edit tags" }).click();
  await pick(page, file("clip.mp4", "video/mp4", 4000));
  const panel = uploadsRegion(page);
  await expect(panel).toBeVisible();

  const edges = () =>
    page.evaluate(() => {
      const bottom = (selector: string) => document.querySelector(selector)?.getBoundingClientRect().bottom ?? Number.NaN;
      window.scrollTo(0, document.documentElement.scrollHeight);
      const rows = document.querySelectorAll('[data-row-list] [data-row]');
      const details = document.querySelectorAll("main > aside button");
      return {
        main: bottom("main"),
        folders: bottom('nav[aria-label="Folders"]'),
        files: bottom("#files"),
        details: bottom("main > aside"),
        lastRow: rows[rows.length - 1]?.getBoundingClientRect().bottom ?? Number.NaN,
        lastDetail: details[details.length - 1]?.getBoundingClientRect().bottom ?? Number.NaN,
        panelTop: document.querySelector('section[aria-label="Uploads"]')?.getBoundingClientRect().top ?? Number.NaN,
      };
    });
  await expect.poll(async () => (await edges()).files).toBeGreaterThan(0);
  const seen = await edges();
  expect(seen.folders).toBeCloseTo(seen.main, 0);
  expect(seen.files).toBeCloseTo(seen.main, 0);
  expect(seen.details).toBeCloseTo(seen.main, 0);
  expect(seen.lastRow).toBeLessThanOrEqual(seen.panelTop);
  expect(seen.lastDetail).toBeLessThanOrEqual(seen.panelTop);
});
