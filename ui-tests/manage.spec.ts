import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";
import { owner, premium, publicRoot } from "./mock/archive.ts";

const list = (page: Page) => page.getByRole("list", { name: "Folders and files" });

async function select(page: Page, name: string) {
  await list(page).getByRole("button", { name: new RegExp(name.replace(".", "\\.")) }).click();
  return page.getByRole("complementary", { name });
}

test("a new folder goes in the open folder, with its visibility", async ({ page, archive }) => {
  await page.goto("/");
  await page.getByRole("button", { name: "New folder" }).click();
  const dialog = page.getByRole("dialog", { name: "New folder in Public" });
  const name = dialog.getByLabel("Folder name");
  await expect(name).toBeFocused();
  await name.fill("a/b");
  await dialog.getByRole("button", { name: "Make folder" }).click();
  await expect(dialog.getByRole("alert")).toHaveText("Names cannot contain / or \\ or control characters.");
  expect(archive.count("api POST /api/folders")).toBe(0);

  await name.fill("Trips");
  await dialog.getByRole("button", { name: "Make folder" }).click();
  await expect(dialog).toHaveCount(0);
  await expect(list(page).getByRole("link", { name: /Trips/ })).toBeVisible();
  expect(archive.bodies.find((entry) => entry.route === "createFolder")?.body).toEqual({
    parentId: publicRoot.id,
    name: "Trips",
    visibility: "public",
  });

  await page.getByRole("button", { name: "New folder" }).click();
  await page.getByRole("dialog").getByLabel("Folder name").fill("trips");
  await page.getByRole("dialog").getByRole("button", { name: "Make folder" }).click();
  await expect(page.getByRole("dialog").getByRole("alert")).toHaveText("A folder with that name is already here.");
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
});

test("a file can be renamed, moved and deleted by its uploader", async ({ page, archive }) => {
  const trips = archive.folder("Trips");
  archive.asset("beach.jpg");
  archive.asset("other.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");

  let details = await select(page, "beach.jpg");
  await details.getByRole("button", { name: "Rename" }).click();
  const rename = page.getByRole("dialog", { name: "Rename file" });
  await expect(rename.getByLabel("File name")).toBeFocused();
  await page.keyboard.type("sunset");
  await expect(rename.getByLabel("File name")).toHaveValue("sunset.jpg");
  await rename.getByRole("button", { name: "Rename" }).click();
  await expect(rename).toHaveCount(0);
  details = page.getByRole("complementary", { name: "sunset.jpg" });
  await expect(details).toBeVisible();

  await details.getByRole("button", { name: "Move" }).click();
  const move = page.getByRole("dialog", { name: "Move sunset.jpg" });
  await expect(move.getByRole("radio")).toHaveCount(1);
  await move.getByRole("radio", { name: "Public / Trips" }).check();
  await move.getByRole("button", { name: "Move" }).click();
  await expect(move).toHaveCount(0);
  await expect(list(page).getByRole("button", { name: /sunset\.jpg/ })).toHaveCount(0);
  await expect(list(page).getByRole("button", { name: /other\.jpg/ })).toBeFocused();
  expect(archive.bodies.find((entry) => entry.route === "updateAsset" && "folderId" in (entry.body as object))?.body).toEqual({
    folderId: trips.id,
  });

  details = await select(page, "other.jpg");
  await details.getByRole("button", { name: "Delete" }).click();
  const confirm = page.getByRole("dialog", { name: "Delete other.jpg?" });
  await confirm.getByRole("button", { name: "Delete" }).click();
  await expect(confirm).toHaveCount(0);
  await expect(page.getByText("This folder is empty.")).toHaveCount(0);
  await expect(list(page).getByRole("button")).toHaveCount(0);
  await expect(list(page).getByRole("link", { name: /Trips/ })).toHaveCount(1);
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeFocused();
});

test("deleting a file puts focus on the next row", async ({ page, archive }) => {
  archive.asset("a.jpg", { uploadedAt: "2026-01-03T00:00:00.000Z" });
  archive.asset("b.jpg", { uploadedAt: "2026-01-02T00:00:00.000Z" });
  archive.asset("c.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  const details = await select(page, "b.jpg");
  await details.getByRole("button", { name: "Delete" }).click();
  await page.getByRole("dialog").getByRole("button", { name: "Delete" }).click();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(list(page).getByRole("button", { name: /c\.jpg/ })).toBeFocused();
  await expect(page.locator('[aria-live="polite"]')).toHaveText("Deleted b.jpg.");
});

test("while a delete runs, Esc and Cancel don't pretend to stop it; a late answer leaves other dialogs alone", async ({ page, archive, isMobile }) => {
  test.skip(isMobile, "the list and details side by side");
  const trips = archive.folder("Trips");
  archive.asset("a.jpg", { folderId: trips.id });
  archive.asset("b.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  archive.delay("DELETE", /^\/api\/assets\//, 1500);
  await page.goto("/");
  await list(page).getByRole("link", { name: /Trips/ }).click();
  let details = await select(page, "a.jpg");
  await details.getByRole("button", { name: "Delete" }).click();
  const confirm = page.getByRole("dialog", { name: "Delete a.jpg?" });
  await confirm.getByRole("button", { name: "Delete" }).click();
  await expect(confirm.getByRole("button", { name: "Working…" })).toBeVisible();
  await expect(confirm.getByRole("button", { name: "Cancel" })).toBeDisabled();
  await page.keyboard.press("Escape");
  await expect(confirm).toBeVisible();
  await expect(confirm).toHaveCount(0);
  await expect(list(page).getByRole("button", { name: /a\.jpg/ })).toHaveCount(0);

  archive.asset("a2.jpg", { folderId: trips.id });
  await page.reload();
  details = await select(page, "a2.jpg");
  await details.getByRole("button", { name: "Delete" }).click();
  await page.getByRole("dialog").getByRole("button", { name: "Delete" }).click();
  await page.goBack();
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
  details = await select(page, "b.jpg");
  await details.getByRole("button", { name: "Rename" }).click();
  await expect(page.getByRole("dialog", { name: "Rename file" })).toBeVisible();
  await expect.poll(() => archive.count(/^api DELETE /)).toBe(2);
  await page.waitForTimeout(1800);
  await expect(page.getByRole("dialog", { name: "Rename file" })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "b.jpg" })).toBeVisible();
  await expect(page).toHaveURL(/asset=/);
});

/** Phones keep Rename, Move and Delete folder behind More. */
async function folderAction(page: Page, isMobile: boolean, name: string) {
  if (isMobile) {
    const more = page.getByRole("button", { name: "More folder actions" });
    if ((await more.getAttribute("aria-expanded")) !== "true") {
      await more.click();
    }
  }
  await page.getByRole("button", { name, exact: true }).click();
}

test("a folder can be renamed and moved; one with files can't be deleted", async ({ page, archive, isMobile }) => {
  const trips = archive.folder("Trips");
  archive.folder("Art");
  archive.asset("beach.jpg", { folderId: trips.id });
  await page.goto(`/?folder=${trips.id}`);

  await folderAction(page, isMobile, "Rename folder");
  await page.getByRole("dialog").getByLabel("Folder name").fill("Holidays");
  await page.getByRole("dialog").getByRole("button", { name: "Rename" }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Holidays" })).toBeVisible();

  await folderAction(page, isMobile, "Move folder");
  const move = page.getByRole("dialog", { name: "Move Holidays" });
  await expect(move.getByRole("radio")).toHaveCount(1);
  await move.getByRole("radio", { name: "Public / Art" }).check();
  await move.getByRole("button", { name: "Move" }).click();
  await expect(page.getByRole("navigation", { name: "Breadcrumb" })).toHaveText("Public/Art/Holidays");

  await folderAction(page, isMobile, "Delete folder");
  const confirm = page.getByRole("dialog", { name: "Delete Holidays?" });
  await confirm.getByRole("button", { name: "Delete folder" }).click();
  await expect(confirm.getByRole("alert")).toHaveText("Only empty folders can be deleted.");
  await confirm.getByRole("button", { name: "Cancel" }).click();

  const empty = archive.folder("Empty");
  await page.goto(`/?folder=${empty.id}`);
  await folderAction(page, isMobile, "Delete folder");
  await page.getByRole("dialog").getByRole("button", { name: "Delete folder" }).click();
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
  await expect(list(page).getByRole("link", { name: /Empty/ })).toHaveCount(0);
});

test("premium accounts tag anything public but edit only what they uploaded", async ({ page, archive }) => {
  archive.account = premium;
  const ownersFolder = archive.folder("Owner's", publicRoot.id, { ownerSub: owner.sub });
  archive.asset("mine.jpg", { uploaderSub: premium.sub, uploaderEmail: premium.email });
  archive.asset("theirs.jpg", { uploaderSub: owner.sub, uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");

  await expect(page.getByRole("button", { name: "Upload", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "New folder" })).toBeVisible();
  for (const label of ["Rename folder", "Move folder", "Delete folder"]) {
    await expect(page.getByRole("button", { name: label })).toHaveCount(0);
  }

  const theirs = await select(page, "theirs.jpg");
  await expect(theirs.getByRole("button", { name: "View" })).toBeVisible();
  await expect(theirs.getByRole("button", { name: "Edit tags" })).toBeVisible();
  for (const label of ["Rename", "Move", "Delete"]) {
    await expect(theirs.getByRole("button", { name: label, exact: true })).toHaveCount(0);
  }
  await theirs.getByRole("button", { name: "Close details" }).click();
  const mine = await select(page, "mine.jpg");
  for (const label of ["Rename", "Move", "Delete"]) {
    await expect(mine.getByRole("button", { name: label, exact: true })).toBeVisible();
  }

  await page.goto(`/?folder=${ownersFolder.id}`);
  await expect(page.getByRole("button", { name: "Upload", exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Rename folder" })).toHaveCount(0);
});

for (const { visibility, heading, name } of [
  { visibility: "private", heading: "Private", name: "Mine" },
  { visibility: "shared", heading: "Shared", name: "Ours" },
] as const) {
  test(`${visibility} folders the api lists are marked, and no folders can be made in them yet`, async ({ page, archive, isMobile }) => {
    const mine = archive.folder(name, null, { visibility, ownerSub: owner.sub });
    archive.asset("secret.jpg", { folderId: mine.id });
    await page.goto("/");
    const tree = page.getByRole("navigation", { name: "Folders" });
    if (isMobile) {
      await tree.getByRole("button", { name: "Show folders" }).click();
    }
    await expect(tree.getByRole("heading", { name: heading })).toBeVisible();
    await tree.getByRole("link", { name: `${name} ${visibility}` }).click();
    await expect(page).toHaveURL(new RegExp(mine.id));
    await expect(list(page).getByRole("button", { name: /secret\.jpg/ })).toBeVisible();
    await expect(page.getByRole("button", { name: "Upload", exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "New folder" })).toHaveCount(0);
  });
}

for (const { width, height, top } of [
  { width: 390, height: 844, top: 0.4 },
  { width: 320, height: 568, top: 0.65 },
]) {
  test(`on a ${width} wide phone the folder actions take one row and the first file starts near the top`, async ({ page, archive, isMobile }) => {
    test.skip(!isMobile, "phones only");
    await page.setViewportSize({ width, height });
    const trips = archive.folder("Trips");
    archive.asset("IMG_20261218_094512_with_a_long_name_from_the_phone.jpg", {
      folderId: trips.id,
      mime: "image/jpeg",
      size: 880,
      capturedOn: { year: 2021, month: 3, day: 4 },
      capturedOnSource: "file",
    });
    archive.asset("IMG_0001.MOV", { folderId: trips.id, mime: "video/quicktime", size: 78, uploadedAt: "2026-12-18T09:30:00.000Z" });
    await page.goto(`/?folder=${trips.id}`);
    const rows = list(page).getByRole("button");
    await expect(rows).toHaveCount(2);

    const first = await rows.first().boundingBox();
    expect(first?.y ?? Number.POSITIVE_INFINITY, "the first file's top").toBeLessThan(height * top);

    // Every row's text shows whole: nothing overflows its line, and no part of a line (a date, a type, a size) splits.
    const cut = await rows.evaluateAll((buttons) =>
      buttons.flatMap((button) =>
        Array.from(button.querySelectorAll<HTMLElement>("span.block"))
          .filter((span) => span.scrollWidth > span.clientWidth + 1)
          .map((span) => span.textContent),
      ),
    );
    expect(cut).toEqual([]);
    const split = await rows.evaluateAll((buttons) =>
      buttons.flatMap((button) => {
        const meta = button.querySelectorAll("span.block")[1];
        const parts = meta ? Array.from(meta.querySelectorAll(":scope > span")) : [];
        return parts.filter((part) => part.getClientRects().length > 1).map((part) => part.textContent);
      }),
    );
    expect(split, "parts split across lines").toEqual([]);
    await expect(rows.nth(0)).toContainText("880 bytes");
    await expect(rows.nth(1)).toContainText("78 bytes");

    const shown = page.locator("#files").getByRole("button").filter({ visible: true });
    const tops = await shown.evaluateAll((buttons) =>
      buttons.filter((button) => !button.closest("[data-row-list]")).map((button) => button.getBoundingClientRect().top),
    );
    expect(tops).toHaveLength(3);
    expect(new Set(tops).size, "one row of folder actions").toBe(1);
    for (const name of ["Rename folder", "Move folder", "Delete folder"]) {
      await expect(page.getByRole("button", { name })).toBeHidden();
    }

    const more = page.getByRole("button", { name: "More folder actions" });
    await expect(more).toHaveAttribute("aria-expanded", "false");
    await more.click();
    await expect(more).toHaveAttribute("aria-expanded", "true");
    await page.getByRole("button", { name: "Rename folder" }).click();
    await expect(page.getByRole("dialog", { name: "Rename folder" })).toBeVisible();
  });
}
