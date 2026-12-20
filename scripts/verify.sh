#!/usr/bin/env bash
# Usage: scripts/verify.sh <worktree> <name> <pgport>
# Checks one worktree: the leak guard and its tests, the dev script's helpers, the Gradle
# build (compile, every Kotlin test, dependency verification) against a throwaway Postgres
# on 127.0.0.1:<pgport> (0 = a random port), that every dependency (the native image's too,
# on GraalVM) is pinned by sha256,
# and the web's contract check, typecheck, Biome lint, build (with no local path in it) and
# unit tests. Prints one name=rc line per step and verify=<rc>.
# Logs go to a new temp dir, printed at the start. The Postgres password is random and
# never printed; the container is removed at the end.
set -u

JAVA=java@temurin-25.0.5+8.0.LTS
GRAALVM=java@graalvm-community-25.0.2
NODE=node@26
if [ -z "${ARCHIVE_UNDER_MISE:-}" ] && command -v mise > /dev/null; then
  ARCHIVE_UNDER_MISE=1 exec mise exec "$JAVA" "$NODE" -- bash "$0" "$@"
fi

if [ $# -ne 3 ]; then
  echo "usage: $0 <worktree> <name> <pgport>" >&2
  exit 2
fi
DIR=$(cd "$1" && pwd) || exit 2
NAME=$2
PGPORT=$3
case "$NAME" in *[!A-Za-z0-9_.-]* | "") echo "name must be [A-Za-z0-9_.-]+" >&2; exit 2 ;; esac
case "$PGPORT" in *[!0-9]* | "") echo "pgport must be a number (0 = random)" >&2; exit 2 ;; esac

LOGS=$(mktemp -d -t "archive-verify-$NAME.XXXXXX")
echo "logs=$LOGS"
cd "$DIR" || exit 2
overall=0
step() {
  echo "$1=$2"
  [ "$2" -eq 0 ] || overall=1
}

POSTGRES_IMAGE=postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73
# Where Biome's own binary doesn't run on the host, lint runs in this image instead.
LINT_IMAGE=debian:bookworm-slim@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e

bash scripts/check-no-leaks.sh . > "$LOGS/leaks.log" 2>&1
step leaks $?
bash scripts/check-no-leaks.test.sh > "$LOGS/leaks-tests.log" 2>&1
step leaks-tests $?
bash scripts/dev-lib.test.sh > "$LOGS/dev-lib-tests.log" 2>&1
step dev-lib-tests $?
bash scripts/check-web-build.test.sh > "$LOGS/web-paths-tests.log" 2>&1
step web-paths-tests $?

CONTAINER="archive-verify-$NAME-$$"
# Only docker gets the password; the tests get it in ARCHIVE_TEST_DATABASE_URL.
unset POSTGRES_PASSWORD
pg_password=$(openssl rand -hex 16)
if [ "$PGPORT" = 0 ]; then PUBLISH=127.0.0.1::5432; else PUBLISH=127.0.0.1:$PGPORT:5432; fi
cleanup() { docker stop "$CONTAINER" > /dev/null 2>&1; }
trap cleanup EXIT
pg=1
if POSTGRES_PASSWORD=$pg_password docker run --rm -d --name "$CONTAINER" -e POSTGRES_PASSWORD -p "$PUBLISH" "$POSTGRES_IMAGE" > "$LOGS/postgres.log" 2>&1; then
  for _ in $(seq 1 60); do
    if docker exec "$CONTAINER" pg_isready -h 127.0.0.1 -U postgres -q 2> /dev/null; then pg=0; break; fi
    sleep 1
  done
fi
step postgres $pg
if [ $pg -eq 0 ]; then
  HOSTPORT=$(docker port "$CONTAINER" 5432/tcp | grep -m1 '^127\.0\.0\.1:' | sed 's/.*://')
  export ARCHIVE_TEST_DATABASE_URL="postgres://postgres:$pg_password@127.0.0.1:$HOSTPORT/postgres"
fi

./gradlew --no-daemon build > "$LOGS/gradle.log" 2>&1
step gradle $?
find . -path '*/build/test-results/test/*.xml' -newer "$LOGS/leaks.log" -print0 2> /dev/null |
  xargs -0 -r grep -h -o 'tests="[0-9]*" skipped="[0-9]*" failures="[0-9]*" errors="[0-9]*"' |
  awk -F'"' '{t+=$2; s+=$4; f+=$6+$8} END {printf "  kotlin tests: %d run, %d skipped, %d failed\n", t, s, f}'
grep -E '^\S+ > .+ FAILED$' "$LOGS/gradle.log" | head -20

cleanup
trap - EXIT

# Signatures alone pass an artifact with no sha256; Gradle's dry run lists every artifact's
# sha256, so any difference is one that isn't pinned (docs/architecture.md, Dependencies).
# -Pnative takes in the native image's artifacts too, and needs GraalVM (mise's, or the java
# on PATH where there is no mise).
graalvm() { if command -v mise > /dev/null; then mise exec "$GRAALVM" -- "$@"; else "$@"; fi; }
rm -f gradle/verification-metadata.dryrun.xml
graalvm ./gradlew --no-daemon -q -Pnative --write-verification-metadata sha256 --dry-run help > "$LOGS/pins.log" 2>&1 &&
  cmp -s gradle/verification-metadata.dryrun.xml gradle/verification-metadata.xml
step pins $?
rm -f gradle/verification-metadata.dryrun.xml

if [ ! -d node_modules ]; then
  npm ci --no-audit > "$LOGS/npm-ci.log" 2>&1
  step web-install $?
fi
npm run -s contract:check > "$LOGS/contract.log" 2>&1
step contract $?
npm run -s typecheck > "$LOGS/typecheck.log" 2>&1
step typecheck $?
if node_modules/.bin/biome --version > /dev/null 2>&1; then
  node_modules/.bin/biome lint > "$LOGS/lint.log" 2>&1
else
  docker run --rm --network none -v "$DIR":/src:ro -w /src "$LINT_IMAGE" \
    node_modules/@biomejs/cli-linux-x64/biome lint > "$LOGS/lint.log" 2>&1
fi
step lint $?
npm run -s build > "$LOGS/web-build.log" 2>&1
step web-build $?
bash scripts/check-web-build.sh dist > "$LOGS/web-paths.log" 2>&1
step web-paths $?
npm test > "$LOGS/web-test.log" 2>&1
step web-test $?
grep -E '^ℹ (tests|pass|fail|skipped)' "$LOGS/web-test.log" | sed 's/^ℹ /  web tests: /'

echo "verify=$overall"
exit $overall
