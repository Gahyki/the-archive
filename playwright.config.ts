import { defineConfig, devices } from "@playwright/test";
import {
  API_COMMAND,
  apiPort,
  apiUrl,
  E2E_QUOTA_BYTES,
  storePort,
  storeProxyUrl,
  storeUrl,
  webPort,
  webUrl,
} from "./ui-tests/ports.ts";

// The UI tests (desktop, phone) run the built app against the mock api and store in
// ui-tests/mock, so they need no servers but the web's own. With ARCHIVE_E2E=1 Playwright
// also starts the real Kotlin store (through ui-tests/e2e/storeControl.ts) and api from their
// jars, for the e2e projects. scripts/ui.sh builds the jars and gives the run its Postgres,
// grant keys and store data dir; nothing here reads .env.
const e2e = process.env.ARCHIVE_E2E === "1";

const common = {
  HOST: "127.0.0.1",
  ARCHIVE_SKIP_DOTENV: "1",
  ARCHIVE_WEB_PORT: String(webPort),
  ARCHIVE_API_PORT: String(apiPort),
  ARCHIVE_STORE_PORT: String(storePort),
  ARCHIVE_STORE_URL: storeUrl,
  ARCHIVE_WEB_ORIGINS: `${webUrl},http://localhost:${webPort}`,
};
/** What only the api may hold: the store and the web get them blank, as on the PC (scripts/ui.sh gives Postgres's password to docker alone). */
const apiSecrets = {
  DATABASE_URL: "",
  ARCHIVE_GRANT_PRIVATE_KEY: "",
  ARCHIVE_DEV_ACCOUNT: "",
  ARCHIVE_OIDC_CLIENT_SECRET: "",
  ARCHIVE_SESSION_SECRET: "",
};

const webServer = {
  command: `npx vite build && npx vite preview --host 127.0.0.1 --port ${webPort} --strictPort`,
  url: webUrl,
  env: { ...common, ...apiSecrets },
  reuseExistingServer: false,
  timeout: 120_000,
};

const e2eServers = [
  {
    command: "npx tsx ui-tests/e2e/storeControl.ts",
    url: `${storeUrl}/health`,
    env: {
      ...common,
      ...apiSecrets,
      ARCHIVE_STORE_QUOTA_BYTES: String(E2E_QUOTA_BYTES),
      // ARCHIVE_STORE_DATA_DIR comes from scripts/ui.sh: a fresh dir whose name is the leak marker.
    },
    reuseExistingServer: false,
    timeout: 60_000,
  },
  {
    command: API_COMMAND.join(" "),
    url: `${apiUrl}/api/health`,
    env: {
      ...common,
      // The api reaches the store through the e2e relay, which counts its health checks.
      ARCHIVE_STORE_INTERNAL_URL: storeProxyUrl,
      ARCHIVE_DEV_ACCOUNT: "owner@example.com:owner",
      ARCHIVE_GRANT_PUBLIC_KEY: "",
      ARCHIVE_STORE_DATA_DIR: "",
    },
    reuseExistingServer: false,
    timeout: 90_000,
  },
];

const desktop = devices["Desktop Chrome"];
// On GitHub's runners the PDF spec runs in full Chromium (its new headless mode), whose PDF viewer the
// headless shell lacks; full Chromium doesn't start on every machine, so elsewhere it runs in the shell.
const fullChromium = process.env.GITHUB_ACTIONS === "true" ? { channel: "chromium" } : {};

export default defineConfig({
  testDir: "./ui-tests",
  testMatch: "**/*.spec.ts",
  fullyParallel: true,
  forbidOnly: Boolean(process.env.CI),
  reporter: "list",
  use: {
    baseURL: webUrl,
    trace: "retain-on-failure",
  },
  projects: [
    { name: "desktop", testIgnore: ["e2e/**", "e2e-theweb/**"], use: { ...desktop } },
    { name: "phone", testIgnore: ["e2e/**", "e2e-theweb/**"], use: { ...devices["Pixel 7"] } },
    // The real web, api, store and Postgres together, no mocks.
    { name: "e2e", testMatch: "e2e/**/*.spec.ts", testIgnore: ["e2e/status.spec.ts", "e2e/pdf.spec.ts"], use: { ...desktop } },
    { name: "e2e-pdf", testMatch: "e2e/pdf.spec.ts", use: { ...desktop, ...fullChromium } },
    // Stops the store, so it runs alone, after the rest of e2e.
    { name: "e2e-status", testMatch: "e2e/status.spec.ts", dependencies: ["e2e", "e2e-pdf"], use: { ...desktop } },
  ],
  // Never reuse: a server already on the port may be another run's.
  webServer: e2e ? [...e2eServers, webServer] : [webServer],
});
