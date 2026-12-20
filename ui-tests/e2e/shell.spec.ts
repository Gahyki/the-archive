import { storeUrl } from "../ports.ts";
import { expect, expectNoLeak, test } from "./support.ts";

// Real Kotlin api and store, no mocks (the e2e project, signed in as its owner): the shell of the app.
test("the landing page loads under the strict CSP, and the PC status shows", async ({ watched: page }) => {
  const statusCalls: number[] = [];
  page.on("response", (response) => {
    if (new URL(response.url()).pathname === "/api/status") {
      statusCalls.push(response.status());
    }
  });

  const response = await page.goto("/");
  const csp = response?.headers()["content-security-policy"] ?? "";
  expect(csp).toContain("default-src 'self'");
  expect(csp).toContain("script-src 'self'");
  expect(csp).toContain("object-src 'none'");
  expect(csp).toContain(`img-src 'self' data: ${storeUrl};`);
  expect(csp).toContain(`media-src 'self' ${storeUrl};`);
  expect(csp).toContain(`connect-src 'self' ${storeUrl}`);
  expect(csp).not.toContain("blob:");
  expect(response?.headers()["x-content-type-options"]).toBe("nosniff");

  await expect(page.getByRole("heading", { level: 1, name: "Archive" })).toBeVisible();
  await expect(page.getByRole("navigation", { name: "Folders" })).toBeVisible();
  await expect(page.getByRole("status")).toHaveText(/^(Your PC is (on|off)|PC status not checked yet)$/);
  expect(statusCalls).toEqual([200]);
});

test("the api answers through the app's /api proxy, and the store answers health", async ({ watched: page, request }) => {
  const api = await page.request.get("/api/health");
  expect(api.status()).toBe(200);
  expect(await api.json()).toEqual({ status: "ok" });
  expectNoLeak(`${JSON.stringify(api.headers())}\n${await api.text()}`, "the api's health");

  const store = await request.get(`${storeUrl}/health`);
  expect(store.status()).toBe(200);
  expect(store.headers()["content-security-policy"]).toContain("sandbox");
  expectNoLeak(`${JSON.stringify(store.headers())}\n${await store.text()}`, "the store's health");
});
