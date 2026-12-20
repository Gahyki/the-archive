import { execFileSync } from "node:child_process";
import { readFile } from "node:fs/promises";
import path from "node:path";
import { type BrowserContext, expect, type Locator, type Page, type Response, test as base } from "@playwright/test";
import { storeControlUrl, webUrl } from "../ports.ts";

export type PickedFile = { name: string; mimeType: string; buffer: Buffer };

/** A file from the store's test fixtures (store/src/test/resources/fixtures). */
export async function fixture(name: string, mimeType: string, as = name): Promise<PickedFile> {
  const file = new URL(`../../store/src/test/resources/fixtures/${name}`, import.meta.url);
  return { name: as, mimeType, buffer: await readFile(file) };
}

/**
 * What no answer and no page may ever hold: the store's data dir, whose name
 * scripts/ui.sh makes a random marker. Empty when the run has no data dir set.
 */
export function leakNeedles(): string[] {
  const dir = process.env.ARCHIVE_STORE_DATA_DIR?.trim();
  return dir ? [path.resolve(dir), path.basename(dir)] : [];
}

/** Fails when the text holds the store's data dir or its name. */
export function expectNoLeak(text: string, what: string): void {
  for (const needle of leakNeedles()) {
    expect(text.includes(needle), `${what} names the store's data dir`).toBe(false);
  }
}

async function responseText(response: Response): Promise<string> {
  const headers = Object.entries(await response.allHeaders())
    .map(([name, value]) => `${name}: ${value}`)
    .join("\n");
  const body = await response.body().catch(() => Buffer.alloc(0));
  return `${response.url()}\n${headers}\n${body.toString("latin1")}`;
}

/** Checks every answer any page of the context gets (api, store or web) for the store's data dir; await what it returns. */
export function watchAnswers(context: BrowserContext): () => Promise<void> {
  expect(leakNeedles().length, "ARCHIVE_STORE_DATA_DIR must name the e2e store's data dir").toBeGreaterThan(0);
  const answers: Promise<void>[] = [];
  context.on("response", (response) => {
    answers.push(responseText(response).then((text) => expectNoLeak(text, `${response.request().method()} ${response.url()}`)));
  });
  return async () => {
    await Promise.all(answers);
  };
}

/**
 * Every test fails on page errors and CSP refusals, like the mocked specs, and
 * on any answer its pages got or a page that names the store's data dir.
 */
export const test = base.extend<{ watched: Page }>({
  watched: async ({ page }, use) => {
    const answered = watchAnswers(page.context());
    const problems: string[] = [];
    page.on("pageerror", (error) => problems.push(`pageerror: ${error.message}`));
    page.on("console", (message) => {
      if (message.type() === "error" && /Content Security Policy/i.test(message.text())) {
        problems.push(`csp: ${message.text()}`);
      }
    });
    await use(page);
    if (!page.isClosed()) {
      expectNoLeak(await page.content(), "the page");
    }
    await answered();
    expect(problems).toEqual([]);
  },
});

export { expect };

export const fileList = (page: Page) => page.getByRole("list", { name: "Folders and files" });
export const fileRows = (page: Page) => fileList(page).getByRole("button");

/** A unique folder name, so specs running at once never share one. */
export function uniqueName(prefix: string): string {
  return `${prefix} ${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
}

/** Makes a public folder in Public with the New folder button and opens it. */
export async function newFolder(page: Page, name: string): Promise<void> {
  await page.goto("/");
  await page.getByRole("button", { name: "New folder" }).click();
  const dialog = page.getByRole("dialog", { name: "New folder in Public" });
  await dialog.getByLabel("Folder name").fill(name);
  await dialog.getByRole("button", { name: "Make folder" }).click();
  await expect(dialog).toHaveCount(0);
  await fileList(page).getByRole("link", { name: new RegExp(escapeRegExp(name)) }).click();
  await expect(page.getByRole("heading", { name, level: 2 })).toBeVisible();
}

export function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

/** Picks the files, one upload at a time, and waits until each says Uploaded. */
export async function upload(page: Page, files: PickedFile[]): Promise<void> {
  for (const file of files) {
    await page.locator('input[type="file"]').setInputFiles(file);
    await expect(uploadItem(page, file.name)).toHaveAttribute("data-upload-state", "done", { timeout: 30_000 });
  }
}

export function uploadItem(page: Page, name: string): Locator {
  return page
    .getByRole("region", { name: "Uploads" })
    .locator("li")
    .filter({ has: page.getByText(name, { exact: true }) });
}

export async function select(page: Page, name: string): Promise<Locator> {
  await fileList(page).getByRole("button", { name: new RegExp(`^\\S*\\s*${escapeRegExp(name)}`) }).click();
  const details = page.getByRole("complementary", { name });
  await expect(details).toBeVisible();
  return details;
}

export function detail(details: Locator, label: string): Locator {
  return details
    .locator("dl > div")
    .filter({ has: details.page().locator("dt", { hasText: new RegExp(`^${label}$`) }) })
    .locator("dd");
}

/** State-changing api calls need the web's Origin, like the app's own. */
export function apiHeaders(origin = webUrl): Record<string, string> {
  return { origin, "content-type": "application/json" };
}

export const storeControl = {
  async checks(): Promise<string[]> {
    const answer = await fetch(`${storeControlUrl}/health-checks`);
    return ((await answer.json()) as { times: string[] }).times;
  },
  async stop(): Promise<void> {
    expect((await fetch(`${storeControlUrl}/stop`, { method: "POST" })).status).toBe(204);
  },
  async start(): Promise<void> {
    expect((await fetch(`${storeControlUrl}/start`, { method: "POST" })).status).toBe(204);
  },
};

/**
 * Runs SQL in the run's Postgres container (scripts/ui.sh names it in
 * ARCHIVE_E2E_PG_CONTAINER); null when there is none, so the caller can skip.
 * Only for values the test makes itself.
 */
export function psql(sql: string): string | null {
  const container = process.env.ARCHIVE_E2E_PG_CONTAINER;
  if (!container) {
    return null;
  }
  return execFileSync("docker", ["exec", "-i", container, "psql", "-U", "postgres", "-v", "ON_ERROR_STOP=1", "-qAt"], {
    input: sql,
    encoding: "utf8",
  });
}
