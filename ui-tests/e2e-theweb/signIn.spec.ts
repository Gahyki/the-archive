import { randomBytes } from "node:crypto";
import { type APIResponse, type Browser, type BrowserContext, expect, type Page, type Response, test } from "@playwright/test";
import { clientSecret, NeverLogged, openCookie, SESSION_COOKIE, STATE_COOKIE } from "./archive.ts";
import { ARCHIVE_WEB, CALLBACK, ISSUER, SERVER_LOGS, SLOW, THEWEB_APP } from "./sites.ts";
import {
  type Account,
  giveAddress,
  newMember,
  newPremium,
  readOwner,
  refreshAtTheWeb,
  setRole,
  signInAtTheWeb,
  signOutAtTheWeb,
} from "./theweb.ts";

test.describe.configure({ mode: "serial" });

const SIGNED_OUT_NOTE = "You signed out of Archive. You may still be signed in at app.gahyki.com.";
const FAILED = "Sign-in didn't work. Try again.";
const ME = `${ARCHIVE_WEB}/api/me`;

const never = new NeverLogged();
/** Set-Cookie values still being read from answers; the log check waits for them. */
const reading: Promise<void>[] = [];
/** Uncaught errors in any page at either site: each test fails on them, as the Archive's other specs do. */
const pageErrors: string[] = [];

test.afterEach(() => {
  expect(pageErrors.splice(0)).toEqual([]);
});

/** A page's origin and path, never its query (a code, a state). */
const pathOf = (url: string) => {
  const parsed = new URL(url);
  return `${parsed.origin}${parsed.pathname}`;
};

/** Rejects at the page's first uncaught error, so a wait raced with it ends at once, with that error. */
function crash(page: Page): Promise<never> {
  return new Promise((_, reject) => {
    page.once("pageerror", (error) => reject(new Error(`pageerror at ${pathOf(page.url())}: ${error.message}`)));
  });
}

const setCookies = async (answer: Response | APIResponse) =>
  (await answer.headersArray()).filter((header) => header.name.toLowerCase() === "set-cookie").map((header) => header.value);

/** What a sealed cookie holds that no log may: the cookie itself, and its refresh token or PKCE verifier. */
function noteCookie(header: string): void {
  const pair = header.split(";")[0] ?? "";
  const name = pair.slice(0, pair.indexOf("="));
  const value = pair.slice(pair.indexOf("=") + 1);
  never.add("a cookie", value);
  if (value && name === SESSION_COOKIE) {
    never.add("a refresh token", openCookie(value, "session", SESSION_COOKIE).rt as string);
  }
  if (value && name === STATE_COOKIE) {
    never.add("a PKCE verifier", openCookie(value, "state", STATE_COOKIE).verifier as string);
  }
}

/** Notes every state, nonce, code and cookie the context's pages see go by, and every page error. */
function watch(context: BrowserContext): void {
  context.on("weberror", (error) => {
    pageErrors.push(`pageerror at ${pathOf(error.page()?.url() ?? "about:blank")}: ${error.error().message}`);
  });
  context.on("request", (request) => {
    const url = new URL(request.url());
    if (url.href.startsWith(`${ISSUER}/authorize?`)) {
      never.add("a state", url.searchParams.get("state"));
      never.add("a nonce", url.searchParams.get("nonce"));
    }
    if (url.href.startsWith(`${CALLBACK}?`)) {
      never.add("a code", url.searchParams.get("code"));
    }
  });
  context.on("response", (answer) => {
    reading.push(
      setCookies(answer).then(
        (headers) => headers.forEach(noteCookie),
        () => undefined,
      ),
    );
  });
}

async function newSite(browser: Browser): Promise<{ context: BrowserContext; page: Page }> {
  const context = await browser.newContext({ baseURL: ARCHIVE_WEB });
  watch(context);
  await giveAddress(context);
  return { context, page: await context.newPage() };
}

async function archiveCookies(context: BrowserContext): Promise<string[]> {
  return (await context.cookies(ARCHIVE_WEB)).map((cookie) => cookie.name);
}

/** From the Archive's signed-out page through TheWeb's sign-in, back to the Archive. A page error at either site ends it at once. */
async function signIn(page: Page, account: Account): Promise<Response> {
  const crashed = crash(page);
  // A TOTP code may mean waiting for its step first.
  const callback = Promise.race([page.waitForResponse((answer) => answer.url().startsWith(`${CALLBACK}?`), { timeout: 120_000 }), crashed]);
  const steps = async () => {
    await page.getByRole("link", { name: "Sign in" }).click();
    // TheWeb's sign-in page, with the request it holds taken out of the address.
    await expect(page).toHaveURL(`${THEWEB_APP}/sign-in`);
    await signInAtTheWeb(page, account);
    // The code swapped, the ID token checked: a few calls to TheWeb.
    await expect(page).toHaveURL(`${ARCHIVE_WEB}/`, { timeout: 30_000 });
  };
  await Promise.race([steps(), crashed]);
  return callback;
}

async function signOutOfArchive(page: Page, where: "banner" | "main"): Promise<void> {
  const answer = page.waitForResponse((response) => response.url() === `${ARCHIVE_WEB}/api/auth/sign-out`);
  await page.getByRole(where).getByRole("button", { name: "Sign out" }).click();
  expect((await answer).status()).toBe(204);
  await expect(page.getByRole("main").getByText(SIGNED_OUT_NOTE)).toBeVisible();
}

async function me(page: Page): Promise<APIResponse> {
  return page.request.get(ME);
}

test.describe("a premium account", () => {
  let context: BrowserContext;
  let page: Page;

  test.beforeAll(async ({ browser }) => {
    ({ context, page } = await newSite(browser));
  });

  test.afterAll(async () => {
    await context.close();
  });

  test("signs in through TheWeb's sign-in and comes back signed in, with one session cookie and none of TheWeb's", async ({
    request,
  }) => {
    const account = await newPremium(request);
    await page.goto("/");
    await expect(page.getByRole("heading", { name: "You're not signed in" })).toBeVisible();
    const callback = await signIn(page, account);
    await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
    await expect(page.getByRole("banner").getByText(account.email, { exact: true })).toBeVisible();
    const answer = await me(page);
    expect(answer.status()).toBe(200);
    expect((await answer.json()).account).toMatchObject({ email: account.email, role: "premium" });

    expect(callback.status()).toBe(303);
    expect(callback.headers().location).toBe("/");
    expect(callback.headers()["cache-control"]).toBe("no-store");
    expect(callback.headers()["content-security-policy"]).toBe("default-src 'none'; frame-ancestors 'none'");
    const [cleared, session] = await setCookies(callback);
    expect(cleared).toBe(`${STATE_COOKIE}=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax`);
    expect(session).toMatch(new RegExp(`^${SESSION_COOKIE}=[A-Za-z0-9_-]+; Max-Age=86400; Path=/; HttpOnly; SameSite=Lax$`));

    const jar = await context.cookies(ARCHIVE_WEB);
    expect(jar.map((cookie) => cookie.name)).toEqual([SESSION_COOKIE]);
    const [cookie] = jar;
    expect(cookie).toMatchObject({ domain: "127.0.0.1", path: "/", httpOnly: true, secure: false, sameSite: "Lax" });
    const now = Date.now() / 1000;
    expect(cookie?.expires).toBeGreaterThan(now + 86_400 - 300);
    expect(cookie?.expires).toBeLessThanOrEqual(now + 86_400 + 60);
    const held = openCookie(cookie?.value ?? "", "session", SESSION_COOKIE);
    expect(Object.keys(held).sort()).toEqual(["email", "role", "roleReadAt", "rt", "signedInAt", "sub"]);
    expect(held).toMatchObject({ email: account.email, role: "premium" });
  });

  test("signs out of the Archive alone: its tokens are revoked at TheWeb, 401 from then on, and the page says app.gahyki.com may still be signed in", async () => {
    const [cookie] = await context.cookies(ARCHIVE_WEB);
    const refreshToken = openCookie(cookie?.value ?? "", "session", SESSION_COOKIE).rt as string;
    await signOutOfArchive(page, "banner");
    expect(await archiveCookies(context)).toEqual([]);
    expect((await me(page)).status()).toBe(401);
    // The api answers 204 whatever TheWeb said; TheWeb refusing the session's last refresh token shows the revoke happened.
    expect(await refreshAtTheWeb(refreshToken, clientSecret())).toEqual({ status: 400, error: "invalid_grant" });
  });

  test("signs in again straight through, since TheWeb's sign-in is still live", async () => {
    const shown: string[] = [];
    page.on("framenavigated", (frame) => {
      if (frame === page.mainFrame()) {
        shown.push(new URL(frame.url()).origin);
      }
    });
    await page.getByRole("link", { name: "Sign in" }).click();
    await expect(page).toHaveURL(`${ARCHIVE_WEB}/`, { timeout: 30_000 });
    await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
    expect(shown.filter((origin) => origin === THEWEB_APP)).toEqual([]);
    expect(((await (await me(page)).json()) as { account: { role: string } }).account.role).toBe("premium");
    await signOutOfArchive(page, "banner");
  });

  test("a callback whose state isn't the one it started with signs nobody in, and its state cookie is gone after one try", async () => {
    const started = await context.request.get(`${ARCHIVE_WEB}/api/auth/sign-in`, { maxRedirects: 0 });
    expect(started.status()).toBe(302);
    const [stateCookie = ""] = await setCookies(started);
    expect(stateCookie).toMatch(new RegExp(`^${STATE_COOKIE}=[A-Za-z0-9_-]+; Max-Age=600; Path=/; HttpOnly; SameSite=Lax$`));
    noteCookie(stateCookie);
    const authorize = new URL(started.headers().location ?? "");
    expect(`${authorize.origin}${authorize.pathname}`).toBe(`${ISSUER}/authorize`);
    expect(Object.fromEntries(authorize.searchParams)).toMatchObject({
      response_type: "code",
      client_id: "archive",
      redirect_uri: CALLBACK,
      scope: "openid email",
      code_challenge_method: "S256",
    });
    never.add("a state", authorize.searchParams.get("state"));
    never.add("a nonce", authorize.searchParams.get("nonce"));

    // TheWeb's sign-in is still live, so it answers with a code at once.
    const authorized = await context.request.get(authorize.href, { maxRedirects: 0 });
    expect(authorized.status()).toBe(302);
    const back = new URL(authorized.headers().location ?? "");
    expect(`${back.origin}${back.pathname}`).toBe(CALLBACK);
    expect(back.searchParams.get("state")).toBe(authorize.searchParams.get("state"));
    expect(back.searchParams.get("iss")).toBe(ISSUER);
    never.add("a code", back.searchParams.get("code"));

    const forged = new URL(back);
    forged.searchParams.set("state", randomBytes(32).toString("base64url"));
    await page.goto(forged.href);
    await expect(page.getByRole("alert")).toHaveText(FAILED);
    await expect(page).toHaveURL(`${ARCHIVE_WEB}/`);
    expect((await me(page)).status()).toBe(401);

    await page.goto(back.href);
    await expect(page.getByRole("alert")).toHaveText(FAILED);
    expect((await me(page)).status()).toBe(401);
    expect(await archiveCookies(context)).toEqual([]);
  });
});

test("the owner signs in as the owner", async ({ browser }) => {
  const { context, page } = await newSite(browser);
  try {
    await page.goto("/");
    await signIn(page, readOwner());
    await expect(page.getByRole("heading", { level: 2, name: "Public" })).toBeVisible();
    expect(((await (await me(page)).json()) as { account: { role: string } }).account.role).toBe("owner");
  } finally {
    await context.close();
  }
});

test("a member gets a session, then the refused screen and its Sign out", async ({ browser }) => {
  const { context, page } = await newSite(browser);
  try {
    await page.goto("/");
    await signIn(page, await newMember());
    await expect(page.getByRole("heading", { name: "Archive is for premium accounts" })).toBeVisible();
    expect(await archiveCookies(context)).toEqual([SESSION_COOKIE]);
    const answer = await me(page);
    expect(answer.status()).toBe(403);
    expect((await answer.json()).error.code).toBe("forbidden");
    await signOutOfArchive(page, "main");
    expect((await me(page)).status()).toBe(401);
  } finally {
    await context.close();
  }
});

test("once a role is 5 minutes old it is read again: a live sign-in goes on with a new cookie, one signed out at TheWeb ends, and so does one made a member", async ({
  browser,
  request,
}) => {
  test.skip(!SLOW, "ARCHIVE_E2E_SLOW=1 runs it: it waits more than 5 minutes");
  test.setTimeout(10 * 60_000);
  const kept = await newSite(browser);
  const ended = await newSite(browser);
  const demoted = await newSite(browser);
  const held = async (context: BrowserContext) => {
    const [cookie] = await context.cookies(ARCHIVE_WEB);
    return openCookie(cookie?.value ?? "", "session", SESSION_COOKIE);
  };
  try {
    const accounts: Account[] = [];
    let readAt = 0;
    for (const { context, page } of [kept, ended, demoted]) {
      const account = await newPremium(request);
      accounts.push(account);
      await page.goto("/");
      await signIn(page, account);
      readAt = Math.max(readAt, Number((await held(context)).roleReadAt));
    }
    const before = await held(kept.context);
    await signOutAtTheWeb(ended.page);
    await setRole(accounts[2]?.email ?? "", "member");
    // Within the 5 minutes the role read at sign-in still counts.
    expect((await me(ended.page)).status()).toBe(200);
    expect((await me(demoted.page)).status()).toBe(200);
    await ended.page.waitForTimeout(Math.max(0, (readAt + 5 * 60 + 10) * 1000 - Date.now()));

    expect((await me(kept.page)).status()).toBe(200);
    const after = await held(kept.context);
    never.add("a refresh token", after.rt as string);
    expect(after.rt).not.toBe(before.rt);
    expect(Number(after.roleReadAt)).toBeGreaterThan(Number(before.roleReadAt));
    expect(after).toMatchObject({ sub: before.sub, email: before.email, role: "premium", signedInAt: before.signedInAt });

    expect((await me(ended.page)).status()).toBe(401);
    expect(await archiveCookies(ended.context)).toEqual([]);
    await ended.page.reload();
    await expect(ended.page.getByRole("heading", { name: "You're not signed in" })).toBeVisible();

    // TheWeb still refreshes a member's tokens; the Archive ends the session once userinfo says member.
    expect((await me(demoted.page)).status()).toBe(401);
    expect(await archiveCookies(demoted.context)).toEqual([]);
  } finally {
    await kept.context.close();
    await ended.context.close();
    await demoted.context.close();
  }
});

test("neither server's log holds a secret, a code, a state, a nonce, a verifier, a token or a cookie", async () => {
  await Promise.all(reading);
  const kinds = new Set(never.values.map((entry) => entry.kind));
  for (const kind of ["a code", "a state", "a nonce", "a PKCE verifier", "a refresh token", "a cookie", "client-secret", "session-secret"]) {
    expect(kinds.has(kind), kind).toBe(true);
  }
  expect(never.foundIn(SERVER_LOGS)).toEqual([]);
});
