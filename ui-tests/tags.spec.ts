import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";

async function editTags(page: Page, name: string) {
  await page.getByRole("button", { name: new RegExp(name.replace(".", "\\.")) }).click();
  await page.getByRole("complementary", { name }).getByRole("button", { name: "Edit tags" }).click();
  return page.getByRole("form", { name: "Edit tags" });
}

test("a full date and people from autocomplete are saved, and the list re-sorts", async ({ page, archive }) => {
  const ana = archive.person("Ana");
  archive.asset("tagged.jpg", { people: [ana], capturedOn: { year: 2012 }, capturedOnSource: "user" });
  archive.asset("plain.jpg");
  await page.goto("/");
  const rows = page.getByRole("list", { name: "Folders and files" }).getByRole("button");
  await expect(rows.first()).toContainText("tagged.jpg");

  const form = await editTags(page, "plain.jpg");
  await form.getByLabel("Year").fill("2013");
  await form.getByLabel("Month").selectOption({ label: "June" });
  await form.getByLabel("Day").selectOption("15");

  const people = form.getByRole("combobox", { name: "People" });
  await people.fill("an");
  await expect(form.getByRole("option", { name: "Ana" })).toBeVisible();
  await people.press("ArrowDown");
  await expect(form.getByRole("option", { name: "Ana" })).toHaveAttribute("aria-selected", "true");
  await expect(people).toHaveAttribute("aria-activedescendant", /.+/);
  await people.press("Enter");
  await people.fill("Zoë   Park");
  await people.press("Enter");
  await people.fill("Cy");
  await form.getByRole("button", { name: "Save tags" }).click();

  await expect(form).toHaveCount(0);
  expect(archive.bodies.find((entry) => entry.route === "setTags")?.body).toEqual({
    capturedOn: { year: 2013, month: 6, day: 15 },
    people: ["Ana", "Zoë Park", "Cy"],
  });
  const details = page.getByRole("complementary", { name: "plain.jpg" });
  await expect(details.getByText("June 15, 2013")).toBeVisible();
  await expect(details.locator("dd li")).toHaveText(["Ana", "Zoë Park", "Cy"]);
  await expect(rows.first()).toContainText("plain.jpg");
  await expect(details.getByRole("button", { name: "Edit tags" })).toBeFocused();
  await expect(page.locator('[aria-live="polite"]')).toHaveText("Saved tags for plain.jpg.");
});

test("a bad date names the field; a year alone is fine", async ({ page, archive }) => {
  archive.asset("photo.jpg");
  await page.goto("/");
  const form = await editTags(page, "photo.jpg");
  const year = form.getByLabel("Year");
  await expect(form.getByLabel("Day")).toBeDisabled();
  await year.fill("999");
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form.getByRole("alert")).toHaveText("Enter a year from 1000 to 9999, like 2010.");
  await expect(year).toBeFocused();
  await expect(year).toHaveAttribute("aria-invalid", "true");
  expect(archive.count(/^api PUT /)).toBe(0);

  await year.fill("2012");
  await form.getByLabel("Month").selectOption({ label: "February" });
  await expect(form.getByLabel("Day").locator("option")).toHaveCount(30);
  await form.getByLabel("Month").selectOption({ label: "No month" });
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form).toHaveCount(0);
  expect(archive.bodies.find((entry) => entry.route === "setTags")?.body).toEqual({ capturedOn: { year: 2012 }, people: [] });
  await expect(page.getByRole("complementary", { name: "photo.jpg" }).getByText("2012", { exact: true })).toBeVisible();
});

test("a date that hasn't happened yet is refused at its field, before anything is sent", async ({ page, archive }) => {
  archive.asset("one-page.pdf", { mime: "application/pdf" });
  await page.goto("/");
  const form = await editTags(page, "one-page.pdf");
  const year = form.getByLabel("Year");
  await year.fill(String(new Date().getUTCFullYear() + 2));
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form.getByRole("alert")).toHaveText("That date hasn't happened yet.");
  await expect(year).toBeFocused();
  await expect(year).toHaveAttribute("aria-invalid", "true");
  expect(archive.count(/^api PUT /)).toBe(0);
});

test("a date from the file can be cleared, and people removed", async ({ page, archive }) => {
  archive.asset("IMG_0005.HEIC", {
    mime: "image/heic",
    capturedOn: { year: 2010, month: 6, day: 15 },
    capturedOnSource: "file",
    people: [archive.person("Ana"), archive.person("Bo")],
  });
  await page.goto("/");
  const form = await editTags(page, "IMG_0005.HEIC");
  await expect(form.getByText(/Filled in from the file\./)).toBeVisible();
  await form.getByRole("button", { name: "Clear date" }).click();
  await form.getByRole("button", { name: "Remove Ana" }).click();
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form).toHaveCount(0);
  expect(archive.bodies.find((entry) => entry.route === "setTags")?.body).toEqual({ capturedOn: null, people: ["Bo"] });
  await expect(page.getByRole("complementary", { name: "IMG_0005.HEIC" }).getByText("Not set")).toBeVisible();
});

test("a refused save keeps the form and says why", async ({ page, archive }) => {
  archive.asset("photo.jpg");
  archive.fail("PUT", /\/tags$/, 403, "forbidden", "You can't tag files here.");
  await page.goto("/");
  const form = await editTags(page, "photo.jpg");
  await form.getByLabel("Year").fill("2001");
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form.getByRole("alert")).toHaveText("You can't tag files here.");
  await form.getByRole("button", { name: "Cancel" }).click();
  await expect(form).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Edit tags" })).toBeFocused();
});

test("a new month without the chosen day clears the day and says so", async ({ page, archive }) => {
  archive.asset("photo.jpg", { capturedOn: { year: 2013, month: 1, day: 31 }, capturedOnSource: "user" });
  await page.goto("/");
  const form = await editTags(page, "photo.jpg");
  await expect(form.getByLabel("Day")).toHaveValue("31");
  await form.getByLabel("Month").selectOption({ label: "February" });
  await expect(form.getByLabel("Day")).toHaveValue("");
  await expect(form.getByRole("status")).toHaveText("Day 31 cleared: February 2013 has 28 days.");
  await form.getByLabel("Year").fill("2012");
  await expect(form.getByText(/cleared/)).toHaveCount(0);
  await form.getByRole("button", { name: "Save tags" }).click();
  await expect(form).toHaveCount(0);
  expect(archive.bodies.find((entry) => entry.route === "setTags")?.body).toMatchObject({
    capturedOn: { year: 2012, month: 2 },
  });
});

/** Whether a select's chosen option fits inside it, next to its arrow: the text's width against the room it has. */
function selectTextFits(select: HTMLSelectElement): { text: string; width: number; room: number } {
  const style = getComputedStyle(select);
  const context = document.createElement("canvas").getContext("2d");
  if (!context) {
    throw new Error("no canvas");
  }
  context.font = `${style.fontWeight} ${style.fontSize} ${style.fontFamily}`;
  const text = select.options[select.selectedIndex]?.text ?? "";
  // Chromium draws the arrow inside the select; 24 px is its width with room to spare.
  const room = select.clientWidth - Number.parseFloat(style.paddingLeft) - Number.parseFloat(style.paddingRight) - 24;
  return { text, width: context.measureText(text).width, room };
}

for (const size of [null, { width: 360, height: 740 }, { width: 320, height: 568 }]) {
  test(`the date selects show their whole text, No day included${size ? `, ${size.width} wide` : ""}`, async ({ page, archive }) => {
    if (size) {
      await page.setViewportSize(size);
    }
    archive.asset("photo.jpg");
    await page.goto("/");
    const form = await editTags(page, "photo.jpg");
    await form.getByLabel("Year").fill("2013");
    const month = form.getByLabel("Month");
    const day = form.getByLabel("Day");
    for (const label of ["No month", "September", "February", "December"]) {
      await month.selectOption({ label });
      const fit = await month.evaluate(selectTextFits);
      expect(fit.width, `${fit.text} in Month`).toBeLessThanOrEqual(fit.room);
    }
    for (const value of ["", "28"]) {
      await day.selectOption(value);
      const fit = await day.evaluate(selectTextFits);
      expect(fit.width, `${fit.text} in Day`).toBeLessThanOrEqual(fit.room);
    }
    await month.selectOption({ label: "No month" });
    const fit = await day.evaluate(selectTextFits);
    expect(fit.width, `${fit.text} in Day with no month`).toBeLessThanOrEqual(fit.room);
  });
}

test("open suggestions leave Save tags and Cancel in view and pressable", async ({ page, archive, isMobile }) => {
  const names = ["Ana", "Anabel", "Anders", "Andrea", "Andy", "Ani", "Anita", "Anton"];
  archive.asset("tagged.jpg", { people: names.map((name) => archive.person(name)) });
  archive.asset("plain.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  const form = await editTags(page, "plain.jpg");
  const people = form.getByRole("combobox", { name: "People" });
  await people.fill("an");
  const list = form.getByRole("listbox", { name: "Suggested people" });
  await expect(list.getByRole("option")).toHaveCount(8);
  await expect(people).toHaveAttribute("aria-expanded", "true");

  for (const name of ["Save tags", "Cancel"]) {
    const button = form.getByRole("button", { name });
    await button.scrollIntoViewIfNeeded();
    const seen = await button.evaluate((element) => {
      const rect = element.getBoundingClientRect();
      const listRect = document.querySelector('[role="listbox"]')?.getBoundingClientRect();
      const hit = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
      return { below: listRect !== undefined && rect.top >= listRect.bottom, reached: hit !== null && element.contains(hit) };
    });
    expect(seen.below, `${name} is below the list`).toBe(true);
    expect(seen.reached, `${name} is what a press there reaches`).toBe(true);
  }
  await expect(list).toBeVisible();

  const save = form.getByRole("button", { name: "Save tags" });
  if (isMobile) {
    await save.tap();
  } else {
    await save.click();
  }
  await expect(form).toHaveCount(0);
  expect(archive.bodies.find((entry) => entry.route === "setTags")?.body).toEqual({ capturedOn: null, people: ["an"] });
});

test("with a list that scrolls, Tab goes on to Save tags and the keys' option stays in sight", async ({ page, archive }) => {
  const names = ["Ana", "Anabel", "Anders", "Andrea", "Andy", "Ani", "Anita", "Annabelle Fitzgerald-Montgomery"];
  archive.asset("tagged.jpg", { people: names.map((name) => archive.person(name)) });
  archive.asset("plain.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  const form = await editTags(page, "plain.jpg");
  const people = form.getByRole("combobox", { name: "People" });
  const list = form.getByRole("listbox", { name: "Suggested people" });
  await people.fill("an");
  await expect(list.getByRole("option")).toHaveCount(8);
  expect(await list.evaluate((element) => element.scrollHeight > element.clientHeight), "the list scrolls").toBe(true);

  for (let press = 0; press < 8; press += 1) {
    await people.press("ArrowDown");
  }
  const last = list.getByRole("option", { name: "Annabelle Fitzgerald-Montgomery" });
  await expect(last).toHaveAttribute("aria-selected", "true");
  const inSight = () =>
    last.evaluate((option) => {
      const box = option.getBoundingClientRect();
      const frame = (option.parentElement as HTMLElement).getBoundingClientRect();
      return box.top >= frame.top - 1 && box.bottom <= frame.bottom + 1;
    });
  await expect.poll(inSight).toBe(true);

  await people.press("Tab");
  await expect(form.getByRole("button", { name: "Save tags" })).toBeFocused();
  await expect(list).toBeHidden();
});

test("suggestions still close with Escape and Tab, and keys choose from them", async ({ page, archive }) => {
  archive.asset("tagged.jpg", { people: [archive.person("Ana"), archive.person("Anton")] });
  archive.asset("plain.jpg", { uploadedAt: "2026-01-01T00:00:00.000Z" });
  await page.goto("/");
  const form = await editTags(page, "plain.jpg");
  const people = form.getByRole("combobox", { name: "People" });
  const list = form.getByRole("listbox", { name: "Suggested people" });
  await people.fill("an");
  await expect(list).toBeVisible();
  await people.press("Escape");
  await expect(list).toBeHidden();
  await expect(form).toBeVisible();
  await people.fill("ant");
  await expect(list.getByRole("option")).toHaveText(["Anton"]);
  await people.press("Tab");
  await expect(list).toBeHidden();
  await people.focus();
  await expect(list).toBeVisible();
  await people.press("ArrowDown");
  await people.press("Enter");
  await expect(form.getByRole("list", { name: "People tagged" })).toHaveText("Anton×");
  await expect(list).toBeHidden();
});
