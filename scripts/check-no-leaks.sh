#!/usr/bin/env bash
# Usage: scripts/check-no-leaks.sh [repo-dir]
# Fails when the repo names anything about a real machine: home, temp or mount paths, drive
# letters, disk devices and ids (Unix and Windows spellings), IP and MAC addresses, default
# machine names, internal hosts or registries, this machine's own user, host and domain
# names, path roots and leak patterns, disk and OS setup words, or a secret. It reads tracked
# files and files about to be added (text and binary), file names, every commit message,
# author and committer, every tag's name, tagger and message, and every older version of
# every file that a commit reachable from HEAD holds, since a push publishes them all. Every
# binary file must also be pinned by sha256 in scripts/binary-files.sha256. Prints where and
# the rule, never the matched text, so a secret doesn't end up in a log. See
# docs/architecture.md, Leak guard.
set -uo pipefail
export LC_ALL=C

repo=${1:-.}
cd "$repo" || exit 2
git rev-parse --is-inside-work-tree > /dev/null 2>&1 || { echo "not a git repo: $repo" >&2; exit 2; }

# This script and its test hold the patterns, so only this machine's own names are looked for
# in them; the keyring is key material, not text.
own='^(scripts/check-no-leaks\.sh|scripts/check-no-leaks\.test\.sh)$'
skip='^gradle/verification-keyring\.keys$'
pins=scripts/binary-files.sha256

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
findings="$work/findings"
: > "$findings"

files=()
own_files=()
links=()
: > "$work/names"
while IFS= read -r -d '' f; do
  case "$f" in
    *[[:cntrl:]]*)
      echo "a file name: control character" >> "$findings"
      continue
      ;;
  esac
  printf '%s\n' "$f" >> "$work/names"
  [[ $f =~ $skip ]] && continue
  # A link's own text is what git stores and a push publishes; it is read as text, never followed.
  if [ -L "$f" ]; then
    mkdir -p "$work/links/$(dirname -- "$f")"
    readlink -- "$f" > "$work/links/$f"
    links+=("$f")
    continue
  fi
  [ -f "$f" ] || continue
  if [[ $f =~ $own ]]; then own_files+=("$f"); else files+=("$f"); fi
done < <(git ls-files -z --cached --others --exclude-standard)

# kind|rule|extended regex. kind: t text only, b binary only, a both; a trailing i ignores case.
# Binary files get only patterns long enough not to turn up by chance in compressed bytes.
rules=(
  "a|home, temp or mount path|(^|[^A-Za-z0-9_.~\$-]|\\.\\.)/(home|Users|tmp|mnt|media|root|srv|opt|data|var/lib|var/tmp|private/var|private/tmp|var/folders|run/media|run/user|Volumes)/"
  "ai|home or temp path|(^|[^A-Za-z0-9_.~\$-]|\\.\\.)\\\\+(Users|home|ProgramData|Documents and Settings|Windows\\\\+Temp|Temp|tmp)\\\\+[A-Za-z0-9]"
  "t|home-relative path|(^|[^A-Za-z0-9_.~\$/-])~[\\\\/][A-Za-z0-9._-]"
  "b|home-relative path|(^|[^A-Za-z0-9_.~\$/-])~[\\\\/][A-Za-z0-9._-]{3,}[\\\\/]"
  "t|Windows drive path|(^|[^A-Za-z0-9])[A-Za-z]:\\\\|(^|[^A-Za-z0-9])[A-Za-z]:/[A-Za-z]"
  "b|Windows drive path|(^|[^A-Za-z0-9])[A-Za-z]:[\\\\/][A-Za-z0-9 ._-]{3,}[\\\\/]"
  "t|Windows drive path|(^|[^A-Za-z0-9_.~\$-])/[A-Za-z]/[A-Za-z0-9._-]"
  "b|Windows drive path|(^|[^A-Za-z0-9_.~\$-])/[A-Za-z]/[A-Za-z0-9 ._-]{3,}/"
  "a|Windows drive path|/cygdrive/"
  "ti|Windows drive letter|(^|[^A-Za-z0-9])[A-Za-z]: ?drive\\b|\\bdrive [A-Za-z]:([^A-Za-z0-9/\\\\]|$)"
  "t|Windows drive letter|\\b[C-HJ-Z] drive\\b|\\bdrive [C-HJ-Z]\\b"
  "a|network share path|(^|[^\\\\])\\\\\\\\[A-Za-z0-9][A-Za-z0-9.\$_-]*\\\\[A-Za-z0-9\$]"
  "a|disk device|/dev/(sd[a-z]|hd[a-z]|xvd[a-z]|vd[a-z]|nvme[0-9]|mmcblk[0-9]|disk[0-9]|disk/by-|mapper/)|(^|[^A-Za-z0-9])nvme[0-9]+n[0-9]+"
  "ai|Windows device or volume path|\\\\\\\\[.?]\\\\([A-Za-z]:|PhysicalDrive[0-9]|Volume\\{|GLOBALROOT|UNC\\\\|Harddisk|CdRom[0-9])|\\\\Device\\\\(Harddisk|CdRom|Mup\\\\)"
  "t|disk id|\\b(PART)?UUID=[\"']?[0-9A-Fa-f]{4}"
  "ti|disk id|\\bvolume serial number( is)?[ :]+[0-9a-f]{4}-[0-9a-f]{4}\\b|\\bdisk (id|signature)[ :=]+(0x)?\\{?[0-9a-f]{8}"
  "a|private key|-----BEGIN ([A-Z]+ )?PRIVATE KEY-----"
  "a|token|AKIA[0-9A-Z]{16}|gh[pousr]_[A-Za-z0-9]{36}|github_pat_[A-Za-z0-9_]{20,}|xox[abprs]-[A-Za-z0-9-]{10,}|sk-[A-Za-z0-9]{32,}"
  "a|internal host or registry|\\.corp\\b|corp\\.|artifactory|jfrog|nexus\\."
  "a|private network host name|\\.(lan|internal|localdomain|home\\.arpa)\\b|\\b[a-z0-9-]+\\.local\\b"
  "t|default machine name|\\b(DESKTOP|LAPTOP)-[A-Z0-9]{7}\\b|\\b[A-Za-z0-9]+-(MacBook|MacBook-Pro|MacBook-Air|iMac|Mac-mini|Mac-Studio|Mac-Pro)\\b"
  "ai|IPv6 local address|(^|[^0-9a-f:])fe80::|(^|[^0-9a-f:])f[cd][0-9a-f]{2}:[0-9a-f]{0,4}:"
  "ti|MAC address|(^|[^0-9a-f:-])([0-9a-f]{2}[:-]){5}[0-9a-f]{2}([^0-9a-f:-]|$)"
  "ti|disk or OS setup|\\b(wsl2?|hyper-?v|vmware|virtualbox|qemu|vhdx?|vmdk|qcow2|ntfs|ext4|btrfs|zfs|exfat|fat32|apfs|virtual disk|systemd|systemctl|journalctl|launchd|launchctl)\\b"
  "b|encoder version|Lav[fc][0-9]{2}\\.[0-9]+\\.[0-9]+|x26[45] - core [0-9]+|x265 \\(build [0-9]+\\)"
)

# Reads grep --null output turned into "file<TAB>line:match" and prints "file:line: rule".
report() {
  local rule=$1 file rest
  while IFS=$'\t' read -r file rest; do
    printf '%s:%s: %s\n' "$file" "${rest%%:*}" "$rule"
  done
}

# matches <grep flags...> -- <pattern> <files...>: every match as "file<TAB>line:match".
matches() {
  grep -a -n -H --null -o "$@" 2> /dev/null | tr '\0' '\t'
}

me_user=${USER:-$(id -un 2> /dev/null || true)}
host_names=()
for name in "$(hostname 2> /dev/null || true)" "$(hostname -f 2> /dev/null || true)"; do
  for candidate in "$name" "${name%%.*}"; do
    if [ ${#candidate} -ge 4 ] && [ "$candidate" != localhost ]; then
      host_names+=("$candidate")
    fi
  done
done
# This machine's DNS domains (its full name's and the resolver's search list), each down to
# its last two labels: a repo that names them names the network it was built on.
domain_names=()
domains=$(hostname -f 2> /dev/null | sed -n 's/^[^.]*\.//p'; [ -r /etc/resolv.conf ] && sed -n -E 's/^(search|domain)[[:space:]]+//p' /etc/resolv.conf)
for domain in $domains; do
  domain=${domain%.}
  while [[ $domain == *.* ]]; do
    case "$domain" in
      localdomain | *.localdomain | home.arpa | *.home.arpa | example.com | example.net | example.org) ;;
      *) domain_names+=("$domain") ;;
    esac
    rest=${domain#*.}
    [[ $rest == *.* ]] || break
    domain=$rest
  done
done
# The top folder of this machine's home, temp dir and this clone, where it isn't one every
# system has: "/<it>/" at the start of a path in the repo names where it was built. In a linked
# worktree, git's common dir is in the main clone (git prints it with links resolved).
common=$(git rev-parse --path-format=absolute --git-common-dir 2> /dev/null)
root_names=()
for dir in "${HOME:-}" "$(cd "${HOME:-/}" 2> /dev/null && pwd -P)" "${TMPDIR:-}" "$(pwd -P)" "$common"; do
  top=${dir#/}
  top=${top%%/*}
  case "$top" in
    "" | ? | ?? | usr | bin | sbin | etc | dev | proc | sys | lib | lib32 | lib64 | libx32 | var | run | boot | nix | snap) ;;
    *) root_names+=("$top") ;;
  esac
done

# Patterns only this machine should know (its network's hosts and registries, its setup), kept
# out of the repo: one extended regex per line in $ARCHIVE_LEAK_PATTERNS, by default leak-patterns
# in this clone's git dir. Blank lines and lines starting with # are skipped, a CR or blanks at a
# line's end are dropped (a file saved on Windows), and matching ignores case. The file must not be
# one a commit could take: outside the work tree, or ignored there.
local_patterns=${ARCHIVE_LEAK_PATTERNS:-$common/leak-patterns}
if [ -r "$local_patterns" ]; then
  tr -d '\r' < "$local_patterns" | sed 's/[[:space:]]*$//' | grep -v -E '^[[:space:]]*(#|$)' > "$work/local-patterns"
  grep -E -f "$work/local-patterns" < /dev/null > /dev/null 2>&1
  [ $? -le 1 ] || echo "this machine's leak patterns: a line that isn't an extended regex" >> "$findings"
  tree=$(cd "$(git rev-parse --show-toplevel 2> /dev/null)" 2> /dev/null && pwd -P)
  git_dir=$(cd "$(git rev-parse --absolute-git-dir 2> /dev/null)" 2> /dev/null && pwd -P)
  common_dir=$(cd "$common" 2> /dev/null && pwd -P)
  at=$(cd "$(dirname -- "$local_patterns")" 2> /dev/null && pwd -P)/$(basename -- "$local_patterns")
  case "$at" in
    "$git_dir"/* | "$common_dir"/*) ;;
    "$tree"/*)
      git check-ignore -q -- "${at#"$tree"/}" 2> /dev/null ||
        echo "this machine's leak patterns: the file is in the work tree and not ignored, so a commit could take it" >> "$findings"
      ;;
  esac
fi

# scan_rules t|b <files...>: the repo's rules for that kind of file, printed as "file:line: rule".
scan_rules() {
  local mode=$1 entry kind rest rule pattern flags
  shift
  [ $# -gt 0 ] || return 0
  for entry in "${rules[@]}"; do
    kind=${entry%%|*}
    rest=${entry#*|}
    rule=${rest%%|*}
    pattern=${rest#*|}
    case "$kind" in a* | "$mode"*) ;; *) continue ;; esac
    flags=-E
    case "$kind" in *i) flags=-iE ;; esac
    matches "$flags" -e "$pattern" -- "$@" | report "$rule"
  done

  # IPv4: each run of digits and dots on its own; only loopback, 0.0.0.0 and the
  # documentation ranges (192.0.2.x, 198.51.100.x, 203.0.113.x) are allowed.
  matches -E -e '[0-9.]*[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}[0-9.]*' -- "$@" |
    sed -E -e $'s/(\t[0-9]+:)\\.+/\\1/' -e 's/\.+$//' |
    grep -E $'\t[0-9]+:([0-9]{1,3}\\.){3}[0-9]{1,3}$' |
    grep -v -E $'\t[0-9]+:(127\\.[0-9]+\\.[0-9]+\\.[0-9]+|0\\.0\\.0\\.0|192\\.0\\.2\\.[0-9]+|198\\.51\\.100\\.[0-9]+|203\\.0\\.113\\.[0-9]+)$' |
    report "IP address"

  # Global IPv6 (2000::/3) with "::" or all eight groups; the documentation range 2001:db8::/32 is allowed.
  matches -iE -e '[0-9a-f:]*[23][0-9a-f]{3}:[0-9a-f:]*' -- "$@" |
    grep -i -E $'\t[0-9]+:[23][0-9a-f]{3}:' |
    grep -i -E $'\t[0-9]+:([^\t]*::|([0-9a-f]*:){7})' |
    grep -v -i -E $'\t[0-9]+:2001:0?db8:' |
    report "IP address"

  # Credentials in URLs: a placeholder (<password>, $VAR, {var}), a test value with "fake" in
  # it, or a port then a path (host:4873/@scope) is fine.
  matches -iE -e "[a-z][a-z0-9+.-]*://[^/:@[:space:]\"'<>]+:[^@[:space:]\"'<>]+@" -- "$@" |
    grep -v -E $'\t[0-9]+:[^\t]*://[^:]+:(\\$|<|\\{|[0-9]+/|[^@]*fake)' |
    report "password in a URL"

  # Packages come only from the public npm registry: a lockfile or .npmrc naming another one
  # names a private network.
  matches -E -e '"resolved": *"[A-Za-z][A-Za-z0-9+.-]*://[^"]*|^(@[^:=[:space:]]+:)?registry *= *[^[:space:]]+' -- "$@" |
    grep -v -E $'\t[0-9]+:("resolved": *"|(@[^:=]+:)?registry *= *)https://registry\\.npmjs\\.org(/|$)' |
    report "a package registry other than the public npm one"

  scan_machine "$@"
}

# scan_machine <files...>: this machine's own names, read here and never written down.
scan_machine() {
  [ $# -gt 0 ] || return 0
  if [ ${#me_user} -ge 3 ]; then
    matches -F -e "/$me_user/" -e "\\$me_user\\" -e "$me_user@" -- "$@" | report "this machine's user name"
  fi
  local name
  for name in ${host_names[@]+"${host_names[@]}"}; do
    matches -i -F -e "$name" -- "$@" | report "this machine's host name"
  done
  for name in ${domain_names[@]+"${domain_names[@]}"}; do
    matches -i -F -e "$name" -- "$@" | report "this machine's domain name"
  done
  for name in ${root_names[@]+"${root_names[@]}"}; do
    matches -E -e "(^|[^A-Za-z0-9_.~\$-]|\\.\\.)/$(printf '%s' "$name" | sed 's/[][\\.*^$+?(){}|]/\\&/g')/" -- "$@" |
      report "this machine's path root"
  done
  if [ -s "$work/local-patterns" ]; then
    matches -iE -f "$work/local-patterns" -- "$@" | report "this machine's own leak patterns"
  fi
}

# scan_emails <files...>: an email address outside the reserved example names (example.com, .net
# and .org, and names under .example, .test, .invalid and .localhost) can be a real person's.
# Kotlin's this@Name.member and super@Name.member aren't addresses.
scan_emails() {
  [ $# -gt 0 ] || return 0
  matches -E -e '[A-Za-z0-9._%+-]+@[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*\.[A-Za-z]{2,}' -- "$@" |
    grep -v -E $'\t[0-9]+:(this|super)@' |
    grep -v -i -E $'@(([^\t@]*\\.)?example\\.(com|net|org)|[^\t@]*\\.(example|test|invalid|localhost))$' |
    report "an email address outside the reserved example names"
}

# split <files...>: sets text and binary (an empty file counts as text).
split() {
  text=()
  binary=()
  [ $# -gt 0 ] || return 0
  local f b is_binary found=()
  while IFS= read -r -d '' f; do
    [ -s "$f" ] && found+=("$f")
  done < <(grep -I -L --null -e '' -- "$@" 2> /dev/null)
  for f in "$@"; do
    is_binary=0
    for b in ${found[@]+"${found[@]}"}; do
      [ "$f" = "$b" ] && { is_binary=1; break; }
    done
    if [ $is_binary -eq 1 ]; then binary+=("$f"); else text+=("$f"); fi
  done
}

split ${files[@]+"${files[@]}"}
scan_rules t ${text[@]+"${text[@]}"} >> "$findings"
scan_emails ${text[@]+"${text[@]}"} >> "$findings"
scan_rules b ${binary[@]+"${binary[@]}"} >> "$findings"
scan_machine ${own_files[@]+"${own_files[@]}"} >> "$findings"
if [ ${#links[@]} -gt 0 ]; then
  (cd "$work/links" && scan_rules t "${links[@]}" && scan_emails "${links[@]}") >> "$findings"
fi

# Every binary file is pinned, so a photo or video with something in its metadata is looked at
# before it goes in, and can't change unnoticed.
sha256_of() {
  if command -v sha256sum > /dev/null 2>&1; then sha256sum < "$1"; else shasum -a 256 < "$1"; fi | cut -d' ' -f1
}
pinned_hash() {
  local path=$1 line
  [ -f "$pins" ] || return 0
  while IFS= read -r line; do
    [ "${line#*  }" = "$path" ] && { printf '%s\n' "${line%%  *}"; return 0; }
  done < "$pins"
}
for f in ${binary[@]+"${binary[@]}"}; do
  expected=$(pinned_hash "$f")
  if [ -z "$expected" ]; then
    printf '%s: binary file not pinned in %s\n' "$f" "$pins" >> "$findings"
  elif [ "$(sha256_of "$f")" != "$expected" ]; then
    printf '%s: binary file differs from its pin in %s\n' "$f" "$pins" >> "$findings"
  fi
done
if [ -f "$pins" ]; then
  n=0
  while IFS= read -r line; do
    n=$((n + 1))
    path=${line#*  }
    found=0
    for b in ${binary[@]+"${binary[@]}"}; do
      [ "$b" = "$path" ] && { found=1; break; }
    done
    [ $found -eq 1 ] || printf '%s:%s: pin for a file that is not a binary file here\n' "$pins" "$n" >> "$findings"
  done < "$pins"
fi

# Files that must never be in the repo.
printf '%s\n' ${files[@]+"${files[@]}"} ${links[@]+"${links[@]}"} |
  grep -E '(^|/)(\.env(\..*)?|id_rsa|id_ed25519|[^/]*\.pem|[^/]*\.p12|[^/]*\.pfx|[^/]*\.key)$' |
  grep -v -E '(^|/)\.env\.example$' |
  while IFS= read -r f; do printf '%s: secret file\n' "$f" >> "$findings"; done

# Older versions: every file a commit reachable from HEAD holds, except those the same as a file
# read above, with the same rules (this machine's names only for the guard's own files). A fix
# in HEAD doesn't hide an earlier leak, since pushing the branch publishes every commit.
mkdir "$work/history"
history=0
if git rev-parse -q --verify HEAD > /dev/null 2>&1; then
  { git diff --name-only -z 2> /dev/null | tr '\0' '\n'; } > "$work/changed"
  git ls-files -s -z 2> /dev/null | tr '\0' '\n' | while IFS= read -r entry; do
    path=${entry#*$'\t'}
    grep -q -x -F -e "$path" "$work/changed" || { printf '%s\n' "$entry" | cut -d' ' -f2; }
  done > "$work/current"
  git rev-list --objects HEAD 2> /dev/null |
    git cat-file --batch-check='%(objecttype) %(objectname) %(rest)' |
    sed -n 's/^blob //p' > "$work/reachable"
  : > "$work/history-map"
  while IFS= read -r entry; do
    oid=${entry%% *}
    path=${entry#* }
    [ "$path" = "$entry" ] && path=
    case "$path" in *[[:cntrl:]]*) path="(a name with a control character)" ;; esac
    [ -n "$path" ] && printf '%s\n' "$path" >> "$work/names"
    grep -q -x -F -e "$oid" "$work/current" && continue
    [ -e "$work/history/$oid" ] && continue
    [[ $path =~ $skip ]] && continue
    git cat-file blob "$oid" > "$work/history/$oid" 2> /dev/null || continue
    printf '%s\t%s\n' "$oid" "$path" >> "$work/history-map"
    history=$((history + 1))
  done < "$work/reachable"
  (
    cd "$work/history" || exit 0
    old=()
    old_own=()
    while IFS=$'\t' read -r oid path; do
      if [[ $path =~ $own ]]; then old_own+=("$oid"); else old+=("$oid"); fi
    done < "$work/history-map"
    split ${old[@]+"${old[@]}"}
    scan_rules t ${text[@]+"${text[@]}"}
    scan_rules b ${binary[@]+"${binary[@]}"}
    scan_machine ${old_own[@]+"${old_own[@]}"}
  ) | awk -F'\t' 'NR == FNR { path[$1] = $2; next }
      { split($0, at, ":"); oid = at[1]; sub(/^[^:]*:/, ""); printf "%s (an older version, blob %s):%s\n", path[oid], substr(oid, 1, 12), $0 }' \
    "$work/history-map" - >> "$findings"
fi

# File names, those in older commits included, every commit message, author and committer
# reachable from HEAD, and every tag's name, tagger and message get the same rules as text.
sort -u "$work/names" -o "$work/names"
(cd "$work" && scan_rules t names) > "$work/name-findings"
sed 's/^names:[0-9]*:/a file name:/' "$work/name-findings" >> "$findings"
sed -n 's/^names:\([0-9]*\):.*/\1/p' "$work/name-findings" | sort -un | while IFS= read -r n; do
  sed -n "${n}p" "$work/names"
done > "$work/bad-names"
mkdir "$work/messages"
while IFS= read -r -d '' record; do
  record=${record#$'\n'}
  sha=${record%%$'\n'*}
  printf '%s\n' "${record#*$'\n'}" > "$work/messages/$sha"
done < <(git log --format='%H%n%B%x00' HEAD 2> /dev/null)
(
  cd "$work/messages" || exit 0
  set -- *
  [ -e "$1" ] && scan_rules t "$@"
) | sed -E 's/^([0-9a-f]{12})[0-9a-f]*:([0-9]+):/commit \1 message line \2:/' >> "$findings"
mkdir "$work/identities" "$work/tags"
while IFS= read -r -d '' record; do
  record=${record#$'\n'}
  printf '%s\n' "${record#*$'\n'}" > "$work/identities/${record%%$'\n'*}"
done < <(git log --format='%H%n%an%n%ae%n%cn%n%ce%x00' HEAD 2> /dev/null)
n=0
while IFS= read -r -d '' record; do
  record=${record#$'\n'}
  n=$((n + 1))
  printf '%s\n' "${record#*$'\n'}" > "$work/tags/${record%%$'\n'*}.$n"
done < <(git for-each-ref --format='%(objectname)%0a%(refname:short)%0a%(taggername)%0a%(taggeremail)%0a%(contents)%00' refs/tags 2> /dev/null)
for kind in identities tags; do
  (
    cd "$work/$kind" || exit 0
    set -- *
    [ -e "$1" ] && scan_rules t "$@"
  ) | awk -F: -v kind="$kind" '{
      split("author name,author email,committer name,committer email", commit, ",")
      split("name,tagger name,tagger email", tag, ",")
      where = kind == "identities" ? "commit " substr($1, 1, 12) " " commit[$2] : "tag " substr($1, 1, 12) " " ($2 in tag ? tag[$2] : "message line " $2 - 3)
      sub(/^[^:]*:[^:]*:/, "")
      print where ":" $0
    }' >> "$findings"
done

if [ -s "$findings" ]; then
  # A file whose name fails a rule is named by a stand-in, so the matched text never shows.
  sort -u "$findings" | awk '
    bad { names[$0]; next }
    {
      for (name in names) {
        if (index($0, name ":") == 1 || index($0, name " (") == 1) {
          $0 = "a file whose name fails a rule" substr($0, length(name) + 1)
          break
        }
      }
      print
    }' bad=1 "$work/bad-names" bad=0 - | sort -u
  echo "check-no-leaks: found the problems above" >&2
  exit 1
fi
echo "check-no-leaks: clean ($((${#files[@]} + ${#links[@]})) files, ${#binary[@]} binary, $history older versions)"
