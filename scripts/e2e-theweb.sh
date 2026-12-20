#!/usr/bin/env bash
# Usage: scripts/e2e-theweb.sh <theweb-checkout> <name> <portbase>
# Signs in to the Archive through TheWeb for real: TheWeb as the OpenID Connect provider (its app-host
# fixture and vite preview) and the Archive as its client (store, api and web), each from its checkout's
# committed HEAD in a new temp copy, then ui-tests/e2e-theweb/ in Chromium. TheWeb's ports move as its
# scripts/ui-kotlin.sh moves them (3001-3003 to <portbase>..+2, 4174-4176 to +3..+5), so its app host is
# http://app.localhost:<portbase+5>; the Archive's web, api and store are on <portbase>+6, +7 and +8.
# One throwaway Postgres serves both (random password, given to docker by name). A new RSA signing key,
# client secret, session secret and grant key pair go in a temp dir only this user can read.
# ARCHIVE_E2E_SLOW=1 adds the case that waits out a role's 5 minutes; ARCHIVE_E2E_NATIVE=1 runs the
# api's native image (built with GraalVM, as scripts/ui.sh builds it). Everything binds 127.0.0.1, and
# only what this run started is stopped. Prints one name=rc line per step and e2e-theweb=rc; logs go to
# a temp dir printed at the start. Keys, secrets and passwords are never printed and are deleted at the end;
# a failed run's kept trace holds what its pages saw (the throwaway accounts' passwords and TOTP secrets,
# codes, cookies), all dead once its Postgres is gone.
set -u

JAVA=java@temurin-25.0.5+8.0.LTS
GRAALVM=java@graalvm-community-25.0.2
NODE=node@26
if [ -z "${ARCHIVE_UNDER_MISE:-}" ] && command -v mise > /dev/null; then
  ARCHIVE_UNDER_MISE=1 exec mise exec "$JAVA" "$NODE" -- bash "$0" "$@"
fi

if [ $# -ne 3 ]; then
  echo "usage: $0 <theweb-checkout> <name> <portbase>" >&2
  exit 2
fi
WEB_SRC=$(cd "$1" 2> /dev/null && pwd) || { echo "<theweb-checkout> isn't a folder" >&2; exit 2; }
NAME=$2
BASE=$3
case "$NAME" in *[!A-Za-z0-9_.-]* | "") echo "name must be [A-Za-z0-9_.-]+" >&2; exit 2 ;; esac
case "$BASE" in *[!0-9]* | "") echo "portbase must be a number" >&2; exit 2 ;; esac
if [ "$BASE" -lt 1024 ] || [ "$BASE" -gt 65520 ]; then
  echo "portbase must be between 1024 and 65520" >&2
  exit 2
fi
case "${ARCHIVE_E2E_SLOW:-0}" in 0 | 1) ;; *) echo "ARCHIVE_E2E_SLOW must be 0 or 1" >&2; exit 2 ;; esac
case "${ARCHIVE_E2E_NATIVE:-0}" in 0 | 1) ;; *) echo "ARCHIVE_E2E_NATIVE must be 0 or 1" >&2; exit 2 ;; esac
FIXTURE=$(git -C "$WEB_SRC" ls-tree -r --name-only HEAD 2> /dev/null | grep -m1 '^backend/src/testServer/.*/fixture/AppHostFixture\.kt$')
if [ -z "$FIXTURE" ]; then
  echo "<theweb-checkout> must be a TheWeb git checkout (its HEAD has no app-host fixture)" >&2
  exit 2
fi
if [ ! -d "$WEB_SRC/node_modules" ]; then
  echo "<theweb-checkout> has no node_modules: run npm ci there first" >&2
  exit 2
fi
SRC=$(cd "$(dirname "$0")/.." && pwd) || exit 2

THEWEB_API_PORT=$((BASE + 1))
THEWEB_FIXTURE_PORT=$((BASE + 2))
THEWEB_PREVIEW_PORT=$((BASE + 5))
WEB_PORT=$((BASE + 6))
API_PORT=$((BASE + 7))
STORE_PORT=$((BASE + 8))
for port in $(seq "$BASE" "$STORE_PORT"); do
  if ss -ltnH "( sport = :$port )" | grep -q .; then
    echo "port $port is already in use; pick another portbase" >&2
    exit 2
  fi
done
# The api reaches TheWeb by its app host, as the browser does; Java takes IPv4 first, where the preview listens.
if command -v getent > /dev/null && ! getent ahosts app.localhost | grep -q '^127\.0\.0\.1 '; then
  echo "app.localhost doesn't resolve to 127.0.0.1 here; TheWeb's app host needs it" >&2
  exit 2
fi

THEWEB_APP=http://app.localhost:$THEWEB_PREVIEW_PORT
ISSUER=$THEWEB_APP/api/oauth2
ARCHIVE_WEB=http://127.0.0.1:$WEB_PORT
CALLBACK=$ARCHIVE_WEB/api/auth/callback
POSTGRES_IMAGE=postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73

LOGS=$(mktemp -d -t "archive-e2e-theweb-$NAME-logs.XXXXXX")
WORK=$(mktemp -d -t "archive-e2e-theweb-$NAME.XXXXXX")
STATE=$(mktemp -d -t "archive-e2e-theweb-$NAME-state.XXXXXX")
chmod 700 "$STATE"
echo "logs=$LOGS"
ARCHIVE=$WORK/archive
WEB=$WORK/theweb
mkdir "$ARCHIVE" "$WEB"

CONTAINER="archive-e2e-theweb-$NAME-$$"
PIDS=()
stop_servers() {
  local pid
  for pid in ${PIDS[@]+"${PIDS[@]}"}; do
    kill "$pid" 2> /dev/null
  done
  # TheWeb's fixture drops its database as it stops, so Postgres stays up until every server is gone.
  for pid in ${PIDS[@]+"${PIDS[@]}"}; do
    for _ in $(seq 1 30); do
      kill -0 "$pid" 2> /dev/null || break
      sleep 0.5
    done
    kill -9 "$pid" 2> /dev/null
    wait "$pid" 2> /dev/null
  done
  PIDS=()
}
cleanup() {
  stop_servers
  docker stop "$CONTAINER" > /dev/null 2>&1
  cd / && rm -rf "$WORK" "$STATE"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

rc=0
step() {
  echo "$1=$2"
  [ "$2" -eq 0 ] || rc=1
  return "$2"
}
finish() {
  echo "e2e-theweb=$rc"
  exit "$rc"
}

# A server's env: only what it is given, never the shell's (a stray ARCHIVE_DEV_ACCOUNT stops an api with OIDC).
keep_env() {
  local name
  for name in $(compgen -e); do
    case "$name" in PATH | HOME | LANG | LC_* | TMPDIR | TZ | JAVA_HOME) ;; *) unset "$name" 2> /dev/null ;; esac
  done
}

# up NAME PID URL: waits until URL answers at all, while PID still runs.
up() {
  for _ in $(seq 1 360); do
    if ! kill -0 "$2" 2> /dev/null; then
      echo "$1 stopped; see $LOGS/$1.log" >&2
      return 1
    fi
    curl -s -o /dev/null --max-time 2 "$3" && return 0
    sleep 0.5
  done
  echo "$1 didn't answer in time; see $LOGS/$1.log" >&2
  return 1
}

git -C "$SRC" archive HEAD | tar -x -C "$ARCHIVE" && git -C "$WEB_SRC" archive HEAD | tar -x -C "$WEB"
step copies $? || finish

# The Archive's node_modules serve its copy when its lockfile is the committed one; TheWeb's copy gets
# a folder of per-package links, as its scripts/ui-kotlin.sh makes, so its checkout is only read.
if [ -d "$SRC/node_modules" ] && cmp -s "$SRC/package-lock.json" "$ARCHIVE/package-lock.json"; then
  ln -s "$SRC/node_modules" "$ARCHIVE/node_modules"
else
  (cd "$ARCHIVE" && npm ci --no-audit > "$LOGS/npm-ci.log" 2>&1) || { step npm-ci 1; finish; }
fi
SHARED=$(readlink -f "$WEB_SRC/node_modules")
mkdir "$WEB/node_modules"
for entry in "$SHARED"/* "$SHARED"/.bin; do
  [ -e "$entry" ] && ln -s "$entry" "$WEB/node_modules/$(basename "$entry")"
done

# TheWeb's ports, moved in the copy's text files as its scripts/ui-kotlin.sh moves them.
shift_ports() {
  local files offset port
  cd "$WEB" || return 1
  files=$(grep -rlIwE "3001|3002|3003|4174|4175|4176" playwright.config.ts vite.config.ts vite.sandbox.config.ts package.json ui-tests src backend/src/testServer backend/bin 2> /dev/null)
  [ -n "$files" ] || return 1
  offset=0
  for port in 3001 3002 3003 4174 4175 4176; do
    # shellcheck disable=SC2086
    sed -i -E "s/\b$port\b/@PORT$offset@/g" $files
    offset=$((offset + 1))
  done
  for offset in 0 1 2 3 4 5; do
    # shellcheck disable=SC2086
    sed -i "s/@PORT$offset@/$((BASE + offset))/g" $files
  done
  grep -qw "$THEWEB_API_PORT" "$FIXTURE"
}
(shift_ports)
step theweb-ports $? || finish

unset POSTGRES_PASSWORD
pg_password=$(openssl rand -hex 16)
pg=1
if POSTGRES_PASSWORD=$pg_password docker run --rm -d --name "$CONTAINER" -e POSTGRES_PASSWORD -p 127.0.0.1::5432 "$POSTGRES_IMAGE" > "$LOGS/postgres.log" 2>&1; then
  for _ in $(seq 1 60); do
    if docker exec "$CONTAINER" pg_isready -h 127.0.0.1 -U postgres -q 2> /dev/null; then pg=0; break; fi
    sleep 1
  done
fi
# TheWeb's fixture makes its own database on the server; the Archive's api gets one of its own.
[ $pg -eq 0 ] && docker exec "$CONTAINER" psql -q -U postgres -c "create database archive" >> "$LOGS/postgres.log" 2>&1
step postgres $? || finish
PGHOSTPORT=$(docker port "$CONTAINER" 5432/tcp | grep -m1 '^127\.0\.0\.1:' | sed 's/.*://')

b64url() { base64 | tr '+/' '-_' | tr -d '=\n'; }
pem_line() { awk '{printf "%s\\n", $0}' "$1"; }
(
  umask 077
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$STATE/oidc.pem" &&
    openssl genpkey -algorithm ed25519 -out "$STATE/grant.pem" &&
    openssl pkey -in "$STATE/grant.pem" -pubout -out "$STATE/grant.pub" &&
    openssl rand 32 | b64url > "$STATE/client-secret" &&
    openssl rand 32 | b64url > "$STATE/session-secret" &&
    # What the specs look for in the servers' logs, by kind (ui-tests/e2e-theweb/archive.ts).
    {
      echo "client-secret $(cat "$STATE/client-secret")"
      echo "session-secret $(cat "$STATE/session-secret")"
      echo "postgres-password $pg_password"
      grep -v -e '-----' "$STATE/oidc.pem" | sed 's/^/signing-key /'
      grep -v -e '-----' "$STATE/grant.pem" | sed 's/^/grant-key /'
    } > "$STATE/secrets"
) 2> "$LOGS/keys.log"
step keys $? || finish
client_secret=$(cat "$STATE/client-secret")
session_secret=$(cat "$STATE/session-secret")
signing_key=$(pem_line "$STATE/oidc.pem")
grant_private=$(pem_line "$STATE/grant.pem")
grant_public=$(pem_line "$STATE/grant.pub")
client_hash=$(printf %s "$client_secret" | openssl dgst -sha256 -binary | b64url)
oidc_clients='[{"id":"archive","redirectUris":["'$CALLBACK'"],"secretSha256":["'$client_hash'"]}]'

if [ "${ARCHIVE_E2E_NATIVE:-0}" = 1 ]; then
  API_COMMAND=(api/build/native/nativeCompile/archive-api)
else
  API_COMMAND=(java -jar api/build/libs/archive-api.jar)
fi
build_archive() {
  cd "$ARCHIVE" || return 1
  if [ "${ARCHIVE_E2E_NATIVE:-0}" != 1 ]; then
    ./gradlew --no-daemon -q :api:bootJar :store:bootJar
  elif command -v mise > /dev/null; then
    ./gradlew --no-daemon -q :store:bootJar && mise exec "$GRAALVM" -- ./gradlew --no-daemon -q -Pnative :api:nativeCompile
  else
    ./gradlew --no-daemon -q -Pnative :store:bootJar :api:nativeCompile
  fi &&
    ARCHIVE_STORE_DATA_DIR="$STATE/store" java -jar store/build/libs/archive-store.jar init &&
    npx vite build
}
(build_archive) > "$LOGS/archive-build.log" 2>&1
step archive-build $? || finish
# As TheWeb's playwright.config.ts builds its app-host group: the sandbox, then the app host's build.
(cd "$WEB" && backend/gradlew -p backend --no-daemon -q installTestServer && npm run -s build:sandbox && npx vite build --outDir build/ui-app-host) > "$LOGS/theweb-build.log" 2>&1
step theweb-build $? || finish

(
  keep_env
  cd "$WEB" || exit 1
  export TEST_DATABASE_URL="postgres://postgres:$pg_password@127.0.0.1:$PGHOSTPORT/postgres"
  export OIDC_SIGNING_KEY="$signing_key" OIDC_CLIENTS="$oidc_clients"
  exec java -cp 'backend/build/test-server/lib/*' com.gahyki.theweb.fixture.AppHostFixtureKt
) > "$LOGS/theweb-fixture.log" 2>&1 &
FIXTURE_PID=$!
PIDS+=("$FIXTURE_PID")
(
  keep_env
  cd "$WEB" || exit 1
  export API_PROXY_TARGET="http://127.0.0.1:$THEWEB_API_PORT"
  exec node node_modules/vite/bin/vite.js preview --outDir build/ui-app-host --host 127.0.0.1 --port "$THEWEB_PREVIEW_PORT" --strictPort
) > "$LOGS/theweb-preview.log" 2>&1 &
PREVIEW_PID=$!
PIDS+=("$PREVIEW_PID")
(
  keep_env
  cd "$ARCHIVE" || exit 1
  export HOST=127.0.0.1 ARCHIVE_STORE_PORT="$STORE_PORT" ARCHIVE_STORE_DATA_DIR="$STATE/store" ARCHIVE_WEB_ORIGINS="$ARCHIVE_WEB"
  export ARCHIVE_GRANT_PUBLIC_KEY="$grant_public"
  exec java -jar store/build/libs/archive-store.jar
) > "$LOGS/archive-store.log" 2>&1 &
STORE_PID=$!
PIDS+=("$STORE_PID")
up theweb-fixture "$FIXTURE_PID" "http://127.0.0.1:$THEWEB_API_PORT/api/health" &&
  up theweb-fixture "$FIXTURE_PID" "http://127.0.0.1:$THEWEB_FIXTURE_PORT/" &&
  up theweb-preview "$PREVIEW_PID" "http://127.0.0.1:$THEWEB_PREVIEW_PORT/" &&
  up archive-store "$STORE_PID" "http://127.0.0.1:$STORE_PORT/health"
step theweb-and-store $? || finish

# TheWeb's provider is checked before the Archive's api starts, so one that is off fails here, by name,
# not at the first sign-in.
discovery=$(curl -s --max-time 10 --resolve "app.localhost:$THEWEB_PREVIEW_PORT:127.0.0.1" "$ISSUER/.well-known/openid-configuration" | tr -d ' ')
case "$discovery" in *'"issuer":"'"$ISSUER"'"'*) provider=0 ;; *) provider=1 ;; esac
[ $provider -eq 0 ] || echo "TheWeb's discovery document isn't there: is its OpenID Connect provider on? See $LOGS/theweb-fixture.log" >&2
step theweb-provider $provider || finish

(
  keep_env
  cd "$ARCHIVE" || exit 1
  export HOST=127.0.0.1 ARCHIVE_API_PORT="$API_PORT" ARCHIVE_WEB_PORT="$WEB_PORT" ARCHIVE_WEB_ORIGINS="$ARCHIVE_WEB"
  export ARCHIVE_STORE_URL="http://127.0.0.1:$STORE_PORT"
  export DATABASE_URL="postgres://postgres:$pg_password@127.0.0.1:$PGHOSTPORT/archive"
  export ARCHIVE_GRANT_PRIVATE_KEY="$grant_private"
  export ARCHIVE_OIDC_ISSUER="$ISSUER" ARCHIVE_OIDC_CLIENT_ID=archive ARCHIVE_OIDC_REDIRECT_URL="$CALLBACK"
  export ARCHIVE_OIDC_CLIENT_SECRET="$client_secret" ARCHIVE_SESSION_SECRET="$session_secret"
  exec "${API_COMMAND[@]}"
) > "$LOGS/archive-api.log" 2>&1 &
API_PID=$!
PIDS+=("$API_PID")
(
  keep_env
  cd "$ARCHIVE" || exit 1
  export HOST=127.0.0.1 ARCHIVE_SKIP_DOTENV=1 ARCHIVE_WEB_PORT="$WEB_PORT" ARCHIVE_API_PORT="$API_PORT"
  export ARCHIVE_STORE_URL="http://127.0.0.1:$STORE_PORT"
  exec node node_modules/vite/bin/vite.js preview --host 127.0.0.1 --port "$WEB_PORT" --strictPort
) > "$LOGS/archive-web.log" 2>&1 &
WEB_PID=$!
PIDS+=("$WEB_PID")
up archive-api "$API_PID" "http://127.0.0.1:$API_PORT/api/health" &&
  up archive-web "$WEB_PID" "$ARCHIVE_WEB/"
step archive $? || finish

# The api's start route reads TheWeb's discovery document through app.localhost, so this shows the api
# reaches TheWeb at all before any browser tries.
start=$(curl -s -o /dev/null --max-time 20 -w '%{http_code} %{redirect_url}' "http://127.0.0.1:$API_PORT/api/auth/sign-in")
case "$start" in "302 $ISSUER/authorize?"*) client=0 ;; *) client=1 ;; esac
[ $client -eq 0 ] || echo "the Archive's api can't start a sign-in at TheWeb; see $LOGS/archive-api.log" >&2
step archive-client $client || finish

(
  cd "$ARCHIVE" || exit 1
  ARCHIVE_E2E_THEWEB_PORTBASE=$BASE \
    ARCHIVE_E2E_THEWEB_OWNER="$WEB/test-results/app-host-owner.json" \
    ARCHIVE_E2E_THEWEB_STATE="$STATE" \
    ARCHIVE_E2E_THEWEB_LOGS="$LOGS" \
    CI=1 npx playwright test -c ui-tests/e2e-theweb/playwright.config.ts
) > "$LOGS/e2e-theweb.log" 2>&1
e2e=$?
grep -E '^\s+[0-9]+ (passed|failed|flaky|skipped|did not run)' "$LOGS/e2e-theweb.log"
[ "$e2e" -ne 0 ] && [ -d "$ARCHIVE/test-results/e2e-theweb" ] && cp -r "$ARCHIVE/test-results/e2e-theweb" "$LOGS/e2e-theweb-results" 2> /dev/null
step specs "$e2e"

cleanup
trap - EXIT
for port in $(seq "$BASE" "$STORE_PORT"); do
  if ss -ltnH "( sport = :$port )" | grep -q .; then
    echo "warning: something still listens on $port after the run" >&2
  fi
done
finish
