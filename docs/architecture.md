# The Archive: architecture

The Archive is a premium file archive, like a small Google Drive, except the
files live on the owner's own machine. Folders, photos and videos from Apple
and Android phones, PDFs and audio; tags for when a thing was made and who is
in it; and a status that shows whether the owner's machine is on.

The web app and the api deploy to Vercel, at archive.gahyki.com
(`vercel.json`; [pc-setup.md](pc-setup.md), section 4), with sign-in from
app.gahyki.com (Accounts and access). File bytes never pass through Vercel:
browsers send and fetch them straight to and from the store on the owner's
machine, with short-lived grants the api signs. The store isn't there yet; it runs locally on loopback.

## Parts

| Part | Folder | Runs | Job |
| --- | --- | --- | --- |
| web | `web/`, `ui-tests/` | Vercel, static | React 19 + Vite + Tailwind single-page app (TypeScript). |
| api | `api/` | Vercel Container runtime, GraalVM native image | Kotlin, Spring Boot. Accounts, metadata (Postgres), grants, PC status. Never in the upload or playback path (Vercel caps bodies near 4.5 MB). |
| store | `store/` | The owner's machine, behind an outbound-only tunnel (later) | Kotlin, Spring Boot on a normal JVM. Holds blobs under ids it makes, checks every grant, makes playable copies. |
| grant | `grant/` | in the api and the store | The grant format both sides share. |
| openapi | `openapi/` | tests and the web's types | The two specs (the contract), shared test cases, the spec checker. |

```
browser ── /api/* (JSON only) ──> api ──> Postgres (folders, assets, tags, uploads)
   │                               │
   │                               └── small JSON: /health, complete, delete ──┐
   │                                                                           v
   └──── bytes, with a grant (Authorization: Bearer, or ?grant=) ────────>  store ──> data dir
```

- Metadata is in Postgres (Neon on Vercel; a throwaway `postgres:17-alpine`
  locally), so browsing, details and tagging work while the store is off.
  Viewing and uploading need the store.
- Blobs live only in the store, under ids it generates (32 lowercase hex).
  User names and paths are never used on disk.
- Per-file cap 5 GiB and total quota 250 GiB by default, both configurable.

## Never leak anything about the owner's machine

The repo is public. The owner: "we must never leak anything about my local
pc, including the path where we store things".

- Nothing in the repo, its commit messages or its test fixtures names a real
  path, drive letter, mount point, user name, host name, IP address, OS or disk
  detail, or a secret. That includes the build machine: no absolute paths,
  internal hosts or registries. Use relative paths and the JVM's temp-dir
  APIs (`Files.createTempDirectory`), `mktemp` in scripts.
- The store's data dir and every other machine-specific setting come only from
  env (its own gitignored `.env` on that machine). Docs write
  `<ARCHIVE_STORE_DIR>`.
- The store's answers never reveal its paths or the machine: `/health` is
  exactly `{"status":"ok"}`; errors are generic codes and fixed sentences
  (exception messages and ffmpeg output hold paths, so they go only to the
  store's own log); no `Server` or `X-Powered-By` headers; Tomcat's own error
  pages are replaced by the same JSON; ids, never paths, in every URL and body.
  A refusal for lack of room gives no figures (the quota, what is stored and
  what is free tell the size of a disk), and copies ffmpeg makes carry no
  version of ffmpeg or x264. The api never learns the store's paths, and
  passes a store sentence on to the browser only when it is plain words (no
  symbols, dotted names or dotted numbers), never for lack of room; otherwise
  it writes its own. The web shows only on/off and when.
- No committed keys: tests make their keys at run time.

### Leak guard

`scripts/check-no-leaks.sh [dir]` scans tracked files and files about to be
added (whatever their names; a link's own target text, which is what git
stores, never what it points at), file names, every commit's message, author and
committer (a commit made without the repo's name and email carries the
machine's own), every tag's name, tagger and message, and every older version
of every file a commit reachable from HEAD holds (a push publishes them all,
so a fix in HEAD doesn't hide an earlier leak), all with the same rules, and
fails on: home, temp, mount and system data paths (`/opt`, `/data`,
`/var/lib`, `/run/media`, `~/` and `~\`, and the same reached through `../`;
on Windows also `\Users\`, `\ProgramData\` and `\Windows\Temp\` without a
drive letter); drive letters and drive paths (Windows, Git Bash and Cygwin
spellings), network shares, disk devices (`/dev/sdX`, NVMe names, and the
Windows `\\.\` and `\\?\` device, drive and volume paths and `\Device\` names)
and disk ids (`UUID=`, Windows volume GUIDs, volume serial numbers and disk
ids); IP addresses other than loopback, `0.0.0.0` and the documentation ranges
(each address on its own, IPv4 and global IPv6; `::1` and `2001:db8::/32`
allowed) and MAC addresses; default machine names; internal hosts and
registries, and a lockfile or `.npmrc` naming any registry but the public npm
one; the running machine's own user, host and DNS domain names and the top
folders of its home, temp dir and clone (the main clone too, from a linked
worktree) where a path starts with them (read at run time, never written
down); disk, OS and virtual machine words; private keys, tokens and passwords
in URLs (placeholders like `<password>` or `$VAR`, and test values containing
`fake`, are allowed); and secret files (`.env`, `*.pem`, `*.key`). In binary
files it also fails on ffmpeg's, x264's and x265's version strings, which name
the build that made a fixture. In the files as they are now (not file names,
commits or older versions), an email address must use a reserved example name
(`example.com`, `.net`, `.org`, or a name under `.example`, `.test`,
`.invalid` or `.localhost`). It prints where and the rule, never the matched
text (a file whose name fails a rule is "a file whose name fails a rule" in
every finding). The guard's own files, which hold
its rules, are checked for the running machine's names only. Run it before
every push: verify runs it, and CI only after the push.

Names only one machine should know (its network's hosts and registries, the
owner's machine's name, its tunnel's host names and provider, its setup) are
never written into the repo, not even as patterns: put them in that clone's
`.git/leak-patterns` (or the file `ARCHIVE_LEAK_PATTERNS` names), one extended
regex per line, `#` for comments; a CR or blanks at a line's end are dropped.
The guard fails on a line that isn't a regex, and on a patterns file in the
work tree that isn't ignored, since a commit could take it: keep it outside
the clone, or in `.git`.

Binary files (photos, videos, audio, the Gradle wrapper) are scanned too, with
the rules long enough not to turn up by chance in compressed bytes, and each
must be pinned by sha256 in `scripts/binary-files.sha256` (`<sha256>  <path>`
lines). A fixture's metadata can carry names, paths, a device or a place, so
look at it (for example with `exiftool`) and strip it before you pin it; a pin
for a file that isn't there fails too. `scripts/check-no-leaks.test.sh` tests
the guard. verify and CI run both.

The built web app (`dist`) is checked too, since previews and deploys serve
it: `scripts/check-web-build.sh` fails when it holds this checkout's path (or
its main clone's), the home or temp dir or their top folders, all read at run
time, or any `/@fs/` URL, `file:` URL, Windows drive path, or home, temp or
mount path. Vite's dev server shows local paths by design, so it is for this
machine only. `scripts/check-web-build.test.sh` tests the check; verify and CI
run both, and `scripts/dev.sh --preview` runs the check before it serves a
build.

At run time, `store/src/test/.../LeakHttpTest` starts the store with a data
dir whose name carries a random marker and checks no answer, on any path, right
or wrong, carries it (or the machine's names, or server internals): a missing
blob, a bad or expired grant, a full quota and a full disk (with no figures), a
corrupt upload, a transcoder failure and a bad range among them.
`StoreHttpTest.assertNoLeak` is the check. `FfmpegTest` checks that no copy the
real ffmpeg makes, served ones included, carries ffmpeg's or x264's version.
The api's `UploadsHttpTest` checks that store sentences with a path, an
address, a host or class name, a version or room figures never reach the
browser.

## Security bar

- Every listener binds `127.0.0.1` unless `HOST` is set; a blank `HOST` still
  means loopback. `server.address` is ignored (`BindAddress` in each app).
- No secrets in the repo: `.env` is ignored; `.env.example` has placeholders.
- The web app has a strict CSP (`web/csp.ts`): scripts and styles from self;
  media, images and fetches also from the store's origin once there is a
  store (and images from `data:`, for the page's empty favicon); no frames,
  objects or workers. The deployed headers (`vercel.json`) have no store
  yet, so every source is `'self'` (`web/tests/vercelConfig.test.ts`).
- CSRF: every POST, PUT, PATCH and DELETE to the api needs exactly one
  `Origin` from `ARCHIVE_WEB_ORIGINS` (403 `origin_refused`). Spring Security's
  token CSRF is off because this replaces it. The api's two cookies are
  HttpOnly and SameSite=Lax (Accounts and access), and no GET changes anything
  but sign-in's own: the callback signs in only with the state its state cookie
  holds, so a link from another site can't sign anyone into another account.
- Every input is validated: strict JSON reading (unknown fields, duplicate
  keys, wrong types and text-for-numbers are refused), then the contract's
  rules (`archive.api.contract`). JSON bodies are at most 64 KiB.
- Store: a grant on every route but `/health`, ids checked before any file
  call so path traversal is impossible by construction, quotas checked before
  writing, uploads streamed to disk (chunked and resumable), never held whole.
- Generic error bodies everywhere (`ApiError`).
- Logs never hold what a caller sent: a token, a grant, an id, a path, a
  query, a header, a cookie, a form or a body. The store's start-up and
  background lines may name its blob and upload ids, so the owner can find a
  damaged folder; a line a request causes doesn't quote its ids, though the
  cause of a store fault, logged with it, may hold a path. An error the caller caused is
  a 400 `invalid_request` (or the route's documented status) with every
  header, never a 5xx, and is not logged. Nor is a client that goes away
  partway (a cancelled fetch, a closed tab, a chunk cut short or reset): there
  is no one to answer. Local sign-in's one refusal line names only its kind
  (another machine, a proxy's header, a `Host` that isn't loopback). Some of
  Tomcat's and Spring's loggers write that text whole, below some level; both
  apps set each of them to that level (`application.properties`), so DEBUG
  for all of `org.apache` or `org.springframework` doesn't bring it back.
  Those marked (api) are set in the api only: they see bodies, which only
  its routes read.

  | Logger | Pin | What it writes below the pin |
  | --- | --- | --- |
  | `org.apache.coyote.http11` | WARN | a header or request line Tomcat refuses (INFO, DEBUG) |
  | `org.apache.tomcat.util.http.parser.Cookie` | WARN | a cookie header Tomcat can't read (INFO, DEBUG) |
  | `org.apache.tomcat.util.http.Parameters` | INFO | a query or form part with no `=` (DEBUG) |
  | `org.springframework.web.servlet.PageNotFound` | ERROR | the method and path of a request no route serves (WARN) |
  | `org.springframework.web.servlet.DispatcherServlet` | INFO | each request's method, path and query, and why one failed (DEBUG) |
  | `org.springframework.web.servlet.handler.DisconnectedClient` | INFO | an error whose deepest message holds "broken pipe" or "connection reset by peer", which Spring takes for a client that went away, whole (DEBUG; its stack trace at TRACE): a refused header value, a query or form name, a JSON name or value and a `Content-Type` or `Accept` can say that |
  | `org.springframework.web.servlet.mvc.method.annotation.ExceptionHandlerExceptionResolver` | INFO | `Accept`, and each error's message (DEBUG) |
  | `org.springframework.web.servlet.mvc.method.annotation.RequestResponseBodyMethodProcessor` and `HttpEntityMethodProcessor` | INFO | each body read and written (DEBUG) |
  | `org.springframework.web.method.HandlerMethod` (api) | INFO | why a body couldn't be read, with the parser's message (DEBUG) |
  | `org.springframework.web.cors.DefaultCorsProcessor` | INFO | a refused origin, method or header; and in the api, which has no CORS, it parses a preflight's `Origin`, so a bad one (not a URL, or for this host with a port past 2147483647 or `{x}`) is a 500 (DEBUG) |
  | `org.springframework.security.web.FilterChainProxy` | INFO | each request's method, path and query (DEBUG) |
  | `org.springframework.security.web.firewall.HttpStatusRequestRejectedHandler` | INFO | what the firewall refused, the value too (DEBUG) |
  | `org.springframework.security.web.session.SessionManagementFilter` | INFO | a session id from a cookie or the path (DEBUG) |
  | `org.springframework.boot.webmvc.autoconfigure.WelcomePageHandlerMapping` | ERROR | that it couldn't read an `Accept` (WARN), and the value (DEBUG) |

  What each writes was read in the sources of Tomcat 11.0.30, Spring
  Framework 7.1.1, Spring Security 7.2.1 and Spring Boot 4.2.1; read them
  again when one of them changes. pgjdbc logs query values only at TRACE,
  but a Postgres error's message can quote a row, so the api turns that off
  (`logServerErrorDetail=false`) for the errors it logs. Flyway's
  `FlywayExecutor` is at WARN in the api: at INFO every start logs the
  database's URL, with its host and name. The api's
  `AppHttpTest` and the store's `AppHttpTest` and `BlobsHttpTest` check
  Tomcat's pins and `PageNotFound` at INFO and at DEBUG. `OddRequestsHttpTest`
  in each app sends a broad corpus of malformed and odd requests
  (`archive.openapi.OddRequests`) to every route and to paths nothing serves,
  at the shipping levels and with `org.apache` and `org.springframework` at
  DEBUG: every answer is a documented status with every header (but
  Tomcat's own 200 to `OPTIONS *` and HTTP/0.9's body alone, which must have
  none), never a 5xx, no answer header holds what was sent, and the log holds
  none of it (nor an id or a grant) and no WARN or ERROR (but the store's
  rate-limited grant refusals, which name no id). Each status the corpus
  allows a route on its own path and method must be in its operation in the
  spec, or in the spec's info text for every route (414, and the api's 413
  for a body over 64 KiB). The corpus puts "broken
  pipe" and "connection reset by peer" where errors' messages quote the
  caller (header values, the path, query and form names and values, `Host`,
  JSON names and values, `Content-Type` and `Accept`), sends `Accept` and
  `Content-Type` values that are valid media types holding the marker, an
  `Accept` that matches more than 50 answer types, `Origin`s for this host
  whose port Spring can't read, `OPTIONS *` plain and refused, bad escapes in
  path parameters, a value for every header that fills the request to just
  under Tomcat's limit (for `Accept`, one long parameter and a long subtype
  too), preflights that name one header over and over until the request is
  just under it, and cuts bodies short or resets them halfway. The api's
  `ResetAnswerHttpTest` resets a large answer partway, and the store's
  `UploadsHttpTest` cuts a chunk short, resets one and lets one go idle:
  nothing at WARN or ERROR. `DevSignInTest` and `RefusalLogSignInHttpTest`
  check local sign-in's refusal line holds nothing the request sent.
- Both apps ignore `Accept`: a JSON answer is `application/json` whatever it
  says. The api turns Spring's content negotiation off (`WebConfig`); the
  store writes its JSON straight out (`Json`). Spring would put the caller's
  own `Accept` type in `Content-Type`, parameters and all, so a long one made
  the answer's headers outgrow Tomcat's 8 KiB, after the route ran: a bare
  500 with none of the headers, and an ERROR. No answer header repeats the
  caller's text (the corpus looks for its marker in every answer's headers).
- A path with `;` is a 400 `invalid_request` before any filter
  (`PathParamCheck` in each app), not logged. Spring Security's first filter
  runs before its firewall and decodes path parameters, and Tomcat doesn't
  check the escapes in them: a bad one (`/x;g=%zz<grant>`) would be a 500
  and an ERROR quoting the rest of the path. The firewall refuses `;` anyway.
- Nothing reads a request body before the filter chain: Spring's form filter
  and multipart parsing are off in both apps, and Tomcat parses at most 64 KiB
  of form data. Neither app has a built-in user (`UserDetailsService`).
- Gradle checks every dependency's PGP signature against pinned keys and its
  sha256 (`gradle/verification-metadata.xml`): both must match. verify and CI
  (its native job) also fail when any resolved artifact has no sha256 there,
  the native image's included (the check runs with `-Pnative`, on GraalVM). The wrapper's
  distribution and jar are pinned by sha256. CI actions and Docker images are
  pinned by commit or digest (Changing dependencies, below).

## Layout

`grant/` also has `src/keys` (the key script, `scripts/grant-keys.sh`, kept
out of both apps' jars) and `src/testFixtures` (keys, grants and a test clock
for both apps' tests: `testFixtures(project(":grant"))`).

The api and the store share only `grant/` and the specs. They run on
different machines and are updated apart (the store by hand on the owner's
machine), so each keeps its own copy of the few server pieces both need (the
JSON error valve, env parsing, the size format, the wire enums), each held to
its own spec. Shared cases keep the copies in step: `openapi/cases/*.json`
(`env.json` for the bind address, ports and origins), and `SpecRulesTest`
checks the shapes both specs have are the same.

### Changing dependencies

New dependencies go in `gradle/libs.versions.toml`, with versions from Maven
Central's metadata, and need fresh verification metadata. In an empty Gradle
home (`GRADLE_USER_HOME=$(mktemp -d)`), since a warm cache can skip files
(Gradle module metadata) a fresh machine fetches:

1. `./gradlew --no-daemon --write-verification-metadata pgp,sha256 --export-keys build`,
   then the same with `-Pnative :api:nativeCompile`: keys and signatures.
2. `./gradlew --no-daemon -Pnative --write-verification-metadata sha256 help`,
   on GraalVM: a sha256 for every artifact, the native image's too (step 1
   leaves them out where a key vouches).

Check the new entries name the right group and key. verify's pins step fails
on any artifact left without a sha256.

## Contracts

`openapi/api.yaml` and `openapi/store.yaml` (OpenAPI 3.1) are the one
contract: every route, request, answer, status and header. Api operations
say `x-auth` (`none`, `account` or `sign-in`), store operations `x-grant` (the grant
action) and `x-caller`. Response objects allow no extra fields, so a server
that sends one fails its tests. They match the TypeScript reference's HTTP
contract, except that paths use `{param}` templates.

- Kotlin DTOs: `archive.api.contract` (api) and `archive.store.contract`
  (store), plus `archive.api.storeclient.StoreBlobInfo` (the store's answer as
  the api reads it). Enum wire values (`@JsonValue`) are tested against the
  spec's enums.
- Rules both sides keep (partial dates and which dates are in the future,
  names, the listing order, which sniffed types fit a declared one, the access
  rules, how sizes read in messages) run from the same cases:
  `openapi/cases/*.json`, read by the api's and the store's `ContractTest`,
  `archive.api.testing.AccessCases` (for `ArchiveAccessTest`) and the web's
  `web/tests/contract/{cases,access}.test.ts`.
- The web's types are generated from the specs with openapi-typescript into
  `web/src/contract/{api,store}.gen.ts` (`npm run contract`;
  `npm run contract:check` fails when they're stale). The generator lives in
  `tools/contract-gen` with its own lockfile, because it needs TypeScript 5's
  compiler API and the web uses TypeScript 7. The web's zod validators and
  route tables are checked against the generated types at compile time
  (`web/src/contract/checks.ts`): each schema parses to exactly its generated
  type, and each route is a real path and method whose answer is the
  documented success body.

### Holding HTTP tests to the spec

`archive.openapi` (test dependency of both apps):

- `SpecClient(spec, baseUri)`: `get`, `post`, `put`, `patch`, `delete`,
  `head`, `send`. Each request must fit the spec (path and query parameters,
  documented headers, body); pass `check = RequestCheck.INVALID` for a test of
  a refusal, so the request must *not* fit. Each answer must be a documented
  status, with the documented content type, a body that fits the schema (or no
  body), and the required headers. `raw(...)` sends exactly what you give it,
  unchecked, for requests outside the spec on purpose.
- `OpenApiSpec.api` / `.store`: `checkSchema(name, json)`, `checkRequest`,
  `checkResponse`, `schemaEnum(name)`, `operation(id)`.
- `SpecCoverage.problems(spec, served)` for the coverage tests: every served
  route is in the spec, and every operation there is served.
- `OddRequests(marker)`: the odd-request corpus (`forRoute`, `unknownPaths`,
  `asteriskCases`), `check` (each answer allowed, never 5xx, no header with
  the marker, an `ApiError` with every header, or, for Tomcat's own bare
  answers, none of them), `undocumented` (each route's allowed statuses are
  in its operation), and `leaks` and `warnings` for the captured log.
- `AccountRoutesHttpTest` sends every api operation signed out and as a
  member, so `x-auth` is checked route by route.

## The api

Spring Boot 4 with Spring MVC on virtual threads, plain blocking code,
constructor injection, Spring Security with one explicit filter chain
(`archive.api.http.SecurityConfig`). In order:

1. `HeaderCheck`: reads every header name and value but `Cookie`'s, so one
   the firewall refuses is 400 `invalid_request` before any route runs
   (below).
2. `NoStore`: `Cache-Control: no-store` on every answer (a route may set its
   own: status does).
3. `BodyLimit`: bodies over 64 KiB are 413 `payload_too_large`, by
   `Content-Length` up front, or once the stream or the reader runs over.
4. `OriginCheck`: POST, PUT, PATCH, DELETE need one allowed `Origin`.
5. `AccountFilter`: asks the `AccountResolver` who is calling.
6. Rules: `GET /api/health` and `SignInRoutes.PUBLIC_PATHS` are public;
   every other `/api/**` route needs an account `AccessPolicy.admits` (401
   `unauthenticated` without one, 403 `forbidden` for members).

Headers on every answer: `Content-Security-Policy: default-src 'none';
frame-ancestors 'none'`, `X-Content-Type-Options: nosniff`,
`Referrer-Policy: no-referrer`, `X-Frame-Options: DENY`,
`Cross-Origin-Resource-Policy: same-origin`. Refusals that never reach Spring
Security's filters (Tomcat's own, written by `JsonErrorValve`, and its
firewall's, written by `ErrorWriter`) carry them too (`AnswerHeaders`;
`AppHttpTest` sends each kind). Tomcat's own refusals are 4xx: its 501
(CONNECT, an unknown `Transfer-Encoding`), 505 (an unknown HTTP version) and
417 (an `Expect` it doesn't know) become 400 `invalid_request`, and a request
line over its limit stays 414.
The firewall checks a header only when something reads it, so `HeaderCheck`
reads them all first, and a header the firewall refuses (a C1 control
character, such as NEL) is 400 `invalid_request` before any route runs, and
not logged. It leaves `Cookie` out: the api reads only its own two cookies, as
Tomcat parses them, and a browser sends the host's cookies as they are, so
one in UTF-8 (which Tomcat reads as ISO-8859-1, with C1 controls) would
refuse every request. The firewall also
checks parameter names, and Spring reads a POSTed form's parameters for any
`@RequestBody` route, inside the route: `ApiErrors` answers that refusal, and
a query or form Tomcat can't read (`InvalidParameterException`), with the
same 400 (413 for a form over the limit), not logged.
Two answers carry none of these headers: the answer to an HTTP/0.9 request,
which is the body alone, and Tomcat's own 200 to `OPTIONS *`, an `Allow`
header and no body, the one answer with a status line and none of them.
Browsers send neither. (Answer headers over Tomcat's 8 KiB would make a third,
a bare 500; since none repeats the caller's text, a caller can't make them
that large: Security bar.) Tomcat answers `OPTIONS *` before any valve or
filter; when it refuses one (a bad `Host`, header, `Content-Length`, `Expect`,
`Transfer-Encoding` or version) it would keep that refusal's status, 501 and
505 among them, with none of the headers, so `RefusedOptionsStar` sends such a
request on as a refused one for a path, which `JsonErrorValve` answers.
`OddRequests.asteriskCases` sends both, so a Tomcat that answers `OPTIONS *`
some other way fails the corpus.

For route code:

- Take the caller as a parameter: `fun list(account: Account)`.
- Throw `ApiException(status, code, message)` (or `ApiException.notFound()`,
  `.forbidden(...)`, `.conflict(...)`, `.invalid(...)`); the message is shown
  to people. Request DTOs' `validated()` throw `InvalidInput`, which becomes
  400 `invalid_request` with `field: message`. Anything else is logged and
  answered 500 `internal`, generically.
- Seams (beans): `AccountResolver` (OIDC when `ARCHIVE_OIDC_ISSUER` is set,
  else local sign-in when set up, else `RefuseEveryone`), `AccessPolicy`
  (`ArchiveAccess`), `GrantIssuer` (`GrantsNotSetUp`, 503 `not_implemented`,
  without a private key),
  `StoreClient` (health, complete, blob info, delete; the timeout covers the
  whole call, body included; answers over 64 KiB, redirects and answers that
  aren't the contract are errors, so a field the store adds to an answer
  ships in the api first; complete says the PC's answer couldn't be used).
- A database that doesn't answer (down, or no connection in time) is 503
  `database_unavailable`, with one line in the log.
- `Clock` is a bean; use it instead of `Instant.now()` so tests can move time.

Config (`ApiConfig`, all from env): `HOST`, `ARCHIVE_API_PORT` (4301),
`DATABASE_URL` (required, `postgres://...`, never logged; off loopback it
needs `sslmode=require`, `verify-ca` or `verify-full`, and the api then
connects with `sslmode=verify-full` against the JDK's trust store,
`DatabaseUrl`; a `postgres://` URL may not set `host`, `port`, `dbname` or
`service` as parameters, in any case or with a `PG` prefix, loopback
included, since pgjdbc would take them over the URL's own host; a `jdbc:`
URL is taken as it is),
`ARCHIVE_STORE_URL` (as browsers reach the store), `ARCHIVE_STORE_INTERNAL_URL`
(as the api does), `ARCHIVE_WEB_ORIGINS`, `ARCHIVE_MAX_FILE_BYTES`, and
sign-in's five (Accounts and access). Bad values stop start-up with a message
naming the variable, never its value.

Database: Flyway SQL migrations in `api/src/main/resources/db/migration`, run
at start-up, plain SQL through Spring's `JdbcClient` (no ORM). `V1__initial`
has folders (visibility and `owner_sub`, the seeded public root
`00000000-0000-4000-8000-000000000001` owned by `archive:system`, one public
root, one private root per owner, sibling names unique ignoring case), assets
(blob id pattern, the accepted types, kinds and derivative states, partial
captured dates, upload times to the millisecond, the listing order's index),
people (`name_key` unique), asset_people, uploads, and the work the api owes
the store (`blob_deletions`, `upload_reclaims`). `V2__shared_visibility` lets
a folder be `shared`; a shared-root rule and the share list come with the
shared-folders work. A migration a database has run is never edited: changes
are new migrations.

### Routes (openapi/api.yaml)

| Operation | Method and path | Auth |
| --- | --- | --- |
| health | GET /api/health | none |
| status | GET /api/status | account |
| me | GET /api/me | account |
| signIn | GET /api/auth/sign-in | sign-in |
| signInCallback | GET /api/auth/callback | sign-in |
| signOut | POST /api/auth/sign-out | sign-in |
| listFolders | GET /api/folders | account |
| createFolder | POST /api/folders | account |
| updateFolder | PATCH /api/folders/{folderId} | account |
| deleteFolder | DELETE /api/folders/{folderId}?recursive= | account |
| listAssets | GET /api/folders/{folderId}/assets?cursor=&limit= | account |
| getAsset | GET /api/assets/{assetId} | account |
| updateAsset | PATCH /api/assets/{assetId} | account |
| deleteAsset | DELETE /api/assets/{assetId} | account |
| viewAsset | POST /api/assets/{assetId}/view | account |
| setTags | PUT /api/assets/{assetId}/tags | account |
| listPeople | GET /api/people?q=&limit= | account |
| createUpload | POST /api/uploads | account |
| renewUpload | POST /api/uploads/{uploadId}/grant | account |
| completeUpload | POST /api/uploads/{uploadId}/complete | account |
| cancelUpload | DELETE /api/uploads/{uploadId} | account |

## The store

The same shape as the api: one filter chain (`archive.store.http`). Only the
routes in `openapi/store.yaml` get through (anything else is a generic 404
`no_route`, a code no operation answers, so the api never takes a wrong
`ARCHIVE_STORE_INTERNAL_URL` or an older store for a blob that is gone);
every answer has `Content-Security-Policy: default-src 'none';
frame-ancestors 'none'; sandbox`, `Cache-Control: no-store`, `nosniff`,
`Referrer-Policy: no-referrer`, `X-Frame-Options: DENY` and
`Cross-Origin-Resource-Policy: cross-origin`, Tomcat's and Spring Security's firewall's own refusals
included, with the api's two exceptions (HTTP/0.9 and `OPTIONS *`). A value
the firewall refuses once a route reads it (in `Authorization`, `Range`,
`If-Range` or a query parameter's name) is 400 `invalid_request` and never
logged, since it may hold a grant. Tomcat's own refusals are 4xx, as in the
api. CORS allows only `ARCHIVE_WEB_ORIGINS`, never with credentials, and
exposes `Upload-Offset`, `Upload-Length`, `Content-Length`, `Content-Range`
and `Accept-Ranges`. A request from another origin goes on without CORS
headers (the browser keeps the answer from that page, as the reference did);
a refused preflight, and an `Origin` Spring can't read, is 403
`origin_refused`. Spring's processor catches the error of an `Origin` that
isn't a URL, but not the one it throws for an `Origin` on the request's own
host whose port isn't an int (past 2147483647, or `{x}`), which was a 500 and
an ERROR on every path; `WebAppCors` reads it first. A preflight's answer
names each allowed header once, as the store spells it: Spring's names each
one as often as the preflight asks, so a preflight that asks for `Range` some
1,300 times would get an answer too large for Tomcat's 8 KiB of answer
headers: a bare 500 and an ERROR.
Form and multipart parsing are off.

Throw `StoreException(status, code, publicMessage, cause)`: the public message
is a fixed sentence; the cause goes to the log. Anything else is 500
`internal`, generically.

Config (`StoreConfig`, all from env): `HOST`, `ARCHIVE_STORE_PORT` (4302),
`ARCHIVE_STORE_DATA_DIR` (default `data/store` under the working dir; on the
owner's machine `<ARCHIVE_STORE_DIR>`, made a store once with
`java -jar archive-store.jar init`, which writes the `.archive-store` marker;
the store refuses a folder without it and makes a missing one only for the
default or a relative path), `ARCHIVE_STORE_MAX_FILE_BYTES` (5 GiB),
`ARCHIVE_STORE_QUOTA_BYTES` (250 GiB), `ARCHIVE_WEB_ORIGINS`, `FFMPEG_PATH`,
`ARCHIVE_GRANT_PUBLIC_KEY`. `StoreConfig.toString()` leaves the data dir out.

| Operation | Method and path | Grant | Grant in | Caller |
| --- | --- | --- | --- | --- |
| health | GET /health | none | | anyone |
| uploadStatus | HEAD /uploads/{uploadId} | upload | header | browser |
| uploadChunk | PATCH /uploads/{uploadId} | upload | header | browser |
| uploadAbort | DELETE /uploads/{uploadId} | upload | header | browser |
| uploadComplete | POST /uploads/{uploadId}/complete | complete | header | api |
| blobInfo | GET /blobs/{blobId} | view | header | browser |
| blobRendition | GET /blobs/{blobId}/{rendition} | view | header or `?grant=` | browser |
| blobDelete | DELETE /blobs/{blobId} | delete | header | api |

What the store does (the reference's behaviour; see the spec for each status):

- Uploads, chunked and resumable: `PATCH` carries `Upload-Offset` and
  `Content-Type: application/offset+octet-stream`, at most 64 MiB (the web
  sends 8 MiB, which fits common proxy limits). A wrong offset is 409
  with the real one in `Upload-Offset`. Bytes are streamed to disk. Before the
  first byte: over the per-file cap is 413; over the quota or the disk is 507.
  The first chunk is sniffed; anything not accepted is refused at once.
- `complete` checks the size, sniffs the whole file, checks the sniffed type
  fits the grant's declared one (`AcceptedMime.sniffedFitsDeclared`: the same
  kind, or in the MP4 family either kind, since MP4, MOV and M4A are one
  container whose tracks decide video or audio), files it under a new blob id,
  reads its date and starts derivatives in the background. Idempotent per
  upload id.
- Formats, decided by a small hand-written magic-byte sniffer, never the name
  or the client's type: PDF; JPEG, PNG, HEIC/HEIF, WebP; MOV and MP4 (H.264
  or HEVC); MP3 and M4A/AAC. Everything else (HTML, SVG, scripts, archives,
  executables) is refused. Dates come from the file (EXIF, QuickTime/MP4) as
  the day written in it. Details: `store/README.md`, Types.
- Copies with ffmpeg (`FFMPEG_PATH` or `PATH`; an argument list, never a shell
  string, an empty environment and a timeout): HEIC/HEIF to a JPEG `display`
  copy (needs ffmpeg 8.1 or later for the tiled photos phones save), video
  that isn't H.264 + AAC MP4 to H.264/AAC MP4 with faststart, posters. Each
  copy holds the room it is expected to take while it is made and may write
  no more than that (a picture is written whole first, so it can pass it); a
  playable copy that reaches it is made again holding twice as much. Without
  ffmpeg the original is kept
  and the state is `no-transcoder` ("no playable copy yet"). Tests that need
  real ffmpeg skip with a clear message (CI installs one); a fake transcoder
  covers the logic. Details: `store/README.md`, Copies.
- Serving: the real `Content-Type`, `Content-Disposition` from the grant's
  file name (encoded, never a path), `Accept-Ranges: bytes` with 206 and 416.
  PDFs open in the browser's own viewer on the store's origin.
- Path safety: ids are checked before any file call (`BlobIds`, 32
  lower-case hex; `UploadIds`, UUIDs); every path is built from the data dir
  and an id and checked to stay inside it.

### Keeping Postgres in step with the store

The store never calls the api, and there is no usable timer on Vercel, so the
api catches up whenever it is already talking to the store: the derivative
state on `view` and on a `complete` retry, and pending blob deletions (a row
in `blob_deletions` until the store confirms) a few at a time after any store
answer. `Asset.derivative` is therefore a hint; the viewer reads the live
state from the store's `BlobInfo`.

## Grants

The api signs short-lived grants; the store holds only the public key and
checks every request. One action, one id, a short expiry:

| act | Claims | TTL | Use |
| --- | --- | --- | --- |
| upload | uploadId, folderId, size, mime | 60 min | browser sends chunks; renewed for long uploads |
| complete | uploadId | 2 min | api finishes the upload |
| view | assetId, blobId, filename | 30 min | browser reads info and renditions |
| delete | blobId | 2 min | api deletes the blob |

Plus `iss` `archive-api`, `aud` `archive-store`, `sub` (the account), `jti`
(random), `iat`, `exp` (`archive.grant.Grants`, `GrantAction`, the claim
classes).

Format: a JWS in compact form with Ed25519 (`alg` `EdDSA`), signed and checked
with the JDK's own Ed25519 (`java.security.Signature`, JDK 15+), so there is no
JWT or crypto library. Nimbus JOSE+JWT, the usual JVM choice, needs Google
Tink for Ed25519 (its `Ed25519Signer` and `Ed25519Verifier` import
`com.google.crypto.tink.subtle`), which ES256 would avoid but the JDK avoids
too. Keys: `ARCHIVE_GRANT_PRIVATE_KEY` (PKCS#8 PEM, api only, never on the
owner's machine) and `ARCHIVE_GRANT_PUBLIC_KEY` (X.509 SPKI PEM, store);
literal `\n` allowed (`Grants.pemFromEnv`). The codec is in `grant/`, the
issuer in `archive.api.grants` and the verifier in `archive.store.grants`.
The verifier checks the signature, that the header is exactly the expected one
(only `EdDSA`), `iss`, `aud`, `iat` and `exp` (60 s clock tolerance), `act`,
the claims' shapes, and that the grant lives no longer than its action's TTL;
each route also checks the grant's id matches the path (`RouteGrants`, which
every store route uses). Every refusal is 401 `grant_refused`; an
`Authorization` header or a query the firewall refuses is a 400 before any
grant is read (The store). For every grant that was sent, the reason goes to
the log (never the token or an id), each kind at most once a minute, a grant
for another id included; a missing grant is not logged. On renditions, where
a grant may ride in `?grant=`, the whole query is read before anything else
and one Tomcat can't decode is a refused grant: Tomcat throws on a bad escape
only at the first read, and later reads would see part of the query. Clients
ask the api for a new grant at most twice. The store refuses to start with
the private key in its env.

## Accounts and access

The Archive admits owner and premium accounts (TheWeb's roles: owner >
premium > member); members are refused (403).

- `AccountResolver` (`archive.api.auth`) is the one sign-in seam.
- DEV: fail-closed. It refuses every request unless
  `ARCHIVE_DEV_ACCOUNT=email:role` is set **and** the api is bound to loopback
  (`ApiConfig.host`); never tied to a profile name. Each request must also come
  straight from this machine: a loopback peer, a loopback `Host`, and no proxy
  header (`Forwarded`, `X-Forwarded-*`, `X-Real-IP`, `Via`, ...). Vite's dev
  proxy keeps the client's `Host` and marks requests from other machines with
  `X-Forwarded-For`, so a phone on the network gets the app but not sign-in.
  A plain TCP forward shows none of these signs: never forward the web or api
  port while it is set. Local sign-in also stays off where Tomcat or Spring
  would take callers' addresses from forwarded headers: a forwarded-headers
  strategy (or a cloud platform's default), or Tomcat's remote-IP header
  settings (`server.tomcat.remoteip.remote-ip-header`, `.protocol-header`),
  which add Tomcat's `RemoteIpValve` whatever the strategy says. And at
  request time it refuses any request that valve rewrote.
- OIDC: app.gahyki.com (TheWeb) is an OpenID Connect provider and the api
  its client, `OidcResolver`, which `AuthConfig` picks when
  `ARCHIVE_OIDC_ISSUER` is set (below). The issuer and `ARCHIVE_DEV_ACCOUNT`
  together stop the api.

### Sign-in from app.gahyki.com

A confidential client: the code flow with PKCE S256, `client_secret_basic`,
RS256 ID tokens. JDK only (`java.net.http`, `Signature`, `Cipher`, `Mac`), no
OAuth or JWT library. `archive.api.auth`: `OidcSettings`, `ProviderClient`,
`IdToken`, `SealedCookie`, `OidcClient`, `OidcResolver`, `SignInController`.

Settings: all five, or none. Any one missing or bad stops the api with a
message naming the variable, never its value, and so does any of the last
four without the issuer.

| Name | What |
| --- | --- |
| `ARCHIVE_OIDC_ISSUER` | `https://app.gahyki.com/api/oauth2`; https, or http on a loopback or `.localhost` host. Compared exactly with the discovery document's `issuer`, the ID token's `iss` and the callback's `iss`. |
| `ARCHIVE_OIDC_CLIENT_ID` | The id TheWeb's `OIDC_CLIENTS` gives the Archive (`archive`): `^[a-z][a-z0-9-]{0,31}$`. |
| `ARCHIVE_OIDC_CLIENT_SECRET` | Its secret: 43 or more base64url characters, as TheWeb's `oidc:client` makes it. Never logged. |
| `ARCHIVE_OIDC_REDIRECT_URL` | `<the web's origin>/api/auth/callback`, on an origin in `ARCHIVE_WEB_ORIGINS`. Its scheme, never the request's, decides `Secure` and the `__Host-` names. |
| `ARCHIVE_SESSION_SECRET` | base64 or base64url of 32 or more random bytes, not the client secret. The cookies' keys come from it; a new one ends every session. |

The routes (`SignInRoutes.PUBLIC_PATHS`) are always served. Without the issuer,
start and callback send the browser to `/#sign-in=unavailable` and sign-out
clears both cookies.

- `GET /api/auth/sign-in` (start): a new state, nonce and PKCE verifier go in
  the state cookie, then a 302 to the provider's authorize endpoint (scope
  `openid email`). A provider that doesn't answer, or a discovery document the
  api doesn't take, is 503 `sign_in_unavailable`.
- `GET /api/auth/callback`: the state cookie is cleared whatever happens.
  `iss` must be the issuer and `state` the cookie's (compared in constant
  time); then the code is swapped with the verifier, the ID token checked, and
  its claims made an account (`Oidc.accountFrom`: `sub`, a verified email and
  a known role). A 303 to `/` with the session cookie, or to
  `/#sign-in=failed` with none. A member gets a session too, then 403 on every
  account route (`AccessPolicy.admits`).
- `POST /api/auth/sign-out` (the Origin check applies): revokes the session's
  refresh token at the provider, which ends its whole token family there,
  and clears both cookies whatever the provider answers; 204. The provider's
  own session stays, so the next Sign in may go straight through; the web's
  signed-out page says the person may still be signed in at app.gahyki.com.

Cookies: both HttpOnly, SameSite=Lax, Path=/ and no Domain. Over https they
are Secure, with the `__Host-` prefix (`__Host-archive-session`), so only
this host can set or read them; on http loopback (local runs) the plain names.
Each is a sealed JSON object: a version byte, a random 96-bit nonce and
AES-256-GCM, with the cookie's name as associated data and its own key,
HMAC-SHA256 of its purpose under the session secret.

| Cookie | Holds | Lives |
| --- | --- | --- |
| `archive-signin` | state, nonce, PKCE verifier, when sign-in started | 10 minutes; cleared at the callback, so used once |
| `archive-session` | `sub`, email, role, the refresh token, when it signed in and when the role was read | 24 hours from sign-in, whatever happens in between |

The 5-minute window: a role read less than 5 minutes ago is taken as it is,
with no call. Once older, the next request reads it again before it is
answered: the refresh grant, then userinfo with the new access token, which
must name the same `sub`, and whose claims go through `Oidc.accountFrom`. A
clear no (`invalid_grant`, userinfo refused, another `sub`, claims it
refuses, a member role) ends the session at once (401, and the cookie
cleared). No answer, a timeout, a 5xx or a 429 gets one more try, one for
the whole read (refresh and userinfo together), each call within 5 s and all
of it within 10 s, then ends it too. A good read rewrites
the cookie (the new refresh token, the time it was read). Parallel requests
with the same cookie share one read on an instance, and those that come
within 30 s after take its outcome. The sign-in routes never read again. So a
sign-out at app.gahyki.com, `owner:sign-out`, a member's removal or a role
change reaches the Archive within 5 minutes, and an app.gahyki.com that
doesn't answer signs Archive users out at their next read. Until then a
session cookie is good on its own, a copied one too, even after Sign out. If
sign-out's revoke didn't work (the api's WARN "Sign-out cleared the session,
but the provider didn't revoke its tokens"), a copied cookie is read again and
stays good until its 24 hours, app.gahyki.com's session or a role change end
it.

`ProviderClient`: HTTP/1.1 only (on plain http the JDK's HTTP/2 default sends
an h2c Upgrade that a Vite preview never answers), no redirects, answers over
64 KiB refused, 5 s per call. The discovery document is fetched when first
needed and kept once one checks out: its issuer must be the setting exactly,
and every endpoint and `jwks_uri` on the issuer's own origin, so the client
secret goes nowhere else. The keys are kept too, fetched again for an unknown
`kid` at most once a minute. The client's id and secret go in
`Authorization: Basic`, each form-url-encoded first (RFC 6749 2.3.1).

`IdToken`: RS256 only, checked with the JDK's `Signature`. The header is
exactly `alg` RS256 and `kid` (and `typ` JWT), so `none`, HS256, `crit` and
any other member are refused; `aud` is the client id (a string, or an array
of just it); `iss`, `exp` (60 s skew), `iat` not ahead and `nonce` the one
sent; strict JSON and canonical base64url.

Access uses `sub` and the role only. The email is shown (as the uploader),
never checked, and only a verified one is taken (TheWeb sends
`email_verified` true for every account it admits). The cookies' payloads and
the provider's answers are JSON trees, never classes Jackson reflects on, so
`JsonShapeHints` needs nothing for them. Sign-in's log lines are fixed
sentences, with the provider's error code when it is a standard one (RFC
6749's, 6750's and 7009's, and OpenID Connect Core's): never a code, a
state, a token, a cookie or a secret. A failed call to the provider is a
WARN, but for `invalid_grant` from the token endpoint (a refused code or
refresh token), which is how a used code or an ended session shows; so a
wrong client secret shows as "The provider answered 401 (invalid_client) to
the token request." A 401 from userinfo is a WARN too: it comes right after
a refresh that worked, and an ended session fails at the refresh. A standard
error the provider sends the browser back with, once the state checks out,
is a WARN too, but for `access_denied` (the account refused).

The web: Sign in is a link to the start route (`web/src/auth.ts`). The
callback's `#sign-in=failed` or `#sign-in=unavailable` is read once at load,
taken out of the address and shown on the signed-out page ("Sign-in didn't
work. Try again.", "Sign-in isn't set up yet."), until an Archive sign-out.
Sign out, in the header and on the refused page, POSTs sign-out, then shows
the signed-out page, with the focus on its heading and its note announced.

Checked locally on the native image (`scripts/e2e-theweb.sh` with
`ARCHIVE_E2E_NATIVE=1`, and `ARCHIVE_E2E_SLOW=1`): its RSA, AES-GCM and HMAC,
and every call to the provider, a read of the role and sign-out's revoke
included; CI doesn't run it. UNVERIFIED: its HTTPS to app.gahyki.com, and how
long a call takes when app.gahyki.com's container or database has to start
first, which a read's 10 s must cover, and so must the 5 s each call gets at
start and callback (a new instance's first start fetches the discovery
document too).

`AccessPolicy` (`archive.api.access`) is the one place that decides what an
account can see and do with folders and assets: `admits(account)` and
`can(account, request)`. An upload in progress is the one thing outside it:
only its uploader may renew, complete or cancel it (`UploadService.loadOwn`;
anyone else gets 404), on top of `UPLOAD` on its folder. Routes
map denials: `NOT_VISIBLE` 404, `NOT_PERMITTED` 403,
`PRIVATE_FOLDERS_NOT_SUPPORTED` 422, `SHARED_FOLDERS_NOT_SUPPORTED` 422,
`ROOT_FOLDER` 403.

A folder's `visibility` is one of three tiers: public, private and shared. A
shared folder is for its owner plus the accounts the owner picks (a share
list), like Drive's "shared with". Private and shared folders are placeholders
for now: in the model, refused when made, not offered in the UI (the web's
tree shows any the api lists under their own heading). There is no share list
yet, so a shared folder fails closed: only its owner sees it, as with a
private one. The rules:

- Visible: a public folder to every admitted account; a private folder only to
  its `ownerSub`; a shared folder only to its `ownerSub` too, until the share
  list exists.
- `LIST`, `VIEW`, `TAG`: the folder is visible. Any admitted account may tag
  in a public folder.
- `UPLOAD`: a public folder, or your own private or shared folder.
- `CreateFolder`: the parent is visible and you may upload to it. A private
  folder is refused today (`PRIVATE_FOLDERS_NOT_SUPPORTED`), and so is a
  shared one (`SHARED_FOLDERS_NOT_SUPPORTED`). Later a child has its parent's
  visibility, so checking one folder is enough; private and shared roots come
  with their own work, never through `can`.
- `RENAME`, `MOVE`, `DELETE` (asset): its uploader or the owner role. A move
  also needs `UPLOAD` on the destination.
- `RENAME_FOLDER`, `MOVE_FOLDER`, `DELETE_FOLDER`: its creator or the owner
  role; never a root. A move also needs `CreateFolder` on the new parent, and
  no cycles (the folder service checks).
- Tests show a private or shared folder (inserted straight into Postgres)
  stays hidden from other accounts, including from people autocomplete, and
  that its owner sees it.
- Open for the private-folders work: the owner role could move someone else's
  public asset into the owner's own private folder. Proposed: an asset may move
  into a private folder only when that folder's owner uploaded it. And people
  names, as for shared folders below.
- Open for the shared-folders work:
  - The share list's table, and who may add or remove accounts: the folder's
    owner; the owner role too?
  - Whether a share covers the folder's subfolders (a child has its parent's
    visibility).
  - What a sharee may do: view, tag, upload?
  - Revoking a share.
  - Moving assets and folders between tiers (the private-folders move
    question applies too).
  - A sharee must be an admitted account.
  - People names from a shared folder must stay out of other accounts'
    autocomplete and tag answers. A person is global and keeps the spelling it
    was first made with, so today an account that tags the same name gets back
    that spelling and person id, and once it saves that tag on a public file,
    every account's autocomplete shows that spelling.
  - How a sharee sees folders shared with them.

The web keeps a copy of these rules (`web/src/contract/access.ts`) only to
show the buttons the api would allow. Both run `openapi/cases/access.json`, so
a change to one that the cases see fails the other's tests.

## Tags and order

- `capturedOn` is a `PartialDate`: `{year}`, `{year, month}` or
  `{year, month, day}`, validated (the day must exist in that month). It is
  when the thing was made, not the upload time. Pre-filled from the file
  (`capturedOnSource: "file"`), editable (`"user"`).
- `people`: names normalized (NFC, single spaces, trimmed); one person per key
  (NFKC, lower case), reused across assets for autocomplete. `listPeople`
  returns only people tagged on an asset in a folder the account can list.
- The one order (`AssetOrder` in the api, `compareAssets` in the web, the
  same `openapi/cases/sort.json`): capturedOn newest first (a year-only date
  after the full dates of that year, a year-and-month after that month's
  days), then assets without capturedOn; whenever capturedOn doesn't decide,
  the newest upload first (to the millisecond); then the name, then the exact
  name, then the id. Names compare in lower case with accents and other marks
  dropped (NFKD), character by character by UTF-16 code, with runs of ASCII
  digits as numbers (`NameOrder`, `compareNameOrder`): plain code both sides
  run the same way, where a locale's collation would differ between the JVM
  and the browser. The api's order is the one that counts; the web only uses
  it to place new items in pages it has.

## PC status

`GET /api/status` needs a signed-in owner or premium account and answers
`{state: on|off|unknown, checkedAt, maxAgeSeconds}` from one cache entry:

- Under 60 s old: answered from the cache. An entry a minute or more ahead
  of the clock (the clock moved back) is stale too.
- Older, or none: exactly one check of the store's `/health` with a short
  timeout (3 s); callers wait for that one check (single-flight). Any failure
  means `off`; `unknown` means nothing is stored yet.
- The cache sits behind an interface (read, write, claim the next check) so a
  shared KV (atomic set-if-absent with expiry) can replace the in-process one
  on Vercel. A cache call that hangs fails that request instead of holding it.
- `Cache-Control: private, max-age=<seconds until the entry is stale>` (0 for
  unknown or stale), never a shared CDN copy: a CDN caches by URL, so a shared
  copy would reach callers who aren't signed in.
- No timer (Vercel Hobby crons run at most daily): checks happen only when
  someone asks. A refused caller never causes one.
- The answer has the state and times only.
- Sign-in keeps this answer to accounts, not the fact itself: the store's
  hostname is public (the web's CSP names it on every page), and the store
  answers anyone while the machine is on (`/health`, or a 401 or 404 on any
  other path), so the on and off times show to anyone who asks the store
  (`pc-setup.md`, What the owner decides).
- One check is one request, with one exception below the api: the JDK's
  HTTP client sends a GET once more when a connection closes before any
  answer. A tunnel answers 502 for a PC that is off, so that doesn't happen
  there; the e2e relay does the same.

## The web

`web/` is the TypeScript reference's web app as of its final main, with the
contract swapped and one behaviour change: its types come from the specs
(above), `web/src/contract/` holds the few helpers it needs (partial dates,
people, formats, sizes, the sort, the access rules, route tables), with their
tests in `web/tests/contract/`, and a file refused as too large or of a type
the store doesn't take gets no Retry (`useUploads.ts`). The sort's name rule is plain code there
instead of `Intl.Collator`, to match the api's. Vite reads the web's own settings (`HOST` and the
ports and store URL) from `.env` by `scripts/dev-lib.sh`'s rule, so
`npm run dev` alone matches the api and the store; `ARCHIVE_SKIP_DOTENV=1`
turns that off. Unit tests (`npm test`, Node's test runner through tsx) are
for plain modules; components are covered by Playwright in `ui-tests/`
against a mock api and store (`ui-tests/mock/archive.ts`, Playwright route
stubs that parse every answer with the contract's schemas).

### End-to-end tests

`ui-tests/e2e/` runs the built web against the real Kotlin api and store and
a real Postgres, nothing mocked (projects `e2e` and `e2e-pdf`, then
`e2e-status` alone, since it stops the store). `scripts/ui.sh` prepares a run: a throwaway
Postgres, the jars, a fresh grant key pair, and a fresh store data dir whose
name is a random marker. Playwright then starts the store through
`storeControl.ts` (which can stop and start it, and puts a relay that counts
health checks between the api and the store), the api and the web. Ports:
`<portbase>` web, +1 api, +2 store, +3 relay, +4 store control, +5 and +6 a
member's api and web, +7 and +8 an api and web with no local sign-in.

What it covers: folders; an upload of each format (the store's fixtures, a
WebP and an H.264 MP4 the browser makes, a boxes-only M4A); details before
View, with nothing fetched from the store until then; View showing pictures,
playing audio and video (with ranges and seeking) and opening PDFs from the
store's origin under its sandbox CSP (in the browser's own viewer on GitHub's
runners, where `e2e-pdf` runs in full Chromium; the headless shell used
elsewhere has no viewer and downloads them); HEIC and HEVC copies' state; tags and
the listing order; people suggestions; the PC status off and on again as the
store stops and starts, with checks at least a minute apart for six tabs;
private and shared folders refused, and someone else's of each hidden;
members and signed-out callers refused; the Origin check; a quota refusal
before a byte is stored; grants signed with another key, changed, or past
their time; HTML and SVG refused from their bytes. Each e2e test checks every
answer its pages got, and its page, for the data dir or its name (`watched`
in `support.ts`; the status spec does the same for its six tabs), and checks
the answers it asks for itself; a store spec checks the error answers too.

`ARCHIVE_E2E_NATIVE=1` runs the same specs with the api as its native image.

`scripts/e2e-theweb.sh` signs in for real, against a TheWeb checkout: TheWeb's
app-host fixture and preview as the provider (its ports moved as its
`scripts/ui-kotlin.sh` moves them; its app host `http://app.localhost:<portbase+5>`),
and the Archive's store, api and web as the client, from each committed HEAD,
with one throwaway Postgres and fresh keys and secrets. Before any browser it
checks TheWeb's discovery document and that the api can start a sign-in (the
api reaches `app.localhost` as a browser does; Java takes its IPv4 address
first, where the preview listens). `ui-tests/e2e-theweb/` then covers: a
premium account through TheWeb's form (password and a TOTP code from the
fixture's secret, each step used once) and back signed in, with just the
session cookie and its flags; an Archive sign-out, 401 after, and TheWeb
refusing the session's last refresh token (so the revoke happened); a second
sign-in straight through; a forged callback state signing nobody in, and the
state cookie gone after one try; the owner; a member's refused page; no page
error at either site; and no secret, code, state, nonce, verifier, refresh
token or cookie in either server's log. `ARCHIVE_E2E_SLOW=1` adds a sign-out
at TheWeb and a move to member there (the fixture's `/test-only/role`), each
ending the Archive session once its role is 5 minutes old;
`ARCHIVE_E2E_NATIVE=1` runs the api's native image.

## Running and checking

- `scripts/dev.sh`: the store, the api and the web from `.env`, on
  127.0.0.1 (4302, 4301, 4300). The api needs `DATABASE_URL`. `.env` is read
  as `KEY=VALUE` lines, never run; the shell's own values win; the store and
  the web never get `ARCHIVE_GRANT_PRIVATE_KEY`, `DATABASE_URL` or
  `ARCHIVE_DEV_ACCOUNT`. Works on bash 3.2 and up (`scripts/dev-lib.sh`,
  tested by `scripts/dev-lib.test.sh`). The web there is Vite's dev server,
  for this machine only: its pages, imports, 403 page and error overlay show
  local paths. It reads only `web/` and `node_modules` (`server.fs.allow`), so
  never the store's data dir (`data/store` by default) or the rest of the
  repo (`web/tests/viteFiles.test.ts`). `scripts/dev.sh --preview` serves the
  built app instead, for previews: `vite build`, `scripts/check-web-build.sh`
  on it, then `vite preview` on the same port, with the deployed headers and
  the dev server's `/api` proxy. It holds no local path, but local sign-in
  works the same, so while `ARCHIVE_DEV_ACCOUNT` is set its port is never
  forwarded either (Accounts and access).
- `scripts/verify.sh <worktree> <name> <pgport>`: the leak guard and its
  tests; the dev helpers' tests; the Gradle build with every Kotlin test
  against a throwaway Postgres on `127.0.0.1:<pgport>` (0 = random; random
  password, never printed; removed after); the sha256 pin check (with
  `-Pnative`, on GraalVM); the web's
  contract check, typecheck, lint, build, that the build holds no local path
  (`scripts/check-web-build.sh`, and its tests) and unit tests. Prints
  `name=rc` lines and `verify=<rc>`.
- `scripts/e2e-theweb.sh <theweb-checkout> <name> <portbase>`: sign-in
  through TheWeb (End-to-end tests), on `<portbase>` to `<portbase>+8`. The
  TheWeb checkout needs its `node_modules`; its HEAD needs the provider and
  the app-host fixture's OIDC settings.
- `scripts/ui.sh <worktree> <name> <portbase> [pgport]`: Playwright on the
  committed HEAD in a temp copy, web on `<portbase>`; `ARCHIVE_E2E=1` adds the
  end-to-end projects (above) with a throwaway Postgres on `<pgport>` (0 or
  unset = random), `ARCHIVE_E2E=only` runs just those, and
  `ARCHIVE_E2E_NATIVE=1` makes the api its native image. CI runs the mocked
  UI tests in the web job, e2e in its own job, and e2e on the native api in
  the native job.
- The api's native image: `./gradlew --no-daemon -Pnative :api:nativeCompile`
  on GraalVM 25 (locally `mise exec java@graalvm-community-25.0.2 --`); the
  binary is `api/build/native/nativeCompile/archive-api`. `-Pnative` is
  needed: without it the build is the plain JVM one, with no AOT step.
  `api/Dockerfile` builds the same in GraalVM's image, under a UTF-8 locale
  (the binary decodes its environment with the charset it was built under),
  and runs it on Debian slim as a non-root user; it sets no `HOST`, so the
  api listens on loopback inside the container until a deploy sets `HOST` on
  purpose (Vercel's Production settings: `HOST=0.0.0.0`, and `PORT=8080`, the
  image's `ARCHIVE_API_PORT`). native-image runs with `-J-Xmx5g`, for
  Vercel's 8 GB build machine, and `-march=compatibility`, so the binary runs
  on any x86-64. `scripts/api-image.sh <name> <port>` builds the image and
  checks it answers health and refuses sign-in, published on 127.0.0.1 only;
  the api shares its Postgres container's network, so it reaches Postgres on
  loopback, without TLS. `DbHints` lets pgjdbc make the TLS socket factory
  `DatabaseUrl` names off loopback (`DefaultJavaSSLFactory`). Jackson's Kotlin
  module needs reflection hints in the native image: `JsonShapeHints` gives
  them to every class in `archive.api.contract` and `archive.api.storeclient`
  and to Kotlin's empty collections; a new JSON shape elsewhere needs adding
  there (the JVM tests can't tell; e2e on the native api can).
- Tests: JUnit 5 with kotlin-test assertions. HTTP tests extend
  `ApiHttpTest` or `StoreHttpTest`: the real app on a random 127.0.0.1 port,
  through `SpecClient`. The api's run against a fresh Postgres database per
  app context, from `ARCHIVE_TEST_DATABASE_URL` (never `DATABASE_URL`); pick
  the caller with `TestAccounts.headers(TestAccounts.OWNER, origin = true)`.
  Database tests (`@ExtendWith(RequiresDatabase::class)`, already on
  `ApiHttpTest`) skip with a message locally without the URL and fail in CI.
  No Testcontainers: its default port publish is on every interface.
- Gradle: `./gradlew --no-daemon build` on Java 25 (locally through
  `mise exec java@temurin-25.0.5+8.0.LTS --`). Node 26 for the web
  (`mise exec node@26 -- npm ...`).

## Dependencies

Kept few; each has a reason. Versions come from Maven Central's metadata (and
npm's registry for the web); Spring Boot's BOM manages the ones without their
own version.

| Dependency | Version | Why |
| --- | --- | --- |
| Gradle (wrapper) | 9.9.4 | Build; distribution and wrapper jar sha256 pinned. |
| Kotlin (JVM, Spring plugins), kotlin-reflect, kotlin-test | 2.5.0 | Language; Spring and Jackson need reflection; test assertions. |
| Spring Boot (BOM, Gradle plugin) | 4.2.1 | Web server, config, test support; the BOM pins the rest. |
| spring-boot-starter-webmvc | BOM | Spring MVC on Tomcat with virtual threads. |
| spring-boot-starter-security | BOM | The explicit filter chain, headers, CORS. |
| spring-boot-starter-jdbc (HikariCP) | BOM | `JdbcClient` and a small pool (api). |
| spring-boot-starter-flyway, flyway-database-postgresql | BOM (Flyway 12.11.0) | SQL migrations (api). Boot 4.2 is built against Flyway 12, not 13. |
| postgresql (JDBC) | BOM (42.7.15) | Postgres driver (api). |
| jackson-module-kotlin | BOM (Jackson 3.1.9) | Kotlin data classes as JSON. |
| metadata-extractor | 2.22.0 | EXIF dates and orientation (store): JPEG files, and the EXIF blocks the store finds in PNG, WebP and HEIC; a JPEG copy's size. |
| json-schema-validator (networknt) | 3.0.9 | Tests only: holds requests and answers to the specs (OpenAPI 3.1 dialect, Jackson 3). |
| jackson-dataformat-yaml | BOM | Tests only: reads the specs. |
| spring-boot-test, JUnit Jupiter | BOM | `@SpringBootTest` on a real port; the test engine. |
| react, react-dom, zod | as the reference | The web app and its runtime checks of answers. |
| vite, @vitejs/plugin-react, tailwindcss, typescript 7, @biomejs/biome, tsx, @playwright/test 1.65.2 | as the reference | Web build, lint, unit and UI tests (Playwright pinned to reuse the cached browser). |
| openapi-typescript 7.13.0 with typescript 5.9.3 (`tools/contract-gen`) | npm | Generates the web's types from the specs. |
| GraalVM native build tools (Gradle plugin) | 1.1.21 | Only with `-Pnative`: the api's native image. The version Spring Boot 4.2.1's BOM names. |
| GraalVM Community | 25.0.2 | Builds the native image (mise locally, `graalvm/setup-graalvm` in CI, `ghcr.io/graalvm/native-image-community` in `api/Dockerfile`, pinned by digest). |

Pinned by sha256 alone, with no signature to check: openjson 1.0.13 (jar and
pom) and the `jakarta.jakartaee-bom` and `jakartaee-api-parent` 9.1.0 poms,
whose signing keys no key server has (the two ignored keys), and the
unsigned `org.sonatype.oss:oss-parent` 7 pom.

## Reference tests

No test of the TypeScript reference's main was left out on purpose. Most
moved to a test of the same subject (`tests/api/*` to `api/src/test`,
`tests/store/*` to `store/src/test`, `tests/web/*` to `web/tests`,
`ui-tests/*` as they were). The rest:

- `tests/shared/*`: the shared cases in `openapi/cases/` run by both apps'
  `ContractTest` and `web/tests/contract/`; `access.test.ts` by
  `ArchiveAccessTest` too; `contracts.test.ts` also by `SpecCheckTest` and
  `SpecRulesTest`; `env.test.ts` by both `ConfigTest`s.
- `tests/db/migrate.test.ts`: `MigrationTest` (its "a second run does
  nothing" is part of the set-up); `tests/db/metadata/listing.test.ts`:
  `ListingDbTest`.
- `tests/api/auth/viteProxy.test.ts`: `web/tests/viteProxy.test.ts`.
- `tests/scripts/grant-keys.test.ts`: `GrantKeyFileTest`.
- `tests/store/grants/verifier.test.ts`: `GrantVerifierTest`,
  `RouteGrantsTest`, `GrantHttpTest` and the `grant/` module's tests.
- `ui-tests/store-pdf.spec.ts` and `ui-tests/shell.spec.ts`: in `ui-tests/e2e/`
  (`pdf.spec.ts` opens the PDF from the store's origin; `shell.spec.ts`), since
  they need the real servers.

## Later (no redesign needed)

- The store's origin in the deployed CSP: it can't be in `vercel.json`
  (the leak guard), so the web's headers must take it from a Vercel setting
  at build or request time (`vercel.ts`, or a header transform that reads a
  setting); neither is tried. The status cache moves to a shared KV behind
  its interface.
- The owner's machine runs the store on a normal JVM, bound to 127.0.0.1, with
  an outbound-only tunnel to it; `ARCHIVE_STORE_URL` on Vercel names the
  tunnel. Its `.env` there holds the data dir and the public key only.
  ffmpeg installed there makes playable copies. The steps, with placeholders
  for every machine detail: [pc-setup.md](pc-setup.md).
