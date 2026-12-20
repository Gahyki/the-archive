# The Archive

A premium file archive, like a small Google Drive, except the files live on
the owner's own machine. Photos and videos from Apple and Android phones
(JPEG, PNG, HEIC/HEIF, WebP, MP4, MOV), PDFs and audio (MP3, M4A, AAC), in
folders; tags for the day a thing was made and who is in it; and a status
that shows whether the owner's machine is on. Selecting a file shows its
details; nothing opens until you press View. Owner and premium accounts get
in; members don't.

On Vercel at https://archive.gahyki.com once its setup is done
([pc-setup.md](docs/pc-setup.md), section 4), with sign-in from
app.gahyki.com (OpenID Connect; [architecture.md](docs/architecture.md),
Accounts and access). The store comes later; until then it runs locally, on
loopback, like everything else here.

## Layout

- `web/` React + Vite + Tailwind app (TypeScript); `ui-tests/` its Playwright
  tests, `ui-tests/e2e/` the end-to-end ones against the real servers,
  `ui-tests/e2e-theweb/` the sign-in through a real TheWeb
- `api/` Kotlin Spring Boot api: accounts, folders and files in Postgres,
  grants, the PC status; `api/Dockerfile` its GraalVM native image
- `store/` Kotlin Spring Boot file store (the owner's machine later); see
  `store/README.md`
- `grant/` the grant format the api signs and the store checks
- `openapi/` the contract: `api.yaml`, `store.yaml`, shared test cases, the
  spec checker
- `scripts/` local dev, checks, the leak guard
- `docs/` [architecture.md](docs/architecture.md) (design, contracts,
  security and leak rules) and [pc-setup.md](docs/pc-setup.md) (Vercel and
  Neon, and the owner's machine later)

## Prerequisites

- Java 25 (Temurin). GraalVM 25 for the api's native image and verify's pin
  check.
- Node 26, for the web.
- Docker, for a throwaway Postgres (and for Biome's lint where its binary
  doesn't run on the host).
- ffmpeg, optional: playable copies of videos browsers can't play as they
  are (HEVC, MOV), JPEG copies of HEIC photos (8.1 or later for the tiled
  photos phones save), and posters. Found on `PATH` or through
  `FFMPEG_PATH`. Without it those files say "No playable copy yet" and keep
  their originals.

These docs run Java and Node through [mise](https://mise.jdx.dev):
`mise exec java@temurin-25.0.5+8.0.LTS -- ...` and `mise exec node@26 -- ...`.
The scripts do that themselves when mise is there.

## Set up

```
mise exec node@26 -- npm ci
cp .env.example .env
scripts/grant-keys.sh --write    # a new grant key pair into .env (mode 600)
```

A local Postgres on loopback, with a random password, gone when it stops:

```
export POSTGRES_PASSWORD=$(openssl rand -hex 16)
docker run --rm -d --name archive-dev-pg -e POSTGRES_PASSWORD -p 127.0.0.1:5432:5432 postgres:17-alpine
```

Then, in `.env`:

- `DATABASE_URL=postgres://postgres:<that password>@127.0.0.1:5432/postgres`
- `ARCHIVE_DEV_ACCOUNT=you@example.com:owner` (or `:premium`): local sign-in,
  without app.gahyki.com. Unset, every request is refused. It admits only
  browsers on this machine, and only while the api listens on loopback; never
  forward the web or api port while it is set. It and the `ARCHIVE_OIDC_*`
  sign-in settings don't mix: both set stops the api.

## Run

```
scripts/dev.sh              # store :4302, api :4301, web :4300, all on 127.0.0.1
scripts/dev.sh --preview    # the same, with the built app on :4300 in place of the dev server
```

Open http://127.0.0.1:4300. The api runs its migrations at start. Files go
to `data/store` in the repo; for any other folder, set
`ARCHIVE_STORE_DATA_DIR` and make it a store once with
`java -jar store/build/libs/archive-store.jar init`. The store and the web
never get the api's secrets from `.env`.

The web `scripts/dev.sh` runs is Vite's dev server, for this machine only:
its pages, imports and error pages show local paths (file names, `/@fs/`
URLs). It reads only `web/` and `node_modules`, never the store's data dir.
For a preview, use `--preview`: it builds the app, checks the build holds no
local path (`scripts/check-web-build.sh`) and serves it with `vite preview`,
with the deployed headers and the same `/api` proxy. The built app hides local
paths, not sign-in: while `ARCHIVE_DEV_ACCOUNT` is set, a preview stays on this
machine too (never forward its port; Set up, above).

## Test

```
scripts/verify.sh . local 0                    # leak guard, Gradle build and every Kotlin test
                                               # (throwaway Postgres), pins, web checks and unit tests,
                                               # and no local path in the built app
scripts/ui.sh . local 4400                     # Playwright, mocked api and store (desktop, phone)
ARCHIVE_E2E=1 scripts/ui.sh . local 4400 0     # and end-to-end on the real servers: ports 4400-4408
```

`ui.sh` runs the committed HEAD in a temp copy. The end-to-end run makes its
own Postgres, grant keys and store data dir and removes them after; its PC
status spec stops and starts the store (about two minutes).
`ARCHIVE_E2E=only` runs just the end-to-end specs.

Sign-in through a TheWeb checkout's OpenID Connect provider, both from their
committed HEADs (the TheWeb checkout needs its `node_modules`):

```
scripts/e2e-theweb.sh <theweb-checkout> local 4740    # ports 4740-4748; TheWeb's app host is app.localhost:4745
ARCHIVE_E2E_SLOW=1 scripts/e2e-theweb.sh <theweb-checkout> local 4740    # and a TheWeb sign-out reaching the Archive (5 minutes)
```

`ARCHIVE_E2E_NATIVE=1` runs it on the api's native image.

The api's native image, and the same end-to-end specs on it:

```
mise exec java@graalvm-community-25.0.2 -- ./gradlew --no-daemon -Pnative :api:nativeCompile
ARCHIVE_E2E=only ARCHIVE_E2E_NATIVE=1 scripts/ui.sh . local 4400 0
scripts/api-image.sh local 4430                # builds api/Dockerfile and checks the image starts
```

Tests that need ffmpeg skip with a message when there isn't one
(`FFMPEG_PATH`). CI (`.github/workflows/ci.yml`) runs all of the above, with
an ffmpeg. The leak guard reads every commit reachable from HEAD: run it
(or verify) before any push, since CI only runs after one.
