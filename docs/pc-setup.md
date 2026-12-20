# The owner's machine, Vercel and Neon

How the Archive runs once it leaves loopback: the web and the api on Vercel
at archive.gahyki.com, Postgres on Neon, and later the store on the owner's
machine behind an outbound-only tunnel. Section 4 is the first step, with
sign-in from app.gahyki.com; the store (sections 1 to 3) comes after that
sign-in is verified.
Nothing here has been run there yet; "not verified" means nobody has tried
it.

This page says only what each piece needs. How the owner's machine meets
those needs (its disks, its system, its power settings, its tunnel and who
provides it) belongs in the owner's own notes, never in this repo, which is
public (`docs/architecture.md`, Never leak anything about the owner's
machine). Every machine detail here is a placeholder in angle brackets; fill
them in only in files that stay on that machine.

| Placeholder | What it is |
| --- | --- |
| `<ARCHIVE_STORE_DIR>` | the store's data dir on that machine |
| `<APP_DIR>` | where the store's jar and its env file live there |
| `<STORE_HOST>` | the store's public hostname, through the tunnel |

## The shape

```
browser ── https://archive.gahyki.com (static) and /api (JSON) ──> Vercel ──> Neon Postgres
   │                                                         │
   │                         health, complete, delete ───────┤
   │                                                         v
   └── bytes, with a grant ──> https://<STORE_HOST> ── tunnel ──> tunnel client (owner's machine)
                                                                         │ 127.0.0.1:4302
                                                                         v
                                                        store ──> <ARCHIVE_STORE_DIR>
```

The bytes skip Vercel because its functions take request bodies of about
4.5 MB at most, so uploads and playback go from the browser to the store
directly, with a short grant the api signed. The api still calls the store
through the tunnel for `/health`, `complete` and deletes, which are small
JSON calls.

## 1. The data dir

Any folder the store's account can write, on a disk with room for the quota.
Make it a store once:
`ARCHIVE_STORE_DATA_DIR=<ARCHIVE_STORE_DIR> java -jar archive-store.jar init`.
`init` refuses a folder that already holds files.

The store keeps everything under its data dir and refuses to run on a folder
without the `.archive-store` marker `init` writes, and it never creates an
absolute data dir itself. So a data dir on a disk that isn't there (an empty
folder, or no folder) is never filled by mistake: `/health` answers 503,
nothing is written, and the status shows the machine as off until the disk is
back (`store/README.md`).

The store relies on flush-then-rename being durable (`store/README.md`,
Layout); keep the data dir on a file system that keeps that promise.

Quota: set `ARCHIVE_STORE_QUOTA_BYTES` below the free bytes of the data dir's
empty disk (the default is 250 GiB), since the store also keeps 256 MiB of
the disk free.

## 2. The store as a service

Not verified there. The store jar was checked locally: it starts with only
the public key, refuses to start with the private key in its env, and answers
`/health` with `{"status":"ok"}` only.

1. Java 25 and the store jar: build it with
   `./gradlew --no-daemon :store:bootJar` (`store/build/libs/archive-store.jar`)
   and copy it to `<APP_DIR>`.
2. ffmpeg, optional, for playable copies of videos and for JPEG copies of
   HEIC photos; 8.1 or later, since an older one makes one tile of the tiled
   photos phones save, so those copies fail. On `PATH`, or `FFMPEG_PATH`. The
   store checks at start that it has the encoders and decoders it needs and
   says so in its log, an ffmpeg older than 8.1 included; without it those
   files show "No playable copy yet" and keep their originals.
3. The store's env, in a file only the store's account can read
   (`<APP_DIR>/store.env`):

   ```
   HOST=127.0.0.1
   ARCHIVE_STORE_PORT=4302
   ARCHIVE_STORE_DATA_DIR=<ARCHIVE_STORE_DIR>
   ARCHIVE_GRANT_PUBLIC_KEY=<the public half, on one line with \n>
   ARCHIVE_WEB_ORIGINS=https://archive.gahyki.com
   ARCHIVE_STORE_QUOTA_BYTES=<under the disk's free bytes; see above>
   # ARCHIVE_STORE_MAX_FILE_BYTES=5368709120
   ```

   Never `ARCHIVE_GRANT_PRIVATE_KEY`, `DATABASE_URL` or `ARCHIVE_DEV_ACCOUNT`.
   Keep `ARCHIVE_STORE_MAX_FILE_BYTES` the same as the api's
   `ARCHIVE_MAX_FILE_BYTES` (both 5 GiB by default): a file under the api's
   cap but over the store's is refused only once its upload has started. If
   the store says the key isn't a PEM public key, check that the service
   manager kept the `\n`s as written. Without the key the store still
   starts, says in its log that every grant is refused, and serves nothing.
4. Run `java -jar <APP_DIR>/archive-store.jar` as a service: under its own
   account, from `<APP_DIR>`, with that env file, started at boot, restarted
   when it fails, and only after the data dir's disk is there (if the disk
   comes later the store answers 503 until it does). Its log may name the
   data dir and ffmpeg's messages; it stays on that machine.

While the machine is off the store is away, and the status says
the machine is off, which is true.

## 3. The tunnel, outbound only

TODO: set up the tunnel.

Not verified. What the tunnel must do:

- Its client, on the owner's machine, connects out and forwards
  `https://<STORE_HOST>` to `http://127.0.0.1:4302`, and nothing else
  (any other hostname gets 404).
- Outbound only: nothing on the machine listens on a network interface (the
  store stays on 127.0.0.1), and no router port forward or firewall rule is
  needed. The tunnel's credentials are a secret: readable only by its own
  account, never in the repo.
- Request bodies of at least 8 MiB: the web sends uploads in 8 MiB chunks
  (the store takes up to 64 MiB).
- Slow answers: `complete` reads the whole file before it answers, and the
  api waits 30 s before it says the upload took too long and is kept. A
  tunnel that gives up on a slow answer sooner cuts that short. How long a
  5 GB video takes there is not measured.
- Range requests (video seeking) pass through, and nothing is cached: the
  store answers `Cache-Control: no-store`.
- With the machine off, the tunnel answers with its own error page. It has no
  `ApiError` body, so the api counts it as off, never as the store's refusal
  (tested with a fake store).

## 4. Vercel and Neon

The Archive runs on no host until people can sign in: TheWeb's OpenID
Connect provider at app.gahyki.com is live first, the sign-in settings go in
before the first deploy that can answer, and the domain is attached in the
same sitting, so the first time archive.gahyki.com answers, owner and
premium accounts can sign in. The database stays empty and there is no
store; the store and the grant key come only after sign-in is verified.

What the repo sets, in `vercel.json`:

- Two services. `web` is the Vite build, checked by
  `scripts/check-web-build.sh`, with the headers `web/csp.ts` gives when
  there is no store (`web/tests/vercelConfig.test.ts` keeps the two equal).
  `api` is `api/Dockerfile` on Vercel's Container runtime.
- `/api` and `/api/...` go to the api; everything else goes to the web. A
  path the web doesn't have is a 404: there is no fallback page.
- Only `main` deploys, so no preview is ever built.

Not verified on Vercel: services and the Container runtime (both Beta), the
`git.deploymentEnabled` pattern, `check-web-build.sh` inside Vercel's build,
the native build on Hobby's build machine (2 vCPU, 8 GB, 45 minutes),
checked TLS to Neon from the native image, and Flyway on Neon's pooled URL.
UNVERIFIED for sign-in: the native image's HTTPS to app.gahyki.com, and how
long a call takes when TheWeb's container or database has to start first,
which a role's read must fit in 10 s, and start and callback in 5 s a call.
Checked locally: the image reaches a Postgres with TLS whose certificate
it trusts and whose name matches, and stops at start when the certificate's
name is wrong or its CA unknown.

### Steps

1. TheWeb first, in its checkout and its Vercel project (TheWeb's
   `docs/owner-sign-in.md` has the details):
   - Its provider is on: `OIDC_SIGNING_KEY` (from `npm run oidc:key` in its
     checkout) and `OIDC_CLIENTS` are set, Production only, sensitive.
   - The Archive's client: `npm run oidc:client archive
     https://archive.gahyki.com/api/auth/callback` prints a new client secret
     once, and the `OIDC_CLIENTS` entry with its hash. The entry goes in
     TheWeb's `OIDC_CLIENTS`; the secret goes only in the Archive's
     `ARCHIVE_OIDC_CLIENT_SECRET` (step 5), so keep it until then and nowhere
     else. Redeploy TheWeb.
   - `curl -s https://app.gahyki.com/api/oauth2/.well-known/openid-configuration`
     gives a JSON document whose `issuer` is
     `https://app.gahyki.com/api/oauth2`.
2. Merge the PR to `main`.
3. In Vercel: Add New, Project, import `Gahyki/TheArchive`.
   - Hobby works: the repo belongs to a user, not an organization.
   - Keep the repo root as Root Directory, and override no build setting;
     `vercel.json` sets them.
   - Importing starts a production build of `main` at once. Its api can't
     answer yet (no `HOST`, `PORT`, database or sign-in settings). That is
     expected, and no domain is attached yet.
4. In Vercel's Marketplace: Neon, create a new database. First check that
   the Free plan allows one more Neon project (not verified).
   - Free plan, region AWS us-east-1, next to Vercel's default region
     (iad1).
   - The credential type that puts a password in the URL ("static"), not
     the OIDC token one.
   - No prefix on the setting names.
   - Neon Auth off, and preview branching off if it is offered.
   - Connect it to this project for Production only: untick Preview and
     Development.
5. Settings, Environment Variables: the table below, the sign-in settings
   included, and nothing from the "Never set" list.
6. Deployments: Redeploy the production deployment. Vercel applies changed
   settings only to new deployments.
7. Within the hour (Hobby keeps runtime logs for 1 hour), read the logs:
   - Build: both services built. Note native-image's time and peak memory,
     its `Finished generating 'archive-api' in ...` and `Peak RSS` lines
     (locally, on a large machine: 47 s and 5.85 GB; nothing is measured on
     Vercel). Its `target machine: compatibility` and `set via '-Xmx5g'`
     lines show the build flags took.
   - Runtime: first open the deployment's own URL with `/api/health` once,
     so a container starts and writes its log. Then: Flyway applied V1 and V2 (`Successfully applied 2
     migrations`), `OpenID Connect sign-in is on.`, `Tomcat started on port
     8080`, no SSL error, and no `Local sign-in` line. Flyway's `Unable to scan location:
     /db/migration` warnings (four lines) come from the native image and
     show locally too; the migrations are still found.
8. In the same sitting, Settings, Domains: add `archive.gahyki.com` for
   Production. gahyki.com's DNS isn't on Vercel, so add the record Vercel
   shows at the registrar, then wait for "Valid Configuration". Sign-in comes
   back to that name (`ARCHIVE_OIDC_REDIRECT_URL`, and TheWeb's redirect URI
   for the client), and the cookies are for it alone, so sign-in works from
   then on and not on the deployment's own URL.
9. The checks below (After deploy), a real sign-in among them.
10. A week later, read Usage: Fast Origin Transfer, Active CPU, Provisioned
    Memory and invocations. If the Archive and TheWeb share a Hobby account,
    going over a limit can pause both.

### Environment variables

| Environment | Name | Value, or where it comes from | Why |
| --- | --- | --- | --- |
| Production | `HOST` | `0.0.0.0` | The api listens on 127.0.0.1 unless `HOST` is set, and the image sets none, so without it Vercel can't reach the api. |
| Production | `PORT` | `8080` | The port Vercel sends the api's requests to (80 when unset). It must equal the image's `ARCHIVE_API_PORT=8080`; the api itself doesn't read `PORT`. |
| Production | `ARCHIVE_WEB_ORIGINS` | `https://archive.gahyki.com`, with no trailing slash | The one `Origin` the api takes on a POST, PUT, PATCH or DELETE. Unset, it is the loopback origins, so every write from the site gets 403 `origin_refused`. |
| Production | `DATABASE_URL` | The Neon integration sets it. Leave it as Neon gives it: the pooled `postgresql://` URL, with `sslmode=require` | The api's Postgres, and a secret. The api makes it `sslmode=verify-full`, checked against the JDK's trust store, and stops at start if the URL has no `sslmode` or a weaker one. A `jdbc:` URL is used as it is, with none of these checks, so keep Neon's `postgresql://` one. |
| Production | Neon's other names (`DATABASE_URL_UNPOOLED`, `PG...` and the like; which ones is not verified) | The Neon integration sets them | The api reads none of them. Leave them, in Production only: they hold the same password. |
| Production | `ARCHIVE_OIDC_ISSUER` | `https://app.gahyki.com/api/oauth2` | The sign-in provider. The api takes its discovery document, ID tokens and callbacks only with exactly this issuer. |
| Production | `ARCHIVE_OIDC_CLIENT_ID` | `archive` | The id in TheWeb's `OIDC_CLIENTS` (step 1). |
| Production | `ARCHIVE_OIDC_CLIENT_SECRET` | The secret TheWeb's `oidc:client` printed (step 1) | A secret: mark it sensitive. TheWeb keeps only its hash. |
| Production | `ARCHIVE_OIDC_REDIRECT_URL` | `https://archive.gahyki.com/api/auth/callback` | Where TheWeb sends the browser back: TheWeb's redirect URI for the client, exactly, on the origin in `ARCHIVE_WEB_ORIGINS`. Being https, it makes the cookies Secure and `__Host-`. |
| Production | `ARCHIVE_SESSION_SECRET` | `openssl rand -base64 32`, made on a trusted machine | A secret: mark it sensitive. It seals the sign-in cookies, and must differ from the client secret. A new one signs everyone out of the Archive. |
| Preview | none | | Only `main` deploys, so no preview is built, and a preview must never reach the production database. |
| Development | none | | Nothing runs there, and `vercel env pull` would only copy what is there into a local file. |

Vercel's own names (`VERCEL`, `VERCEL_*`, and `VITE_VERCEL_*` in the web
build) are fine: neither the api nor the web reads them.

Never set, in any environment:

- `ARCHIVE_DEV_ACCOUNT`: local sign-in, only for a browser on the machine
  where the api listens on loopback. With `ARCHIVE_OIDC_ISSUER` set it stops
  the api at start, and with `HOST=0.0.0.0` the api ignores it; it must
  never be how anyone gets in.
- `ARCHIVE_API_PORT`: the image sets 8080, the port `PORT` names. Change one
  alone and Vercel sends requests to a port nothing listens on.
- `ARCHIVE_WEB_PORT`, `ARCHIVE_STORE_PORT` and `ARCHIVE_STORE_INTERNAL_URL`:
  local defaults (the loopback origins, a store on the same machine). On
  Vercel, `ARCHIVE_WEB_ORIGINS` and, later, `ARCHIVE_STORE_URL` name the
  real ones, and the api reaches the store by the same URL as browsers.
- `ARCHIVE_GRANT_PUBLIC_KEY`, `ARCHIVE_STORE_DATA_DIR`,
  `ARCHIVE_STORE_QUOTA_BYTES`, `ARCHIVE_STORE_MAX_FILE_BYTES` and
  `FFMPEG_PATH`: the store's, and the store never runs on Vercel.
- Any `SERVER_*`, `SPRING_*` or `LOGGING_*`: Spring reads them.
  `SERVER_PORT` moves the api off 8080, `SPRING_*` can change what the app
  does, and `LOGGING_LEVEL_*` can turn back on the loggers that write what
  callers sent (`docs/architecture.md`, Security bar).
- `TRACE` and `DEBUG`: Spring's trace and debug modes, on for any value but
  `false`. TRACE puts the Spring and Tomcat loggers the pins don't cover at
  TRACE, and they write what callers send (folder names, tags, the
  account's email) to the log. The pins hold at DEBUG, but nothing on
  Vercel needs it.
- Any `VITE_*`: the web build puts a `VITE_` value the app reads into the
  public app. The app reads none (`web/tests/vercelConfig.test.ts`), so one
  would be unused at best.
- TheWeb's names (`TRUST_PROXY_HOPS`, `ALLOWED_HOSTS`, `APP_ORIGIN`,
  `BETTER_AUTH_*`, `OIDC_*`): the Archive reads none of them, so copied over
  they only mislead, and `OIDC_SIGNING_KEY` is TheWeb's private key.

Later, not now (the api starts without them):

- `ARCHIVE_STORE_URL=https://<STORE_HOST>`, once real sign-in is verified
  and the store runs behind its tunnel (sections 1 to 3). The web's CSP must
  then name the store's origin, and `vercel.json` can't, since the store's
  host never goes in the repo. So first the web's headers must take it from
  a Vercel setting at build or request time (not built).
- `ARCHIVE_GRANT_PRIVATE_KEY`, with `ARCHIVE_STORE_URL`: the private half, on
  Vercel and nowhere else, Production only, sensitive (Keys, below).
- `ARCHIVE_MAX_FILE_BYTES`, with the store, only if the cap isn't the 5 GiB
  default; then the same as the store's `ARCHIVE_STORE_MAX_FILE_BYTES`.

### After deploy

Anonymous checks, before any data goes in:

```
H=https://archive.gahyki.com
U=00000000-0000-0000-0000-000000000000
```

The api:

- Health: `curl -s $H/api/health` gives 200 and `{"status":"ok"}`. Use
  GET: a HEAD on health gets 401.
- Sign-in's start: `curl -s -o /dev/null -w '%{http_code} %{redirect_url}\n' $H/api/auth/sign-in`
  gives 302 and `https://app.gahyki.com/api/oauth2/authorize?response_type=code&client_id=archive&...`.
  A 503 means the api can't read TheWeb's discovery document; its log says
  why, in a fixed sentence.
- Sign-out: `curl -s -o /dev/null -w '%{http_code}\n' -X POST $H/api/auth/sign-out`
  gives 403 without an `Origin`, and 204 with `-H "Origin: $H"`.
- Every GET gets 401 `{"error":{"code":"unauthenticated",...}}`, with the
  api's own `content-security-policy: default-src 'none'; frame-ancestors
  'none'` and `cache-control: no-store`, which show the answer is the api's
  and not a Vercel 404:

  ```
  for p in /api /api/nope /api/status /api/me /api/folders /api/folders/$U/assets /api/assets/$U /api/people; do
    echo "== $p"; curl -s -D - "$H$p" | grep -i -E '^(HTTP|content-security-policy|cache-control)|"code"'
  done
  ```

- Every write, with `-H 'Content-Type: application/json' -d '{}'`, gets 403
  `origin_refused` without an `Origin`, and 401 `unauthenticated` with
  `-H "Origin: $H"`, so each line below ends `403 401`, in bash or zsh:

  ```
  printf '%s\n' "POST /api/folders" "PATCH /api/folders/$U" "DELETE /api/folders/$U" "PATCH /api/assets/$U" \
    "DELETE /api/assets/$U" "POST /api/assets/$U/view" "PUT /api/assets/$U/tags" "POST /api/uploads" \
    "POST /api/uploads/$U/grant" "POST /api/uploads/$U/complete" "DELETE /api/uploads/$U" |
  while read -r m p; do
    a=$(curl -s -o /dev/null -w '%{http_code}' -X "$m" -H 'Content-Type: application/json' -d '{}' "$H$p")
    b=$(curl -s -o /dev/null -w '%{http_code}' -X "$m" -H 'Content-Type: application/json' -d '{}' -H "Origin: $H" "$H$p")
    echo "$m $p: $a $b"
  done
  ```

- Any 200 but health means stop, and fix that before anything else.

The web:

- `curl -sI $H/` gives 200 and the 5 headers from `vercel.json`, plus
  Vercel's own. TheWeb's site gets `strict-transport-security:
  max-age=63072000` from Vercel itself on its static pages (read on
  2026-12-19), so `vercel.json` sets no HSTS.
- One `/assets/...` file that `index.html` names gives 200 with `immutable`.
- `/?folder=$U` gives 200 and the same `index.html`.
- `/nope` gives 404 (no fallback, by design).
- In a browser: "You're not signed in" and Sign in, with no CSP errors in
  the console.
- Whether `strict-transport-security` is on `/` and on `/api/health`. If `/`
  lacks it, add it to `web/csp.ts` and `vercel.json`.

Sign-in, in a browser:

- The owner: Sign in, then app.gahyki.com's sign-in (or straight through when
  already signed in there), and back on archive.gahyki.com with the library
  and the owner's email. The site's cookies: just
  `__Host-archive-session`, HttpOnly, Secure, SameSite Lax.
- A premium account, the same. A member gets "Archive is for premium
  accounts", and Sign out there.
- Sign out: the page says you may still be signed in at app.gahyki.com, and
  `/api/me` in that browser gives 401.
- Signed out at app.gahyki.com, a signed-in Archive tab is signed out
  within about 5 minutes (a request after that gets 401).
- When sign-ins keep ending at "Sign-in didn't work. Try again.", read the
  api's log: a WARN names what the provider or its ID token got wrong (a
  state that doesn't match, a code already used, or app.gahyki.com refusing
  the account leave no line). `The provider answered 401 (invalid_client) to
  the token request.` means `ARCHIVE_OIDC_CLIENT_SECRET` isn't the secret
  whose hash TheWeb's `OIDC_CLIENTS` holds for `archive`. `Sign-in failed:
  the provider sent back temporarily_unavailable.` means app.gahyki.com
  couldn't check the account (as when its database is down) or had too many
  sign-ins from one address in a few seconds (its own log doesn't show that).
- When Archive sessions keep ending at their 5-minute read while
  app.gahyki.com's go on, read the api's log: `A session ended because
  reading its role again failed:` names the call and what the provider
  answered (a session ended at app.gahyki.com leaves no line).

If the first start fails:

- A message naming an `ARCHIVE_OIDC_*` or `ARCHIVE_SESSION_SECRET` setting:
  fix that setting and redeploy. The message never holds the value.
- An SSL error: check `DbHints` first (the native image's hint for pgjdbc's
  `DefaultJavaSSLFactory`). Never weaken `sslmode` to get past it.
- Flyway can't take its lock on the pooled URL: run Flyway on the direct
  (unpooled) URL through its own data source (not built; the integration's
  name for that URL is not verified).
- Every new instance connects to Neon and runs Flyway before it answers,
  health included, so health fails while Neon is down.

## 5. Keys

- Make the pair on a trusted machine: `scripts/grant-keys.sh` prints both.
  The private half goes to Vercel's env only (Production, with the store;
  section 4, Later); the public half to the store's env. Don't run `scripts/grant-keys.sh --write` on the store's machine: it
  writes the private key into that copy's `.env`.
- To rotate: the new public key in the store's env and restart the store,
  then the new private key on Vercel. Grants in flight are refused once; the
  web asks for new ones (at most twice), and uploads resume.

## 6. Checks once the store runs

- On that machine: `curl -s http://127.0.0.1:4302/health` gives
  `{"status":"ok"}`, and its list of listening sockets shows 4302 on
  127.0.0.1 only.
- From another network:
  `curl -s https://<STORE_HOST>/health` gives the same, and
  `curl -si https://<STORE_HOST>/blobs/00000000000000000000000000000000`
  gives 401 `grant_refused`, with no `Server` header and nothing about the
  machine.
- Stop the store: the Archive's status says off within about a minute; start
  it, and it says on within about a minute.

## What the owner decides

- The store's hostname, and who provides the tunnel.
- Where the data dir lives, and how it is backed up.
- Whether the machine stays on.
- The quota and the per-file cap (the same cap on the api and the store).
- How the code gets to the machine, and how Java 25 and ffmpeg are installed.
- Whether it is fine that anyone can tell when the machine is on. The store's
  hostname is public: once it is set, the web's CSP names it on every page, the one before
  sign-in too, and every signed-in browser talks to the store directly. When
  the machine is on, the store answers any request, with or without a grant
  (`/health`, a 401 `grant_refused`, or a 404 for a path it doesn't have);
  when it is off, the tunnel's error page does. So the on and off times show to anyone who asks, whether or not
  `/health` needs a grant. Only something in front of the store that turns
  strangers away before the tunnel forwards them would hide that, and since
  browsers talk to the store directly it would ask every browser for a second
  sign-in. `/health` also answers 503 when the store runs without its data
  dir, where other routes still answer 401; a grant on `/health` would hide
  that one detail, at the cost of a contract change.
- Whether to put rate limits on the store's hostname at the tunnel.
