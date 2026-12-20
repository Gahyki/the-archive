import { expect, test } from "./fixtures.ts";
import { premium } from "./mock/archive.ts";

test("selecting a file shows its details and asks nothing of the PC", async ({ page, archive, isMobile }) => {
  const photo = archive.asset("IMG_0420.HEIC", {
    mime: "image/heic",
    size: 3_456_789,
    uploadedAt: "2026-03-01T09:30:00.000Z",
    uploaderSub: premium.sub,
    uploaderEmail: premium.email,
    capturedOn: { year: 2010, month: 6, day: 15 },
    capturedOnSource: "file",
    people: [archive.person("Ana"), archive.person("Bo")],
  });
  await page.goto("/");
  await page.getByRole("button", { name: /IMG_0420\.HEIC/ }).click();

  const details = page.getByRole("complementary", { name: "IMG_0420.HEIC" });
  await expect(details).toBeVisible();
  const row = (label: string) => details.locator("dl > div").filter({ has: page.locator("dt", { hasText: label }) });
  await expect(row("Type").locator("dd")).toHaveText("HEIC image");
  await expect(row("Size").locator("dd")).toHaveText("3.3 MB (3,456,789 bytes)");
  await expect(row("Uploaded").first().locator("time")).toHaveAttribute("datetime", "2026-03-01T09:30:00.000Z");
  await expect(row("Uploaded").first().locator("dd")).toContainText("2026");
  await expect(row("Uploaded by").locator("dd")).toHaveText(premium.email);
  await expect(row("Date taken").locator("dd")).toHaveText("June 15, 2010 (from the file)");
  await expect(row("People").getByRole("listitem")).toHaveText(["Ana", "Bo"]);
  // View follows the access policy, like every other button.
  await expect(details.getByRole("button", { name: "View" })).toHaveCount(1);
  await expect(page).toHaveURL(new RegExp(`asset=${photo.id}`));

  expect(archive.log.filter((line) => line.startsWith("store "))).toEqual([]);
  expect(archive.count(/\/view$/)).toBe(0);
  await expect(page.getByRole("dialog")).toHaveCount(0);

  if (isMobile) {
    await expect(details.getByRole("heading", { name: "IMG_0420.HEIC" })).toBeFocused();
  }
  await details.getByRole("button", { name: "Close details" }).click();
  await expect(details).toHaveCount(0);
  await expect(page.getByRole("button", { name: /IMG_0420\.HEIC/ })).toBeFocused();
  await expect(page).not.toHaveURL(/asset=/);
});

test("untagged files say so, and PDFs and audio have a date made", async ({ page, archive }) => {
  archive.asset("notes.pdf", { mime: "application/pdf", size: 900 });
  await page.goto("/");
  await page.getByRole("button", { name: /notes\.pdf/ }).click();
  const details = page.getByRole("complementary", { name: "notes.pdf" });
  await expect(details.getByText("Date made")).toBeVisible();
  await expect(details.getByText("Not set")).toBeVisible();
  await expect(details.getByText("No one tagged")).toBeVisible();
  await expect(details.locator("dl > div").filter({ hasText: "Size" }).locator("dd")).toHaveText("900 bytes");
});

test("a link to a selected file opens its details; a stale one is dropped", async ({ page, archive }) => {
  const song = archive.asset("song.mp3", { mime: "audio/mpeg" });
  await page.goto(`/?asset=${song.id}`);
  await expect(page.getByRole("complementary", { name: "song.mp3" })).toBeVisible();

  await page.goto("/?asset=00000000-0000-4000-8000-00000000beef");
  await expect(page.getByRole("button", { name: /song\.mp3/ })).toBeVisible();
  await expect(page).not.toHaveURL(/asset=/);
});

test("with the PC off, the details still show and say viewing needs it", async ({ page, archive }) => {
  archive.status = { state: "off", checkedAt: new Date().toISOString(), maxAgeSeconds: 60 };
  archive.storeOff = true;
  archive.asset("photo.jpg");
  await page.goto("/");
  await page.getByRole("button", { name: /photo\.jpg/ }).click();
  const details = page.getByRole("complementary", { name: "photo.jpg" });
  await expect(details.getByText("Your PC is off. Viewing needs it on.")).toBeVisible();
  await expect(details.getByText("JPEG image")).toBeVisible();
});

test("phones: the details cover the page; Tab stays in them, Esc closes them, focus goes back to the row", async ({ page, archive, isMobile }) => {
  test.skip(!isMobile, "phones only");
  archive.asset("beach.jpg");
  archive.asset("other.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  await page.getByRole("button", { name: /beach\.jpg/ }).click();
  const details = page.getByRole("complementary", { name: "beach.jpg" });
  await expect(details.getByRole("heading", { name: "beach.jpg" })).toBeFocused();
  const exposedBehind = await page.evaluate(() =>
    Array.from(document.querySelectorAll("a, button, input, select, h1, h2, [role='status']"))
      .filter((element) => !element.closest("aside") && !element.closest("[inert]"))
      .map((element) => `${element.tagName} ${element.textContent?.trim().slice(0, 30)}`),
  );
  expect(exposedBehind).toEqual([]);
  for (let index = 0; index < 12; index += 1) {
    await page.keyboard.press("Tab");
    const inside = await page.evaluate(() => {
      const active = document.activeElement;
      return active === document.body || Boolean(active?.closest("aside"));
    });
    expect(inside).toBe(true);
  }
  await page.keyboard.press("Shift+Tab");
  expect(await page.evaluate(() => Boolean(document.activeElement?.closest("aside")))).toBe(true);
  await page.keyboard.press("Escape");
  await expect(details).toHaveCount(0);
  await expect(page.getByRole("button", { name: /beach\.jpg/ })).toBeFocused();
});

test("phones: Back closes the details and stays in the folder", async ({ page, archive, isMobile }) => {
  test.skip(!isMobile, "phones only");
  const trips = archive.folder("Trips");
  archive.asset("in-trips.jpg", { folderId: trips.id });
  await page.goto("/");
  await page.getByRole("list", { name: "Folders and files" }).getByRole("link", { name: /Trips/ }).click();
  await page.getByRole("button", { name: /in-trips\.jpg/ }).click();
  await expect(page.getByRole("complementary", { name: "in-trips.jpg" })).toBeVisible();
  await page.goBack();
  await expect(page.getByRole("complementary", { name: "in-trips.jpg" })).toHaveCount(0);
  await expect(page.getByRole("heading", { level: 2, name: "Trips", exact: true })).toBeVisible();
  await expect(page).toHaveURL(new RegExp(`\\?folder=${trips.id}$`));
  await expect(page.getByRole("button", { name: /in-trips\.jpg/ })).toBeFocused();

  await page.getByRole("button", { name: /in-trips\.jpg/ }).click();
  await page.getByRole("complementary", { name: "in-trips.jpg" }).getByRole("button", { name: "Close details" }).click();
  await expect(page.getByRole("complementary", { name: "in-trips.jpg" })).toHaveCount(0);
  await page.goBack();
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
});
