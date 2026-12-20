#!/usr/bin/env bash
# Usage: scripts/ui.sh <worktree> <name> <portbase> [pgport]
# Runs Playwright on the committed HEAD of <worktree>, copied to a new temp dir: the UI tests
# (desktop and phone) against the mock api and store, with the web on <portbase>.
# ARCHIVE_E2E=1 also runs the end-to-end projects; ARCHIVE_E2E=only runs just those. For them it
# builds the Kotlin api and store, starts a throwaway Postgres on 127.0.0.1:<pgport> (0 or unset =
# a random port; random password), makes a grant key pair and a fresh store data dir whose name is
# a random marker the specs look for in every answer, and Playwright starts the store, the api and
# the web on <portbase> to <portbase>+8. With ARCHIVE_E2E_NATIVE=1 the api is its GraalVM native
# image instead of its jar (built with GraalVM: mise's java@graalvm-community-25.0.2, or the java on
# PATH where there is no mise). Everything binds 127.0.0.1 and is stopped at the end.
# Prints ui=rc and/or e2e=rc; logs go to a temp dir printed at the start. Keys and passwords are
# never printed and are deleted at the end.
set -u

JAVA=java@temurin-25.0.5+8.0.LTS
GRAALVM=java@graalvm-community-25.0.2
NODE=node@26
if [ -z "${ARCHIVE_UNDER_MISE:-}" ] && command -v mise > /dev/null; then
  ARCHIVE_UNDER_MISE=1 exec mise exec "$JAVA" "$NODE" -- bash "$0" "$@"
fi

if [ $# -lt 3 ] || [ $# -gt 4 ]; then
  echo "usage: $0 <worktree> <name> <portbase> [pgport]" >&2
  exit 2
fi
SRC=$(cd "$1" && pwd) || exit 2
NAME=$2
BASE=$3
PGPORT=${4:-0}
MODE=${ARCHIVE_E2E:-0}
case "$NAME" in *[!A-Za-z0-9_.-]* | "") echo "name must be [A-Za-z0-9_.-]+" >&2; exit 2 ;; esac
case "$BASE" in *[!0-9]* | "") echo "portbase must be a number" >&2; exit 2 ;; esac
case "$PGPORT" in *[!0-9]* | "") echo "pgport must be a number (0 = random)" >&2; exit 2 ;; esac
case "$MODE" in 0 | 1 | only) ;; *) echo "ARCHIVE_E2E must be 0, 1 or only" >&2; exit 2 ;; esac
if [ "$BASE" -lt 1024 ] || [ "$BASE" -gt 65520 ]; then
  echo "portbase must be between 1024 and 65520" >&2
  exit 2
fi
LAST=$BASE
[ "$MODE" = 0 ] || LAST=$((BASE + 8))
for port in $(seq "$BASE" "$LAST"); do
  if ss -ltnH "( sport = :$port )" | grep -q .; then
    echo "port $port is already in use; pick another portbase" >&2
    exit 2
  fi
done

POSTGRES_IMAGE=postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73
LOGS=$(mktemp -d -t "archive-ui-$NAME-logs.XXXXXX")
WORK=$(mktemp -d -t "archive-ui-$NAME.XXXXXX")
STATE=$(mktemp -d -t "archive-ui-$NAME-state.XXXXXX")
chmod 700 "$STATE"
echo "logs=$LOGS"
git -C "$SRC" archive HEAD | tar -x -C "$WORK" || exit 2

CONTAINER="archive-ui-$NAME-$$"
cleanup() {
  docker stop "$CONTAINER" > /dev/null 2>&1
  cd / && rm -rf "$WORK" "$STATE"
}
trap cleanup EXIT

# The worktree's node_modules serve the copy when its lockfile is the committed one.
if [ -d "$SRC/node_modules" ] && cmp -s "$SRC/package-lock.json" "$WORK/package-lock.json"; then
  ln -s "$SRC/node_modules" "$WORK/node_modules"
else
  (cd "$WORK" && npm ci --no-audit > "$LOGS/npm-ci.log" 2>&1) || { echo "npm-ci=1"; exit 1; }
fi
cd "$WORK" || exit 2

export HOST=127.0.0.1
export ARCHIVE_WEB_PORT=$BASE
export ARCHIVE_API_PORT=$((BASE + 1))
export ARCHIVE_STORE_PORT=$((BASE + 2))
unset ARCHIVE_E2E DATABASE_URL ARCHIVE_GRANT_PRIVATE_KEY ARCHIVE_GRANT_PUBLIC_KEY ARCHIVE_DEV_ACCOUNT ARCHIVE_STORE_DATA_DIR POSTGRES_PASSWORD \
  ARCHIVE_OIDC_ISSUER ARCHIVE_OIDC_CLIENT_ID ARCHIVE_OIDC_CLIENT_SECRET ARCHIVE_OIDC_REDIRECT_URL ARCHIVE_SESSION_SECRET

rc=0
results() { grep -E '^\s+[0-9]+ (passed|failed|flaky|skipped|did not run)' "$1"; }

if [ "$MODE" != only ]; then
  CI=1 npx playwright test --project=desktop --project=phone > "$LOGS/ui.log" 2>&1
  ui=$?
  echo "ui=$ui"
  results "$LOGS/ui.log"
  [ "$ui" -ne 0 ] && [ -d test-results ] && cp -r test-results "$LOGS/ui-results" 2> /dev/null
  [ "$ui" -eq 0 ] || rc=1
fi

if [ "$MODE" != 0 ]; then
  e2e=1
  # Only docker gets the password; the store and the web, which Playwright starts from this env, never do.
  pg_password=$(openssl rand -hex 16)
  ready=1
  if [ "$PGPORT" = 0 ]; then PUBLISH=127.0.0.1::5432; else PUBLISH=127.0.0.1:$PGPORT:5432; fi
  if POSTGRES_PASSWORD=$pg_password docker run --rm -d --name "$CONTAINER" -e POSTGRES_PASSWORD -p "$PUBLISH" "$POSTGRES_IMAGE" > "$LOGS/postgres.log" 2>&1; then
    for _ in $(seq 1 60); do
      docker exec "$CONTAINER" pg_isready -h 127.0.0.1 -U postgres -q 2> /dev/null && { ready=0; break; }
      sleep 1
    done
  fi
  echo "postgres=$ready"
  # The specs look for the data dir's name in every answer and page; it is random each run.
  DATA="$STATE/leakmark$(openssl rand -hex 8)"
  build() {
    if [ "${ARCHIVE_E2E_NATIVE:-}" != 1 ]; then
      ./gradlew --no-daemon -q :api:bootJar :store:bootJar
    elif command -v mise > /dev/null; then
      ./gradlew --no-daemon -q :store:bootJar && mise exec "$GRAALVM" -- ./gradlew --no-daemon -q -Pnative :api:nativeCompile
    else
      ./gradlew --no-daemon -q -Pnative :store:bootJar :api:nativeCompile
    fi
  }
  if [ $ready -eq 0 ] &&
    build > "$LOGS/gradle.log" 2>&1 &&
    ARCHIVE_STORE_DATA_DIR="$DATA" java -jar store/build/libs/archive-store.jar init > "$LOGS/store-init.log" 2>&1 &&
    openssl genpkey -algorithm ed25519 -out "$STATE/grant.pem" 2> "$LOGS/keys.log" &&
    openssl pkey -in "$STATE/grant.pem" -pubout -out "$STATE/grant.pub" 2>> "$LOGS/keys.log"; then
    PGHOSTPORT=$(docker port "$CONTAINER" 5432/tcp | grep -m1 '^127\.0\.0\.1:' | sed 's/.*://')
    pem_line() { awk '{printf "%s\\n", $0}' "$1"; }
    # Playwright gives the api its secrets and blanks them for the store and the web (playwright.config.ts).
    ARCHIVE_E2E=1 \
      DATABASE_URL="postgres://postgres:$pg_password@127.0.0.1:$PGHOSTPORT/postgres" \
      ARCHIVE_GRANT_PRIVATE_KEY=$(pem_line "$STATE/grant.pem") \
      ARCHIVE_GRANT_PUBLIC_KEY=$(pem_line "$STATE/grant.pub") \
      ARCHIVE_STORE_DATA_DIR="$DATA" \
      ARCHIVE_E2E_PG_CONTAINER="$CONTAINER" \
      CI=1 npx playwright test --project=e2e --project=e2e-pdf --project=e2e-status > "$LOGS/e2e.log" 2>&1
    e2e=$?
    results "$LOGS/e2e.log"
    [ "$e2e" -ne 0 ] && [ -d test-results ] && cp -r test-results "$LOGS/e2e-results" 2> /dev/null
  else
    echo "the e2e setup failed (Postgres, the build, the store's data dir or the keys); see $LOGS" >&2
  fi
  echo "e2e=$e2e"
  [ $e2e -eq 0 ] || rc=1
fi

cleanup
trap - EXIT
for port in $(seq "$BASE" "$LAST"); do
  if ss -ltnH "( sport = :$port )" | grep -q .; then
    echo "warning: something still listens on $port after the run" >&2
  fi
done
exit $rc
