#!/usr/bin/env bash
# Usage: scripts/check-web-build.sh [dist-dir]
# Fails when the built web app (dist by default) holds an absolute path of this machine: this
# checkout (and its main clone), the home and temp dirs and their top folders, read here at run
# time, or the marks of one anywhere (Vite's /@fs/ URLs, file:// URLs, Windows drive paths, home
# and temp folders). The dev server shows such paths by design; the built app, which previews
# and deploys serve, must have none. Prints the file and the rule, never the matched text.
set -uo pipefail
export LC_ALL=C

dist=${1:-dist}
[ -d "$dist" ] || { echo "no built app at $dist; run npm run build first" >&2; exit 2; }
repo=$(cd "$(dirname "$0")/.." && pwd)

dirs=()
add_dir() {
  local dir=${1%/}
  [ ${#dir} -ge 2 ] && dirs+=("$dir")
  local top=${dir#/}
  top=${top%%/*}
  case "$top" in
    "" | ? | ?? | usr | bin | sbin | etc | dev | proc | sys | lib | lib32 | lib64 | var | run | boot | nix | snap) ;;
    *) dirs+=("/$top/") ;;
  esac
}
for dir in "$repo" "$(cd "$repo" && pwd -P)" "${HOME:-}" "${TMPDIR:-}" "$(cd "${TMPDIR:-/tmp}" 2> /dev/null && pwd -P)"; do
  [ -n "$dir" ] && add_dir "$dir"
done
common=$(git -C "$repo" rev-parse --path-format=absolute --git-common-dir 2> /dev/null)
[ -n "$common" ] && add_dir "$(dirname "$common")"

files=()
while IFS= read -r -d '' f; do files+=("$f"); done < <(find "$dist" -type f -print0)
[ ${#files[@]} -gt 0 ] || { echo "the built app at $dist is empty" >&2; exit 2; }

found=0
# scan <rule> <grep flags and pattern...>: every built file that matches, as "file: rule".
scan() {
  local rule=$1 file
  shift
  while IFS= read -r file; do
    printf '%s: %s\n' "${file#"$dist"/}" "$rule"
    found=1
  done < <(grep -a -l "$@" -- "${files[@]}")
}
for dir in "${dirs[@]}"; do
  scan "a path on this machine" -F -e "$dir"
done
scan "a dev server file URL" -F -e '/@fs/'
scan "a file URL" -i -F -e 'file:/'
scan "a Windows drive path" -E -e '(^|[^A-Za-z0-9])[A-Za-z]:\\{1,2}[A-Za-z0-9._ -]+\\' -e '(^|[^A-Za-z0-9])[A-Za-z]:/(Users|Windows|ProgramData|Program Files)/'
scan "a home, temp or mount path" -E \
  -e '(^|[^A-Za-z0-9_.~$-])/(home|Users|root|tmp|private/var|private/tmp|var/folders|mnt|media|srv|opt|Volumes)/[A-Za-z0-9._-]'
scan "a Windows home or temp path" -i -E -e '(^|[^A-Za-z0-9])\\(Users|ProgramData|Windows\\Temp)\\'

if [ $found -ne 0 ]; then
  echo "check-web-build: the built app holds the local paths above" >&2
  exit 1
fi
echo "check-web-build: clean (${#files[@]} files)"
