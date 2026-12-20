import { defineConfig, devices } from "@playwright/test";
import { ARCHIVE_WEB } from "./sites.ts";

// TheWeb as the OpenID Connect provider and the Archive as its client, both for real (scripts/e2e-theweb.sh, which
// starts every server first, so there is no webServer here). One worker, in order: the specs share accounts, TOTP
// steps and TheWeb's sign-in.
export default defineConfig({
  testDir: ".",
  testMatch: "*.spec.ts",
  workers: 1,
  fullyParallel: false,
  forbidOnly: Boolean(process.env.CI),
  reporter: "list",
  timeout: 180_000,
  outputDir: "../../test-results/e2e-theweb",
  use: { ...devices["Desktop Chrome"], baseURL: ARCHIVE_WEB, trace: "retain-on-failure" },
});
