// Where scripts/e2e-theweb.sh put everything; it starts every server before Playwright runs. No Playwright imports:
// the config reads this too.
import path from "node:path";

function named(name: string): string {
  const value = process.env[name];
  if (!value) {
    throw new Error(`${name} isn't set: run this through scripts/e2e-theweb.sh.`);
  }
  return value;
}

const base = Number(named("ARCHIVE_E2E_THEWEB_PORTBASE"));
if (!Number.isInteger(base) || base < 1024 || base > 65520) {
  throw new Error("ARCHIVE_E2E_THEWEB_PORTBASE must be a port between 1024 and 65520.");
}

/**
 * The ports, from the run's portbase. TheWeb's app-host fixture has its ports moved as its scripts/ui-kotlin.sh moves them
 * (3002 to +1, 3003 to +2, 4176 to +5); the Archive's web, api and store are +6, +7 and +8.
 */
export const PORTS = {
  theWebApi: base + 1,
  theWebFixture: base + 2,
  theWebPreview: base + 5,
  archiveWeb: base + 6,
  archiveApi: base + 7,
  archiveStore: base + 8,
};

/** TheWeb's app host, as BETTER_AUTH_URL names it: `vite preview` in front of its api. */
export const THEWEB_APP = `http://app.localhost:${PORTS.theWebPreview}`;
export const ISSUER = `${THEWEB_APP}/api/oauth2`;
/** TheWeb's api itself, which takes Host 127.0.0.1, for the register steps the fixture's own Registration sends there. */
export const THEWEB_API = `http://127.0.0.1:${PORTS.theWebApi}`;
/** The fixture's test-only paths, which make members and invites. */
export const THEWEB_FIXTURE = `http://127.0.0.1:${PORTS.theWebFixture}`;
export const ARCHIVE_WEB = `http://127.0.0.1:${PORTS.archiveWeb}`;
export const CALLBACK = `${ARCHIVE_WEB}/api/auth/callback`;

/** The fixture's owner, written once the owner exists. */
export const OWNER_FILE = named("ARCHIVE_E2E_THEWEB_OWNER");
/** The run's keys and secrets, one file each, deleted with the run. */
export const STATE_DIR = named("ARCHIVE_E2E_THEWEB_STATE");
export const LOGS_DIR = named("ARCHIVE_E2E_THEWEB_LOGS");
/** Each server's log, by the name scripts/e2e-theweb.sh writes it under. */
export const SERVER_LOGS = ["theweb-fixture", "theweb-preview", "archive-api", "archive-store", "archive-web"].map((name) =>
  path.join(LOGS_DIR, `${name}.log`),
);

/** ARCHIVE_E2E_SLOW=1: the cases that wait out the 5 minutes a role is taken as it was read. */
export const SLOW = process.env.ARCHIVE_E2E_SLOW === "1";
