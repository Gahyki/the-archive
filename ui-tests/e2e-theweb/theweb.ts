// TheWeb's side of the run: its accounts, their TOTP codes and its sign-in form, as its own app-host specs use them
// (TheWeb's ui-tests/app-host/appHost.ts and accounts.ts).
import { createHmac, randomBytes } from "node:crypto";
import { readFileSync } from "node:fs";
import { type APIRequestContext, type BrowserContext, expect, type Page } from "@playwright/test";
import { OWNER_FILE, THEWEB_API, THEWEB_APP, THEWEB_FIXTURE } from "./sites.ts";

export type Account = { email: string; password: string; totpURI: string };

const STEP_MS = 30_000;

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

function keyOf(totpURI: string): string {
  return (new URL(totpURI).searchParams.get("secret") ?? "").replace(/[=\s]+/g, "").toUpperCase();
}

/** RFC 6238, as an authenticator app computes it. */
export function totpCode(totpURI: string, step: number): string {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let bits = "";
  for (const char of keyOf(totpURI)) {
    bits += alphabet.indexOf(char).toString(2).padStart(5, "0");
  }
  const key = Buffer.from((bits.match(/.{8}/g) ?? []).map((byte) => Number.parseInt(byte, 2)));
  const counter = Buffer.alloc(8);
  counter.writeBigUInt64BE(BigInt(step));
  const digest = createHmac("sha1", key).update(counter).digest();
  const offset = (digest.at(-1) ?? 0) & 0xf;
  return ((digest.readUInt32BE(offset) & 0x7fffffff) % 1_000_000).toString().padStart(6, "0");
}

/** Each key's last step sent. The specs run one at a time, in one worker. */
const lastStep = new Map<string, number>();

/**
 * A code TheWeb still takes for this account, which counts as used from then on: it takes the steps around its own
 * (T-1 to T+1) after the last one it took. The current step, else the one after the last sent, waiting for it.
 */
export async function nextCode(totpURI: string): Promise<string> {
  const key = keyOf(totpURI);
  for (;;) {
    const now = Date.now();
    const current = Math.floor(now / STEP_MS);
    const last = lastStep.get(key);
    const step = last === undefined || last < current ? current : last + 1;
    const wait = (step - 1) * STEP_MS - now;
    if (wait <= 0) {
      lastStep.set(key, step);
      return totpCode(totpURI, step);
    }
    await sleep(wait + 100);
  }
}

let addresses = 0;

/** A client address of its own: TheWeb's per-IP limits read X-Forwarded-For (the fixture trusts one hop). */
export function newAddress(): string {
  addresses += 1;
  return `10.${(addresses >> 8) & 255}.${addresses & 255}.1`;
}

/** The browser's requests to TheWeb carry one address, and the Archive's get none. */
export async function giveAddress(context: BrowserContext): Promise<void> {
  const address = newAddress();
  await context.route(
    (url) => url.origin === THEWEB_APP,
    (route) => route.continue({ headers: { ...route.request().headers(), "x-forwarded-for": address } }),
  );
}

export const readOwner = (): Account => JSON.parse(readFileSync(OWNER_FILE, "utf8"));

async function make<Made>(path: string): Promise<Made> {
  const response = await fetch(`${THEWEB_FIXTURE}${path}`, { method: "POST" });
  if (!response.ok) {
    throw new Error(`${path} answered ${response.status}.`);
  }
  return response.json() as Promise<Made>;
}

/** A member, registered by the fixture with the code for the step before the current one. */
export const newMember = () => make<Account>("/test-only/member");

/** A premium account: the fixture's invite, registered here as the fixture registers its members. */
export async function newPremium(request: APIRequestContext): Promise<Account> {
  const invite = await make<{ email: string; token: string }>("/test-only/premium-invite");
  const password = randomBytes(18).toString("base64url");
  const headers = { Origin: THEWEB_APP, "X-Forwarded-For": newAddress() };
  const started = await request.post(`${THEWEB_API}/api/auth/register/start`, { headers, data: { token: invite.token } });
  expect(started.status(), "register/start").toBe(200);
  const { totpURI } = (await started.json()) as { totpURI: string };
  // Not in a step's last second, so the code meets the server in the step it was made for.
  if (STEP_MS - (Date.now() % STEP_MS) < 1_000) {
    await sleep(1_100);
  }
  const step = Math.floor(Date.now() / STEP_MS) - 1;
  const finished = await request.post(`${THEWEB_API}/api/auth/register/finish`, {
    headers,
    data: { token: invite.token, password, code: totpCode(totpURI, step) },
  });
  expect(finished.status(), "register/finish").toBe(200);
  lastStep.set(keyOf(totpURI), step);
  return { email: invite.email, password, totpURI };
}

/** Password, then a TOTP code, in the Sign in dialog on TheWeb's /sign-in. */
export async function signInAtTheWeb(page: Page, account: Account): Promise<void> {
  const form = page.getByRole("dialog", { name: "Sign in" });
  await form.getByLabel("Email").fill(account.email);
  await form.getByLabel("Password").fill(account.password);
  await form.getByRole("button", { name: "Sign in" }).click();
  await form.getByLabel("Code", { exact: true }).fill(await nextCode(account.totpURI));
  await form.getByRole("button", { name: "Verify" }).click();
}

/** As owner:role does, through the fixture: a member or premium account moved to the other role. */
export async function setRole(email: string, role: "member" | "premium"): Promise<void> {
  const response = await fetch(`${THEWEB_FIXTURE}/test-only/role`, { method: "POST", body: JSON.stringify({ email, role }) });
  expect(response.status, "/test-only/role").toBe(200);
}

/**
 * A refresh grant at TheWeb's token endpoint with the Archive's client id and secret, as the api sends it. Through
 * fetch, not Playwright's request, so a kept trace never holds the secret.
 */
export async function refreshAtTheWeb(refreshToken: string, clientSecret: string): Promise<{ status: number; error: unknown }> {
  const response = await fetch(`${THEWEB_API}/api/oauth2/token`, {
    method: "POST",
    headers: {
      Authorization: `Basic ${Buffer.from(`archive:${clientSecret}`).toString("base64")}`,
      "Content-Type": "application/x-www-form-urlencoded",
    },
    body: new URLSearchParams({ grant_type: "refresh_token", refresh_token: refreshToken }).toString(),
  });
  const body = (await response.json()) as { error?: unknown };
  return { status: response.status, error: body.error };
}

/** TheWeb's own sign-out, as its page sends it: its session ends, and the tokens it gave the Archive with it. */
export async function signOutAtTheWeb(page: Page): Promise<void> {
  const answer = await page.request.post(`${THEWEB_APP}/api/auth/sign-out`, { headers: { Origin: THEWEB_APP }, data: {} });
  expect(answer.status(), "TheWeb's sign-out").toBe(200);
}
