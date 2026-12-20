// Ports come from the env so parallel runs never collide (scripts/ui.sh sets them).
function port(name: string, fallback: number): number {
  const value = process.env[name];
  const parsed = value ? Number(value) : fallback;
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > 65535) {
    throw new Error(`${name} must be a TCP port.`);
  }
  return parsed;
}

export const webPort = port("ARCHIVE_WEB_PORT", 4310);
export const apiPort = port("ARCHIVE_API_PORT", 4311);
export const storePort = port("ARCHIVE_STORE_PORT", 4312);
export const webUrl = `http://127.0.0.1:${webPort}`;
export const apiUrl = `http://127.0.0.1:${apiPort}`;
export const storeUrl = `http://127.0.0.1:${storePort}`;

// End-to-end extras, after the three servers (scripts/ui.sh checks they are free too).
/** In front of the store for the api only: counts the api's health checks. */
export const storeProxyPort = webPort + 3;
/** Stops and starts the store (ui-tests/e2e/storeControl.ts). */
export const storeControlPort = webPort + 4;
/** A second api and web, signed in as a member. */
export const memberApiPort = webPort + 5;
export const memberWebPort = webPort + 6;
/** A third api and web, with no local sign-in. */
export const signedOutApiPort = webPort + 7;
export const signedOutWebPort = webPort + 8;
export const storeProxyUrl = `http://127.0.0.1:${storeProxyPort}`;
export const storeControlUrl = `http://127.0.0.1:${storeControlPort}`;
/** The e2e store's total quota, so a quota-full refusal can be shown with a small file. */
export const E2E_QUOTA_BYTES = 16 * 1024 * 1024;

/** How e2e starts the api: its jar, or with ARCHIVE_E2E_NATIVE=1 its native image (./gradlew -Pnative :api:nativeCompile). */
export const API_COMMAND =
  process.env.ARCHIVE_E2E_NATIVE === "1"
    ? ["api/build/native/nativeCompile/archive-api"]
    : ["java", "-jar", "api/build/libs/archive-api.jar"];
