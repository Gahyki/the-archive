#!/usr/bin/env bash
# Usage: scripts/dev.sh [--preview]
# Runs the store, the api and the web app locally from .env (see .env.example), all on
# 127.0.0.1 unless HOST says otherwise. The api needs DATABASE_URL (a local Postgres).
# .env is read as KEY=VALUE lines, never run. The store and the web never get the api's
# secrets. Ctrl-C stops all three; so does any one of them stopping.
# The web is Vite's dev server, which shows local paths; with --preview it is the built app
# instead (vite build, checked for local paths, then vite preview), on the same port and proxy.
set -euo pipefail

JAVA=java@temurin-25.0.5+8.0.LTS
NODE=node@26
if [ -z "${ARCHIVE_UNDER_MISE:-}" ] && command -v mise > /dev/null; then
  ARCHIVE_UNDER_MISE=1 exec mise exec "$JAVA" "$NODE" -- bash "$0" "$@"
fi

cd "$(dirname "$0")/.."
# shellcheck source=scripts/dev-lib.sh
. scripts/dev-lib.sh
web_mode "$@" || { echo "usage: $0 [--preview]" >&2; exit 2; }
ENV_FILE=()
[ -f .env ] && read_env_file .env
split_env
drop=()
for name in "${API_SECRETS[@]}"; do drop+=(-u "$name"); done

./gradlew --no-daemon -q :api:bootJar :store:bootJar
web=(npx vite)
if [ "$WEB_MODE" = preview ]; then
  env "${drop[@]}" ${WEB_ENV[@]+"${WEB_ENV[@]}"} npx vite build
  bash scripts/check-web-build.sh dist
  web=(npx vite preview)
fi
pids=()
trap 'kill ${pids[@]+"${pids[@]}"} 2> /dev/null; wait' EXIT INT TERM
env "${drop[@]}" ${STORE_ENV[@]+"${STORE_ENV[@]}"} java -jar store/build/libs/archive-store.jar &
pids+=($!)
env ${API_ENV[@]+"${API_ENV[@]}"} java -jar api/build/libs/archive-api.jar &
pids+=($!)
env "${drop[@]}" ${WEB_ENV[@]+"${WEB_ENV[@]}"} "${web[@]}" &
pids+=($!)
wait_first "${pids[@]}"
