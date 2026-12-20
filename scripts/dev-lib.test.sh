#!/usr/bin/env bash
# Tests for scripts/dev-lib.sh (what scripts/dev.sh runs on): reading .env without running
# it, what each process gets, which web it serves, and waiting for the first of several
# processes on any bash.
set -uo pipefail

here=$(cd "$(dirname "$0")" && pwd)
# shellcheck source=scripts/dev-lib.sh
. "$here/dev-lib.sh"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0
count=0

expect() {
  count=$((count + 1))
  if [ "$2" = "$3" ]; then
    echo "ok: $1"
  else
    echo "FAIL: $1"
    echo "    expected: $3"
    echo "    got:      $2"
    failures=$((failures + 1))
  fi
}

joined() {
  local IFS='|'
  printf '%s' "$*"
}

# A key as people paste it, on one line with literal \n, unquoted. Put together here so this
# file holds no whole key header.
pem="-----BEGIN PRIVATE"" KEY-----\\nMC4CAQAwBQYDK2VwBCIEIA\\n-----END PRIVATE"" KEY-----"
marker="$work/ran"
cat > "$work/env" << EOF
# a comment

HOST=127.0.0.1
ARCHIVE_GRANT_PRIVATE_KEY=$pem
DATABASE_URL="postgres://<user>:<password>@127.0.0.1:5432/archive"
ARCHIVE_DEV_ACCOUNT='owner@example.com:owner'
ARCHIVE_OIDC_CLIENT_SECRET=<client secret>
ARCHIVE_SESSION_SECRET=<session secret>
ARCHIVE_STORE_URL=http://127.0.0.1:4302
ARCHIVE_STORE_DATA_DIR=\$(touch $marker)
not a pair secret-value
ARCHIVE_WEB_PORT=4300
EOF

warnings=$(read_env_file "$work/env" 2>&1 > /dev/null)
read_env_file "$work/env" 2> /dev/null
expect "every pair is read, quotes dropped, nothing expanded" "$(joined "${ENV_FILE[@]}")" \
  "HOST=127.0.0.1|ARCHIVE_GRANT_PRIVATE_KEY=$pem|DATABASE_URL=postgres://<user>:<password>@127.0.0.1:5432/archive|ARCHIVE_DEV_ACCOUNT=owner@example.com:owner|ARCHIVE_OIDC_CLIENT_SECRET=<client secret>|ARCHIVE_SESSION_SECRET=<session secret>|ARCHIVE_STORE_URL=http://127.0.0.1:4302|ARCHIVE_STORE_DATA_DIR=\$(touch $marker)|ARCHIVE_WEB_PORT=4300"
expect "nothing in the file runs" "$([ -e "$marker" ] && echo ran || echo none)" "none"
expect "a line that isn't a pair is named by number, never by its text" "$warnings" "$work/env: line 11 is not KEY=VALUE; skipped"

unset HOST ARCHIVE_WEB_PORT
split_env
expect "the api gets everything" "${#API_ENV[@]}" "9"
expect "the store never gets the api's secrets" "$(joined "${STORE_ENV[@]}")" \
  "HOST=127.0.0.1|ARCHIVE_STORE_URL=http://127.0.0.1:4302|ARCHIVE_STORE_DATA_DIR=\$(touch $marker)|ARCHIVE_WEB_PORT=4300"
expect "the web gets only the address, ports and the store's URL" "$(joined "${WEB_ENV[@]}")" \
  "HOST=127.0.0.1|ARCHIVE_STORE_URL=http://127.0.0.1:4302|ARCHIVE_WEB_PORT=4300"

export ARCHIVE_WEB_PORT=4400
split_env
expect "the shell's own value wins over .env" "$(joined "${WEB_ENV[@]}")" "HOST=127.0.0.1|ARCHIVE_STORE_URL=http://127.0.0.1:4302"
unset ARCHIVE_WEB_PORT

web_mode
expect "with no argument the web is the dev server" "$WEB_MODE" "dev"
web_mode --preview
expect "--preview serves the built app" "$WEB_MODE" "preview"
web_mode --other
expect "anything else is a usage error" "$?" "2"
web_mode --preview extra
expect "and so is more than one argument" "$?" "2"

sleep 30 &
long=$!
(sleep 1; exit 3) &
short=$!
started=$SECONDS
wait_first "$long" "$short"
status=$?
kill "$long" 2> /dev/null
wait "$long" 2> /dev/null
expect "wait_first returns the first exit's status" "$status" "3"
expect "wait_first returns once the first one exits" "$([ $((SECONDS - started)) -lt 10 ] && echo soon || echo late)" "soon"

echo "dev-lib tests: $count run, $failures failed (bash $BASH_VERSION)"
[ $failures -eq 0 ]
