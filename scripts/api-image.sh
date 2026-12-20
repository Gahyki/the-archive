#!/usr/bin/env bash
# Usage: scripts/api-image.sh <name> <port>
# Builds the api's native image (api/Dockerfile) and checks it starts: a throwaway Postgres on a
# private Docker network, and the api in that container's network, so it reaches Postgres on
# loopback (off loopback the api needs TLS, which this Postgres has none of), with HOST=0.0.0.0.
# Only the api's port is published, on 127.0.0.1:<port>. /api/health must answer
# {"status":"ok"}, and /api/me must refuse (local sign-in never works off loopback). The containers
# and the network are removed at the end, and the image archive-api-<name> is kept for the next
# run; the password is random and never printed. Prints image=rc.
set -u

if [ $# -ne 2 ]; then
  echo "usage: $0 <name> <port>" >&2
  exit 2
fi
NAME=$1
PORT=$2
case "$NAME" in *[!a-z0-9_.-]* | "") echo "name must be [a-z0-9_.-]+" >&2; exit 2 ;; esac
case "$PORT" in *[!0-9]* | "") echo "port must be a number" >&2; exit 2 ;; esac

POSTGRES_IMAGE=postgres:17-alpine@sha256:f9cf3e1f0066f0eb0c48707d864f0ac5941e9ff454a072077d97a4d278d07d73
IMAGE="archive-api-$NAME"
NETWORK="archive-api-$NAME-$$"
DB="archive-api-$NAME-db-$$"
API="archive-api-$NAME-api-$$"
cd "$(dirname "$0")/.." || exit 2
cleanup() {
  docker rm -f "$API" "$DB" > /dev/null 2>&1
  docker network rm "$NETWORK" > /dev/null 2>&1
}
trap cleanup EXIT

rc=1
POSTGRES_PASSWORD=$(openssl rand -hex 16)
export POSTGRES_PASSWORD
if docker build -q -f api/Dockerfile -t "$IMAGE" . > /dev/null &&
  docker network create "$NETWORK" > /dev/null &&
  docker run --rm -d --name "$DB" --network "$NETWORK" -p "127.0.0.1:$PORT:8080" -e POSTGRES_PASSWORD "$POSTGRES_IMAGE" > /dev/null; then
  for _ in $(seq 1 60); do
    docker exec "$DB" pg_isready -h 127.0.0.1 -U postgres -q 2> /dev/null && break
    sleep 1
  done
  DATABASE_URL="postgres://postgres:$POSTGRES_PASSWORD@127.0.0.1:5432/postgres?sslmode=disable" docker run -d --name "$API" \
    --network "container:$DB" -e HOST=0.0.0.0 -e DATABASE_URL -e ARCHIVE_DEV_ACCOUNT=owner@example.com:owner "$IMAGE" > /dev/null
  for _ in $(seq 1 30); do
    curl -fsS "http://127.0.0.1:$PORT/api/health" > /dev/null 2>&1 && break
    sleep 1
  done
  health=$(curl -sS "http://127.0.0.1:$PORT/api/health" 2> /dev/null)
  me=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/api/me")
  echo "health=$health me=$me"
  if [ "$health" = '{"status":"ok"}' ] && [ "$me" = 401 ]; then
    rc=0
  else
    docker logs "$API" 2>&1 | tail -n 40
  fi
fi
echo "image=$rc"
exit $rc
