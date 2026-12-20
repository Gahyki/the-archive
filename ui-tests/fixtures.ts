import { test as base, expect } from "@playwright/test";
import { MockArchive } from "./mock/archive.ts";

type Fixtures = { archive: MockArchive };

/** Every test gets a fresh mock api and store, and fails on page errors or CSP refusals. */
export const test = base.extend<Fixtures>({
  archive: async ({ page }, use) => {
    const problems: string[] = [];
    page.on("pageerror", (error) => problems.push(`pageerror: ${error.message}`));
    page.on("console", (message) => {
      if (message.type() === "error" && /Content Security Policy/i.test(message.text())) {
        problems.push(`csp: ${message.text()}`);
      }
    });
    const archive = new MockArchive();
    await archive.install(page);
    await use(archive);
    expect(problems).toEqual([]);
  },
});

export { expect };
