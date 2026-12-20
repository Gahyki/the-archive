import { expect, test } from "./fixtures.ts";
import { premium } from "./mock/archive.ts";
import { webUrl } from "./ports.ts";

const SIGNED_OUT_NOTE = "You signed out of Archive. You may still be signed in at app.gahyki.com.";

test("signed out, Sign in goes to the api's start route; back without a session, the page says why and the address is clean", async ({
  page,
  archive,
}) => {
  archive.account = "signed-out";
  await page.goto("/");
  const signIn = page.getByRole("link", { name: "Sign in" });
  await expect(signIn).toHaveAttribute("href", "/api/auth/sign-in");
  await expect(page.getByRole("alert")).toHaveCount(0);
  await expect(page.getByText(SIGNED_OUT_NOTE)).toHaveCount(0);
  await signIn.click();
  await expect(page.getByRole("alert")).toHaveText("Sign-in isn't set up yet.");
  await expect(page).toHaveURL(`${webUrl}/`);
  expect(archive.count("api GET /api/auth/sign-in")).toBe(1);
});

test("a sign-in that didn't work says so once: the fragment leaves the address, and a reload shows nothing", async ({ page, archive }) => {
  archive.account = "signed-out";
  await page.goto("/?folder=x#sign-in=failed");
  await expect(page.getByRole("alert")).toHaveText("Sign-in didn't work. Try again.");
  await expect(page).toHaveURL(`${webUrl}/?folder=x`);
  await page.reload();
  await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeVisible();
  await expect(page.getByRole("alert")).toHaveCount(0);
});

test("Sign out in the header ends the session: the status stops, and the page says app.gahyki.com may still be signed in", async ({
  page,
  archive,
}) => {
  await page.clock.install();
  archive.account = premium;
  await page.goto("/");
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  await page.getByRole("banner").getByRole("button", { name: "Sign out" }).press("Enter");
  // The button is gone, so the focus goes to the heading, and a screen reader hears the note.
  await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeFocused();
  await expect(page.locator('[aria-live="polite"]')).toHaveText(SIGNED_OUT_NOTE);
  await expect(page.getByRole("main").getByText(SIGNED_OUT_NOTE)).toBeVisible();
  await expect(page.getByRole("link", { name: "Sign in" })).toBeVisible();
  await expect(page.getByRole("navigation", { name: "Folders" })).toHaveCount(0);
  await expect(page.locator("[data-pc-state]")).toHaveCount(0);
  expect(archive.count("api POST /api/auth/sign-out")).toBe(1);
  const asked = archive.count("api GET /api/status");
  await page.clock.runFor(5 * 60_000);
  expect(archive.count("api GET /api/status")).toBe(asked);
});

test("a member's refused screen has Sign out too", async ({ page, archive }) => {
  archive.account = "member";
  await page.goto("/");
  await expect(page.getByRole("heading", { name: "Archive is for premium accounts" })).toBeVisible();
  await page.getByRole("main").getByRole("button", { name: "Sign out" }).press("Enter");
  await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeFocused();
  await expect(page.locator('[aria-live="polite"]')).toHaveText(SIGNED_OUT_NOTE);
  expect(archive.count("api POST /api/auth/sign-out")).toBe(1);
});

test("a sign-in notice from a load that was signed in anyway doesn't show after a later Sign out", async ({ page, archive }) => {
  archive.account = premium;
  await page.goto("/#sign-in=failed");
  await expect(page.getByRole("status")).toHaveText("Your PC is on");
  await expect(page.getByRole("alert")).toHaveCount(0);
  await page.getByRole("banner").getByRole("button", { name: "Sign out" }).click();
  await expect(page.getByRole("main").getByText(SIGNED_OUT_NOTE)).toBeVisible();
  await expect(page.getByRole("alert")).toHaveCount(0);
});

test("a sign-out the api didn't take says why and keeps the library", async ({ page, archive }) => {
  archive.fail("POST", /^\/api\/auth\/sign-out$/, 500, "internal", "Down.");
  await page.goto("/");
  const header = page.getByRole("banner");
  await header.getByRole("button", { name: "Sign out" }).click();
  await expect(header.getByRole("alert")).toHaveText("Something went wrong. Try again.");
  await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
  await expect(page.getByText(SIGNED_OUT_NOTE)).toHaveCount(0);
});
