import type { Page } from "@playwright/test";
import { Asset, AssetListResponse } from "../../web/src/contract/assets.ts";
import { expect, fileRows, fixture, newFolder, select, test, uniqueName, upload } from "./support.ts";

async function tag(page: Page, name: string, date: { year: string; month?: string; day?: string }, people: string[] = []) {
  const details = await select(page, name);
  await details.getByRole("button", { name: "Edit tags" }).click();
  const form = page.getByRole("form", { name: "Edit tags" });
  await form.getByLabel("Year").fill(date.year);
  if (date.month) {
    await form.getByLabel("Month").selectOption({ label: date.month });
  }
  if (date.day) {
    await form.getByLabel("Day").selectOption(date.day);
  }
  const box = form.getByRole("combobox", { name: "People" });
  for (const person of people) {
    await box.fill(person);
    await box.press("Enter");
  }
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form).toHaveCount(0);
}

async function names(page: Page): Promise<string[]> {
  return fileRows(page).locator("span.text-sm").allTextContents();
}

test("tags set the order: newest date taken first, a year alone after that year's days, then the rest by upload time", async ({
  watched: page,
}) => {
  test.slow();
  const png = await fixture("pixels.png", "image/png");
  await newFolder(page, uniqueName("Order"));
  // Uploaded in this order, so the untagged ones sort newest upload first.
  await upload(page, [
    { ...png, name: "a first upload.png" },
    { ...png, name: "b year only.png" },
    await fixture("photo-2010-06-15.jpg", "image/jpeg", "c from its exif.jpg"),
    { ...png, name: "d month.png" },
    { ...png, name: "e last upload.png" },
    { ...png, name: "f same day.png" },
  ]);
  await tag(page, "b year only.png", { year: "2010" });
  await tag(page, "d month.png", { year: "2012", month: "March" }, ["Ana Kim", "Bo"]);
  await tag(page, "f same day.png", { year: "2010", month: "June", day: "15" }, ["ana  kim"]);

  const expected = [
    "d month.png",
    // Same day: the newer upload first.
    "f same day.png",
    "c from its exif.jpg",
    "b year only.png",
    "e last upload.png",
    "a first upload.png",
  ];
  await expect.poll(() => names(page)).toEqual(expected);
  await page.reload();
  await expect.poll(() => names(page)).toEqual(expected);

  // The api answers in the same order, and the two spellings of Ana are one person.
  const folderId = new URL(page.url()).searchParams.get("folder");
  const listing = AssetListResponse.parse(await (await page.request.get(`/api/folders/${folderId}/assets`)).json());
  expect(listing.assets.map((asset) => asset.name)).toEqual(expected);
  const d = Asset.parse(listing.assets[0]);
  const f = Asset.parse(listing.assets[1]);
  expect(d.people.map((person) => person.name)).toEqual(["Ana Kim", "Bo"]);
  expect(f.people.map((person) => person.id)).toEqual([d.people[0]?.id]);
  expect(f.capturedOnSource).toBe("user");
  expect(listing.assets[2]?.capturedOnSource).toBe("file");

  // People suggestions come from earlier tags.
  const details = await select(page, "a first upload.png");
  await details.getByRole("button", { name: "Edit tags" }).click();
  const box = page.getByRole("form", { name: "Edit tags" }).getByRole("combobox", { name: "People" });
  await box.fill("an");
  await expect(page.getByRole("option", { name: "Ana Kim" })).toBeVisible();
});
