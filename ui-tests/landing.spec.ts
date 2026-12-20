import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";
import { type MockArchive, premium } from "./mock/archive.ts";

const T0 = new Date("2026-12-17T10:00:00.000Z");
const at = (offsetSeconds: number) => new Date(T0.getTime() + offsetSeconds * 1000).toISOString();

test("the status chip says whether the PC is on and asks again once the answer is a minute old", async ({ page, archive }) => {
  await page.clock.install({ time: new Date(T0.getTime() - 1000) });
  await page.clock.pauseAt(T0);
  archive.status = { state: "on", checkedAt: at(-12), maxAgeSeconds: 60 };
  await page.goto("/");
  const chip = page.locator("[data-pc-state]");
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  await expect(chip).toHaveText("Your PC is on· checked 12 s ago");
  expect(archive.count("api GET /api/status")).toBe(1);

  archive.status = { state: "off", checkedAt: at(50), maxAgeSeconds: 60 };
  await page.clock.runFor(30_000);
  await expect(chip).toContainText("checked 42 s ago");
  expect(archive.count("api GET /api/status")).toBe(1);

  // 12 s old at T0: stale at T0 + 48 s, asked 2 s after that.
  await page.clock.runFor(20_000);
  await expect(page.getByRole("status")).toHaveText("Your PC is off");
  await expect(chip).toContainText("checked just now");
  expect(archive.count("api GET /api/status")).toBe(2);
});

test("an answer that is already old is asked again soon, so the chip stays within about a minute", async ({ page, archive }) => {
  await page.clock.install({ time: new Date(T0.getTime() - 1000) });
  await page.clock.pauseAt(T0);
  archive.status = { state: "on", checkedAt: at(-55), maxAgeSeconds: 60 };
  await page.goto("/");
  await expect(page.locator("[data-pc-state]")).toContainText("checked 55 s ago");
  archive.status = { state: "on", checkedAt: at(15), maxAgeSeconds: 60 };
  await page.clock.runFor(16_000);
  await expect(page.locator("[data-pc-state]")).toContainText("checked just now");
  expect(archive.count("api GET /api/status")).toBe(2);
});

async function setHidden(page: Page, hidden: boolean) {
  await page.evaluate((value) => {
    Object.defineProperty(document, "hidden", { configurable: true, get: () => value });
    Object.defineProperty(document, "visibilityState", { configurable: true, get: () => (value ? "hidden" : "visible") });
    document.dispatchEvent(new Event("visibilitychange"));
  }, hidden);
}

test("a hidden tab doesn't ask for the status; showing it asks once the answer is due", async ({ page, archive }) => {
  await page.clock.install({ time: T0 });
  await page.addInitScript(() => {
    Object.defineProperty(document, "hidden", { configurable: true, get: () => true });
    Object.defineProperty(document, "visibilityState", { configurable: true, get: () => "hidden" });
  });
  archive.status = { state: "on", checkedAt: at(0), maxAgeSeconds: 60 };
  await page.goto("/");
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
  expect(archive.count("api GET /api/status")).toBe(0);

  await setHidden(page, false);
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  expect(archive.count("api GET /api/status")).toBe(1);

  await setHidden(page, true);
  await page.clock.runFor(10 * 60_000);
  expect(archive.count("api GET /api/status")).toBe(1);
  await setHidden(page, false);
  await expect.poll(() => archive.count("api GET /api/status")).toBe(2);
});

test("before the first check the chip says so; a failing call says unavailable, then that it can't refresh", async ({ page, archive }) => {
  await page.clock.install({ time: T0 });
  archive.status = { state: "unknown", checkedAt: null, maxAgeSeconds: 60 };
  await page.goto("/");
  await expect(page.getByRole("status")).toHaveText("PC status not checked yet");

  archive.status = { state: "on", checkedAt: at(0), maxAgeSeconds: 60 };
  await page.clock.runFor(61_000);
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  archive.fail("GET", /^\/api\/status$/, 503, "internal", "Down.", 5);
  await page.clock.runFor(62_000);
  await expect(page.locator("[data-pc-state]")).toContainText("couldn't refresh");
  await expect(page.getByRole("status")).toHaveText("Your PC is on");

  await page.route("**/api/status", (route) => route.abort("connectionrefused"));
  await page.reload();
  await expect(page.getByRole("status")).toHaveText("PC status unavailable");
});

async function expectNoStatus(page: Page, archive: MockArchive) {
  await expect(page.locator("[data-pc-state]")).toHaveCount(0);
  await page.waitForTimeout(300);
  expect(archive.count("api GET /api/status")).toBe(0);
  await expect(page.getByRole("link", { name: "Skip to files" })).toHaveCount(0);
}

test("signed out, the page says so and doesn't ask for the PC status, which needs a sign-in", async ({ page, archive }) => {
  archive.account = "signed-out";
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeVisible();
  await expect(page.getByRole("navigation", { name: "Folders" })).toHaveCount(0);
  await expectNoStatus(page, archive);
});

test("members are refused, and get no PC status", async ({ page, archive }) => {
  archive.account = "member";
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Archive is for premium accounts" })).toBeVisible();
  await expectNoStatus(page, archive);
});

test("a sign-in that runs out while the page is open stops the status asking and says so", async ({ page, archive }) => {
  await page.clock.install({ time: T0 });
  archive.status = { state: "on", checkedAt: at(0), maxAgeSeconds: 60 };
  await page.goto("/");
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  archive.account = "signed-out";
  await page.clock.runFor(63_000);
  await expect(page.getByRole("status")).toHaveText("Sign in to see your PC's status");
  await page.clock.runFor(5 * 60_000);
  expect(archive.count("api GET /api/status")).toBe(2);
});

test("the open folder lists its subfolders, then its files in the shared order", async ({ page, archive }) => {
  archive.account = premium;
  const trips = archive.folder("Trips");
  archive.folder("Art");
  archive.asset("no-date-old.jpg", { uploadedAt: "2024-01-01T00:00:00.000Z" });
  archive.asset("year-2010.jpg", { capturedOn: { year: 2010 }, capturedOnSource: "user" });
  archive.asset("full-2010.jpg", { capturedOn: { year: 2010, month: 6, day: 15 }, capturedOnSource: "file" });
  archive.asset("no-date-new.pdf", { mime: "application/pdf", uploadedAt: "2025-01-01T00:00:00.000Z" });
  archive.asset("month-2010.mp4", { mime: "video/mp4", capturedOn: { year: 2010, month: 6 }, capturedOnSource: "user" });
  archive.asset("elsewhere.jpg", { folderId: trips.id });
  await page.goto("/");

  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
  const list = page.getByRole("list", { name: "Folders and files" });
  await expect(list.getByRole("link")).toHaveText([/Art/, /Trips/]);
  const rows = list.getByRole("button");
  await expect(rows).toHaveCount(5);
  const names = await rows.locator("span.text-sm").allTextContents();
  expect(names).toEqual(["full-2010.jpg", "month-2010.mp4", "year-2010.jpg", "no-date-new.pdf", "no-date-old.jpg"]);
  await expect(rows.first()).toContainText("June 15, 2010 · JPEG image · 2.5 MB");
  await expect(rows.nth(3)).toContainText("Uploaded January 1, 2025 · PDF");
});

test("folders open from the list, the tree and the breadcrumb, and Back returns", async ({ page, archive, isMobile }) => {
  const trips = archive.folder("Trips");
  const y2010 = archive.folder("2010", trips.id);
  archive.asset("beach.jpg", { folderId: y2010.id });
  await page.goto("/");

  await page.getByRole("list", { name: "Folders and files" }).getByRole("link", { name: /Trips/ }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Trips" })).toBeVisible();
  await expect(page).toHaveURL(new RegExp(`\\?folder=${trips.id}$`));

  const tree = page.getByRole("navigation", { name: "Folders" });
  if (isMobile) {
    await expect(tree.getByRole("link", { name: "Public" })).toBeHidden();
    await tree.getByRole("button", { name: "Show folders" }).click();
  }
  await expect(tree.getByRole("link", { name: "Trips" })).toHaveAttribute("aria-current", "page");
  await tree.getByRole("link", { name: "2010" }).click();
  await expect(page.getByRole("heading", { level: 2, name: "2010" })).toBeVisible();
  await expect(page.getByRole("button", { name: /beach\.jpg/ })).toBeVisible();
  const crumbs = page.getByRole("navigation", { name: "Breadcrumb" });
  await expect(crumbs).toHaveText("Public/Trips/2010");

  await crumbs.getByRole("link", { name: "Trips" }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Trips" })).toBeVisible();
  await page.goBack();
  await expect(page.getByRole("heading", { level: 2, name: "2010" })).toBeVisible();
  await page.goBack();
  await page.goBack();
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
});

test("an empty folder says so", async ({ page, archive }) => {
  const empty = archive.folder("Empty");
  await page.goto(`/?folder=${empty.id}`);
  await expect(page.getByText("This folder is empty.")).toBeVisible();
});

test("a failed listing offers Try again, and a missing folder links back to Public", async ({ page, archive }) => {
  archive.fail("GET", /^\/api\/folders\/[^/]+\/assets$/, 503, "database_unavailable", "Down.");
  archive.asset("photo.jpg");
  await page.goto("/");
  await expect(page.getByRole("alert")).toHaveText("Archive's database isn't answering. Try again in a moment.");
  await page.getByRole("button", { name: "Try again" }).click();
  await expect(page.getByRole("button", { name: /photo\.jpg/ })).toBeVisible();

  await page.goto("/?folder=00000000-0000-4000-8000-00000000dead");
  await expect(page.getByRole("alert")).toContainText("This folder isn't here.");
  await page.getByRole("link", { name: "Go to Public" }).click();
  await expect(page.getByRole("button", { name: /photo\.jpg/ })).toBeVisible();
});

function manyFiles(archive: MockArchive, count: number) {
  return Array.from({ length: count }, (_, index) =>
    archive.asset(`file-${String(index).padStart(3, "0")}.jpg`, {
      uploadedAt: new Date(Date.UTC(2026, 0, 1, 0, index)).toISOString(),
    }),
  );
}

test("long folders load a page at a time from the api as the list scrolls", async ({ page, archive }) => {
  archive.pageSize = 40;
  manyFiles(archive, 100);
  await page.goto("/");
  const rows = page.getByRole("list", { name: "Folders and files" }).getByRole("button");
  await expect(rows).toHaveCount(40);
  await expect(rows.first()).toContainText("file-099.jpg");
  expect(archive.count(/^api GET \/api\/folders\/[^/]+\/assets$/)).toBe(1);
  await page.getByRole("button", { name: "Show more" }).scrollIntoViewIfNeeded();
  await expect(rows).toHaveCount(80);
  await page.getByRole("button", { name: "Show more" }).scrollIntoViewIfNeeded();
  await expect(rows).toHaveCount(100);
  await expect(rows.last()).toContainText("file-000.jpg");
  await expect(page.getByRole("button", { name: /^Show more/ })).toHaveCount(0);
  expect(archive.count(/^api GET \/api\/folders\/[^/]+\/assets$/)).toBe(3);
  const names = await rows.locator("span.text-sm").allTextContents();
  expect(new Set(names).size).toBe(100);
});

test("without scroll events, Show more loads the next page; one that fails says so and offers Try again", async ({ page, archive }) => {
  // No IntersectionObserver, so only the button asks (as in a browser without it).
  await page.addInitScript(() => {
    Reflect.deleteProperty(window, "IntersectionObserver");
  });
  archive.pageSize = 30;
  manyFiles(archive, 70);
  await page.goto("/");
  const rows = page.getByRole("list", { name: "Folders and files" }).getByRole("button");
  await expect(rows).toHaveCount(30);
  await page.getByRole("button", { name: "Show more" }).click();
  await expect(rows).toHaveCount(60);
  archive.fail("GET", /^\/api\/folders\/[^/]+\/assets$/, 503, "database_unavailable", "Down.");
  await page.getByRole("button", { name: "Show more" }).click();
  await expect(page.getByRole("alert")).toHaveText("Archive's database isn't answering. Try again in a moment.");
  await page.getByRole("button", { name: "Try again" }).click();
  await expect(rows).toHaveCount(70);
  await expect(page.getByRole("button", { name: /^(Show more|Try again)/ })).toHaveCount(0);
});

test("Show more pressed from the keyboard keeps focus, then moves it to the first new file", async ({ page, archive, isMobile }) => {
  test.skip(isMobile, "keyboard");
  await page.addInitScript(() => {
    Reflect.deleteProperty(window, "IntersectionObserver");
  });
  archive.pageSize = 30;
  manyFiles(archive, 45);
  archive.delay("GET", /^\/api\/folders\/[^/]+\/assets$/, 400);
  await page.goto("/");
  const rows = page.getByRole("list", { name: "Folders and files" }).getByRole("button");
  await expect(rows).toHaveCount(30);
  const more = page.getByRole("button", { name: "Show more" });
  await more.focus();
  await page.keyboard.press("Enter");
  const loading = page.getByRole("button", { name: "Loading more…" });
  await expect(loading).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(rows).toHaveCount(45);
  expect(archive.count(/^api GET \/api\/folders\/[^/]+\/assets$/)).toBe(2);
  await expect(rows.nth(30)).toBeFocused();
  await expect(page.getByRole("button", { name: /^Show more/ })).toHaveCount(0);
  await page.keyboard.press("ArrowDown");
  await expect(rows.nth(31)).toBeFocused();
});

test("a link to a file in the first page draws its row as the Tab stop; one past the loaded pages still shows its details", async ({ page, archive, isMobile }) => {
  archive.pageSize = 100;
  const files = manyFiles(archive, 160);
  const row70 = files[160 - 70];
  const row150 = files[160 - 150];
  if (!row70 || !row150) {
    throw new Error("missing fixture");
  }
  await page.goto(`/?asset=${row70.id}`);
  await expect(page.getByRole("complementary", { name: row70.name })).toBeVisible();
  const list = page.getByRole("list", { name: "Folders and files" });
  await expect(list.locator(`[data-asset-id="${row70.id}"]`)).toHaveAttribute("aria-current", "true");
  if (!isMobile) {
    await expect(list.locator('[tabindex="0"]')).toHaveText([new RegExp(row70.name)]);
  }

  await page.goto(`/?asset=${row150.id}`);
  await expect(page.getByRole("complementary", { name: row150.name })).toBeVisible();
  await expect(page).toHaveURL(new RegExp(`asset=${row150.id}`));
  expect(archive.count(`api GET /api/assets/${row150.id}`)).toBe(1);
});

test("arrow keys move between rows; Enter selects", async ({ page, archive }) => {
  archive.asset("b.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  archive.asset("a.jpg", { uploadedAt: "2026-01-02T00:00:00.000Z" });
  await page.goto("/");
  const first = page.getByRole("button", { name: /a\.jpg/ });
  await first.focus();
  await page.keyboard.press("ArrowDown");
  await expect(page.getByRole("button", { name: /b\.jpg/ })).toBeFocused();
  await page.keyboard.press("Home");
  await expect(first).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.getByRole("complementary", { name: "a.jpg" })).toBeVisible();
});

test("the list is one Tab stop, on the selected row", async ({ page, archive, isMobile }) => {
  test.skip(isMobile, "phones show details over the list and move focus there");
  archive.folder("Trips");
  archive.asset("a.jpg", { uploadedAt: "2026-01-03T00:00:00.000Z" });
  archive.asset("b.jpg", { uploadedAt: "2026-01-02T00:00:00.000Z" });
  archive.asset("c.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  const list = page.getByRole("list", { name: "Folders and files" });
  await expect(list.locator('[tabindex="0"]')).toHaveText([/Trips/]);
  await list.getByRole("button", { name: /b\.jpg/ }).click();
  await expect(list.locator('[tabindex="0"]')).toHaveText([/b\.jpg/]);
  await page.keyboard.press("Tab");
  await expect(page.getByRole("complementary", { name: "b.jpg" }).getByRole("button", { name: "Close details" })).toBeFocused();
  await page.keyboard.press("Shift+Tab");
  await expect(list.getByRole("button", { name: /b\.jpg/ })).toBeFocused();
});

test("phones: the folded folder list takes only its own height", async ({ page, archive, isMobile }) => {
  test.skip(!isMobile, "phones only");
  archive.asset("one.jpg");
  await page.goto("/");
  await expect(page.getByRole("button", { name: /one\.jpg/ })).toBeVisible();
  const nav = await page.getByRole("navigation", { name: "Folders" }).boundingBox();
  expect(nav?.height ?? 0).toBeLessThan(80);
});

test("a file dropped outside the drop area never opens in the tab", async ({ page, archive }) => {
  const trips = archive.folder("Trips");
  await page.goto(`/?folder=${trips.id}`);
  await expect(page.getByRole("heading", { level: 2, name: "Trips" })).toBeVisible();
  const kept = await page.evaluate(() => {
    const transfer = new DataTransfer();
    transfer.items.add(new File([new Uint8Array(10)], "stray.jpg", { type: "image/jpeg" }));
    const results: boolean[] = [];
    for (const target of [document.querySelector("header"), document.querySelector("nav")]) {
      for (const type of ["dragover", "drop"]) {
        const event = new DragEvent(type, { dataTransfer: transfer, bubbles: true, cancelable: true });
        target?.dispatchEvent(event);
        results.push(event.defaultPrevented);
      }
    }
    return results;
  });
  expect(kept).toEqual([true, true, true, true]);
  expect(archive.count("api POST /api/uploads")).toBe(0);
});
