import type { Page } from "@playwright/test";
import { STATUS_MAX_AGE_SECONDS } from "../../web/src/contract/status.ts";
import { expect, expectNoLeak, storeControl, test, watchAnswers } from "./support.ts";

// Runs alone and last (playwright.config.ts): it stops the real store, as when the PC is turned off.

const TABS = 6;
/** The api checks once the entry is a minute old; a tab asks 2 s after that. Then a little slack. */
const NOTICE_MS = (STATUS_MAX_AGE_SECONDS + 30) * 1000;

const chip = (page: Page) => page.locator("[data-pc-state]");

test("the PC status follows the store off and back on, with one health check a minute for every tab", async ({ browser }) => {
  test.setTimeout(6 * 60_000);
  const context = await browser.newContext();
  const answered = watchAnswers(context);
  const tabs: Page[] = [];
  for (let index = 0; index < TABS; index += 1) {
    const tab = await context.newPage();
    await tab.goto("/");
    tabs.push(tab);
  }
  try {
    for (const tab of tabs) {
      await expect(chip(tab)).toHaveAttribute("data-pc-state", "on");
      await expect(chip(tab)).toContainText(/Your PC is on.*checked (just now|\d+ (s|min) ago)/);
    }
    const startedAt = Date.now();

    await storeControl.stop();
    for (const tab of tabs) {
      await expect(chip(tab)).toHaveAttribute("data-pc-state", "off", { timeout: NOTICE_MS });
      await expect(tab.getByRole("status").first()).toHaveText("Your PC is off");
    }

    await storeControl.start();
    for (const tab of tabs) {
      await expect(chip(tab)).toHaveAttribute("data-pc-state", "on", { timeout: NOTICE_MS });
    }
    const minutes = (Date.now() - startedAt) / 60_000;

    const checks = (await storeControl.checks()).map((time) => Date.parse(time));
    const during = checks.filter((time) => time >= startedAt);
    expect(during.length, `${during.length} checks in ${minutes.toFixed(1)} min for ${TABS} tabs`).toBeLessThanOrEqual(
      Math.ceil(minutes) + 1,
    );
    expect(during.length).toBeGreaterThanOrEqual(2);
    for (let index = 1; index < checks.length; index += 1) {
      const gap = (checks[index] ?? 0) - (checks[index - 1] ?? 0);
      expect(gap, "the api's checks are at least a minute apart").toBeGreaterThanOrEqual(STATUS_MAX_AGE_SECONDS * 1000 - 500);
    }
    for (const tab of tabs) {
      expectNoLeak(await tab.content(), "a tab");
    }
    await answered();
  } finally {
    await storeControl.start();
    await context.close();
  }
});
