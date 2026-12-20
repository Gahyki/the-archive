#!/usr/bin/env bash
# Usage: scripts/grant-keys.sh [--write | --shell]
# Makes a new Ed25519 key pair for grants: ARCHIVE_GRANT_PRIVATE_KEY for the api and
# ARCHIVE_GRANT_PUBLIC_KEY for the store, each on one line with literal \n. Prints them as
# .env lines; --shell prints export lines; --write puts them in ./.env at the repo's root,
# replacing old ones (the file ends up mode 600). On the owner's PC the store's .env gets
# only the public key.
set -euo pipefail

JAVA=java@temurin-25.0.5+8.0.LTS
if [ -z "${ARCHIVE_UNDER_MISE:-}" ] && command -v mise > /dev/null; then
  ARCHIVE_UNDER_MISE=1 exec mise exec "$JAVA" -- bash "$0" "$@"
fi

for arg in "$@"; do
  case "$arg" in
    --write | --shell) ;;
    *) echo "usage: $0 [--write | --shell]" >&2; exit 2 ;;
  esac
done

cd "$(dirname "$0")/.."
if [ $# -gt 0 ]; then
  exec ./gradlew --no-daemon -q :grant:grantKeys --args="$*"
fi
exec ./gradlew --no-daemon -q :grant:grantKeys
