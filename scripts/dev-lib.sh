# Helpers for scripts/dev.sh, kept apart so scripts/dev-lib.test.sh can test them.
# Plain bash 3.2: no wait -n, no mapfile, no associative arrays.

# read_env_file FILE: its KEY=VALUE lines into ENV_FILE ("KEY=VALUE" each). Nothing in the
# file is run or expanded; one pair of matching quotes around a value is dropped. Blank lines
# and # comments are skipped; any other line is skipped with a warning naming its number only.
read_env_file() {
  local file=$1 line key value n=0
  ENV_FILE=()
  while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    line=${line%$'\r'}
    case "$line" in "" | "#"*) continue ;; esac
    key=${line%%=*}
    if [ "$key" = "$line" ] || ! [[ $key =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
      echo "$file: line $n is not KEY=VALUE; skipped" >&2
      continue
    fi
    value=${line#*=}
    case "$value" in
      \"*\") value=${value#\"}; value=${value%\"} ;;
      \'*\') value=${value#\'}; value=${value%\'} ;;
    esac
    ENV_FILE+=("$key=$value")
  done < "$file"
}

# The api's secrets: the store and the web never get them, from .env or from the shell.
API_SECRETS=(ARCHIVE_GRANT_PRIVATE_KEY DATABASE_URL ARCHIVE_DEV_ACCOUNT ARCHIVE_OIDC_CLIENT_SECRET ARCHIVE_SESSION_SECRET)

is_api_secret() {
  local name
  for name in "${API_SECRETS[@]}"; do
    [ "$1" = "$name" ] && return 0
  done
  return 1
}

# split_env: ENV_FILE into what each process gets, leaving out names the shell already set
# (the shell wins, as with dotenv). API_ENV: all of it. STORE_ENV: none of the api's secrets.
# WEB_ENV: only the listen address, the ports and the store's URL.
split_env() {
  local pair key
  API_ENV=()
  STORE_ENV=()
  WEB_ENV=()
  for pair in ${ENV_FILE[@]+"${ENV_FILE[@]}"}; do
    key=${pair%%=*}
    printenv "$key" > /dev/null 2>&1 && continue
    API_ENV+=("$pair")
    is_api_secret "$key" || STORE_ENV+=("$pair")
    case "$key" in
      HOST | ARCHIVE_WEB_PORT | ARCHIVE_API_PORT | ARCHIVE_STORE_PORT | ARCHIVE_STORE_URL) WEB_ENV+=("$pair") ;;
    esac
  done
}

# web_mode [--preview]: WEB_MODE, what dev.sh serves on the web port: dev (Vite's dev server, which
# shows local paths, for this machine only) or, with --preview, preview (the built app). Anything
# else returns 2.
web_mode() {
  case "$#:${1:-}" in
    0:) WEB_MODE=dev ;;
    1:--preview) WEB_MODE=preview ;;
    *) return 2 ;;
  esac
}

# wait_first PID...: waits until one of them exits and returns its status.
wait_first() {
  local pid
  while :; do
    for pid in "$@"; do
      if ! kill -0 "$pid" 2> /dev/null; then
        wait "$pid"
        return
      fi
    done
    sleep 1
  done
}
