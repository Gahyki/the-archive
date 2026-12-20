#!/usr/bin/env bash
# Usage: scripts/contract-types.sh [--check]
# Generates the web's types from the specs: openapi/api.yaml -> web/src/contract/api.gen.ts and
# openapi/store.yaml -> web/src/contract/store.gen.ts. --check regenerates into a temp dir and
# fails when the committed files differ.
set -euo pipefail

cd "$(dirname "$0")/.."
tool=tools/contract-gen
if [ ! -x "$tool/node_modules/.bin/openapi-typescript" ]; then
  npm ci --prefix "$tool" --no-audit --no-fund > /dev/null
fi

out=web/src/contract
if [ "${1:-}" = "--check" ]; then
  out=$(mktemp -d)
  trap 'rm -rf "$out"' EXIT
fi

for spec in api store; do
  "$tool/node_modules/.bin/openapi-typescript" "openapi/$spec.yaml" --output "$out/$spec.gen.ts" > /dev/null
done

if [ "${1:-}" = "--check" ]; then
  status=0
  for spec in api store; do
    if ! diff -u "web/src/contract/$spec.gen.ts" "$out/$spec.gen.ts" > /dev/null; then
      echo "web/src/contract/$spec.gen.ts is out of date: run npm run contract" >&2
      status=1
    fi
  done
  exit $status
fi
