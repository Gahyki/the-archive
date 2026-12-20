#!/usr/bin/env bash
# Tests for scripts/check-no-leaks.sh: each case plants one thing in a throwaway git repo
# (in the system temp dir) and checks that the guard fails on it, or passes on allowed text.
# Paths, names and secrets are put together at run time, so this file holds none of them whole;
# the guard reads this file for the running machine's own names only.
set -uo pipefail

guard="$(cd "$(dirname "$0")" && pwd)/check-no-leaks.sh"
# Each case picks its own leak patterns; none come from this machine's.
unset ARCHIVE_LEAK_PATTERNS
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
failures=0
count=0

new_repo() {
  local dir="$work/repo$count"
  mkdir -p "$dir"
  git -C "$dir" init -q
  git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q --allow-empty -m "start"
  printf '%s\n' "$dir"
}

sha256_of() {
  if command -v sha256sum > /dev/null 2>&1; then sha256sum < "$1"; else shasum -a 256 < "$1"; fi | cut -d' ' -f1
}

# expect pass|fail, a name, the file name, its content, and an optional commit message.
check() {
  local expect=$1 name=$2 file=$3 content=$4 message=${5:-}
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  mkdir -p "$(dirname "$dir/$file")"
  printf '%s\n' "$content" > "$dir/$file"
  if [ -n "$message" ]; then
    git -C "$dir" add -- "$file"
    git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "$message"
  fi
  run_guard "$expect" "$name" "$dir" "$content"
}

# expect, a name, the file name, its bytes as a printf format, how to pin it (pin, wrong-pin
# or none), and the text planted in it.
check_bytes() {
  local expect=$1 name=$2 file=$3 format=$4 pin=$5 planted=${6:-}
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  mkdir -p "$(dirname "$dir/$file")" "$dir/scripts"
  # shellcheck disable=SC2059
  printf "$format" > "$dir/$file"
  case "$pin" in
    pin) printf '%s  %s\n' "$(sha256_of "$dir/$file")" "$file" > "$dir/scripts/binary-files.sha256" ;;
    wrong-pin) printf '%s  %s\n' "$(printf '%064d' 0)" "$file" > "$dir/scripts/binary-files.sha256" ;;
  esac
  run_guard "$expect" "$name" "$dir" "$planted"
}

# expect, a name, and a commit message on a clean file.
check_message() {
  local expect=$1 name=$2 message=$3
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  printf 'hello\n' > "$dir/a.txt"
  git -C "$dir" add -- a.txt
  git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "$message"
  run_guard "$expect" "$name" "$dir" "$message"
}

# expect, a name, where the leak patterns go (git-dir, env or none), the patterns, a file name
# and its content.
check_patterns() {
  local expect=$1 name=$2 where=$3 patterns=$4 file=$5 content=$6
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  mkdir -p "$(dirname "$dir/$file")"
  printf '%s\n' "$content" > "$dir/$file"
  case "$where" in
    git-dir) printf '%s\n' "$patterns" > "$dir/.git/leak-patterns" ;;
    env) printf '%s\n' "$patterns" > "$work/patterns$count" ;;
  esac
  if [ "$where" = env ]; then
    ARCHIVE_LEAK_PATTERNS="$work/patterns$count" run_guard "$expect" "$name" "$dir" "$content"
  else
    run_guard "$expect" "$name" "$dir" "$content"
  fi
}

run_guard() {
  local expect=$1 name=$2 dir=$3 content=$4
  local output rc
  output=$(bash "$guard" "$dir" 2>&1)
  rc=$?
  if { [ "$expect" = pass ] && [ $rc -ne 0 ]; } || { [ "$expect" = fail ] && [ $rc -ne 1 ]; }; then
    echo "FAIL: $name (expected $expect, rc=$rc)"
    printf '%s\n' "$output" | sed 's/^/    /'
    failures=$((failures + 1))
  elif [ "$expect" = fail ] && [ ${#content} -ge 8 ] && printf '%s' "$output" | grep -q -F -- "$content"; then
    echo "FAIL: $name (the guard printed the matched text)"
    failures=$((failures + 1))
  else
    echo "ok: $name"
  fi
}

slash=/
h="home"
t="tmp"

check pass "allowed hosts, addresses and placeholders" "docs/notes.md" "listen on 127.0.0.1:4301, or 0.0.0.0 on purpose; docs use 192.0.2.10 and https://store.example.com/x
postgres://<user>:<password>@127.0.0.1:5432/archive and postgres://postgres:\$PASSWORD@127.0.0.1/postgres
test value postgres://u:fake-password@127.0.0.1/db, the registry https://registry.npmjs.org/, \${TMPDIR:-/$t}"
check pass "a clean commit message" "a.txt" "hello" "Add a greeting"

check fail "a home path" "a.md" "logs in ${slash}${h}${slash}someone${slash}archive"
check fail "a temp path" "a.sh" "cd ${slash}${t}${slash}work"
check fail "a mount point" "a.md" "data at ${slash}mnt${slash}archive"
check fail "a macOS home" "a.md" "see ${slash}Users${slash}someone${slash}x"
check fail "a Windows drive path" "a.md" "copy to D:\\Archive\\blobs"
check fail "a Windows drive path with slashes" "a.md" "copy to C:/Users/someone"
check fail "a WSL share" "a.md" "open \\\\wsl\$\\Ubuntu\\x"
check fail "a private IPv4 address" "a.ts" "const host = \"10.1.2.3\";"
check fail "a home network address" "a.ts" "fetch(\"http://192.168.0.5:4302\")"
check fail "an internal host" "a.md" "see https://wiki.example.corp/x"
check fail "a local network name" "a.md" "the store at my-pc.local"
check fail "a private key" "key.txt" "-----BEGIN PRIVATE"" KEY-----"
check fail "an access key" "a.txt" "AKIA""ABCDEFGHIJKLMNOP"
check fail "a GitHub token" "a.txt" "ghp_""abcdefghijklmnopqrstuvwxyz0123456789"
check fail "a password in a URL" "a.env.example" "DATABASE_URL=postgres://archive:Sup3r""Secret@db.example.com/archive"
check fail "a disk setup word" "a.md" "the disk is an Ext""4 volume"
check fail "an OS setup word" "a.md" "run it in a Virtual""Box guest"
check fail "a service manager word" "a.md" "a system""d unit runs the store"
check fail "a virtual disk" "a.md" "a 250 GB virtual"" disk holds the files"
check fail "a .env file" ".env" "X=1"
check fail "a key file" "keys/grant.pem" "x"
check fail "a leak in a file name" "docs/setup-nt""fs.md" "hello"
check fail "a leak in a commit message" "a.txt" "hello" "Move data to ${slash}mnt${slash}archive"

# File names git quotes, and binary files.
check fail "a home path in a file with a non-ASCII name" "docs/caf$(printf '\303\251').md" "logs in ${slash}${h}${slash}someone${slash}x"
check_bytes fail "a home path in a pinned binary file" "fixtures/photo.jpg" "\377\330\377\341\000\020Exif\000\000${slash}${h}${slash}someone${slash}x\000\377\331" pin "${slash}${h}${slash}someone${slash}x"
check_bytes fail "a private address in a pinned binary file" "fixtures/photo.jpg" "\377\330\377\000192.168.1.20\000\377\331" pin "192.168.1.20"
check_bytes fail "a Windows path in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000C:\\\\Users\\\\someone\\\\x\000" pin
check_bytes fail "an unpinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000\000" none
check_bytes fail "a binary file that changed after it was pinned" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000\000" wrong-pin
check_bytes pass "a pinned binary file with an EXIF date and nothing else" "fixtures/photo.jpg" "\377\330\377\341\000\020Exif\000\0002026:12:17 10:00:00\000\377\331" pin
check fail "a pin for a file that isn't here" "scripts/binary-files.sha256" "$(printf '%064d' 0)  fixtures/gone.jpg"

# Every rule runs on commit messages and file names too.
check_message fail "an IP address in a commit message" "Point the store at 192.168.1.20"
check_message fail "a password URL in a commit message" "Use postgres://u:hunter2""secret@db.example.com/x"
check_message fail "a global IPv6 address in a commit message" "Reach it at 2601:646:8f00:1a0::5"
check fail "an address in a file name" "docs/10.0.0.7.md" "hello"

# Addresses.
check fail "an address after an allowed one" "a.env" "ALLOWED=127.0.0.1,192.168.1.20"
check fail "an address after a space" "a.md" "127.0.0.1 10.0.0.7"
check fail "an address at the end of a sentence" "a.md" "the store is at 10.0.0.7."
check fail "a global IPv6 address" "a.md" "the PC is 2601:646:8f00:1a0::5 today"
check fail "a full global IPv6 address" "a.md" "at 2600:1f18:0:1:2:3:4:5"
check pass "loopback, documentation and look-alike numbers" "a.md" "::1, [::1]:4301, 2001:db8::1 and 2001:0db8:85a3::7334; EXIF 2026:12:17 10:00:00; version 1.2.3.4.5; 21:55:06"

# Paths, shares, drives and disks.
check fail "a network share mid-line" "a.toml" "share = \"\\\\nas\\photos\""
check pass "escaped newlines in code" "a.kt" "val pem = text.replace(\"\\\\n\", \"\\n\")"
check fail "a drive letter in words" "a.md" "keep blobs on the E: drive"
check fail "a disk device" "a.md" "mount ${slash}dev${slash}sdb1 there"
check fail "an NVMe partition" "a.md" "the archive is on nvme0n1p3"
check fail "an /opt path" "a.md" "install to ${slash}opt${slash}archive"
check fail "a /data path" "a.md" "keep it in ${slash}data${slash}archive"
check fail "a /var/lib path" "a.md" "or ${slash}var${slash}lib${slash}archive"
check fail "a home-relative path" "a.md" "blobs go in ~${slash}ArchiveBlobs"
check fail "a removable disk's mount" "a.md" "blobs at ${slash}run${slash}media${slash}someone${slash}Archive"
check fail "a user's runtime dir" "a.md" "a socket in ${slash}run${slash}user${slash}1000${slash}x"
check fail "a /var/tmp path" "a.md" "scratch in ${slash}var${slash}${t}${slash}archive"
check fail "a macOS temp path" "a.md" "scratch in ${slash}private${slash}${t}${slash}x"
check fail "a system path reached from a relative one" "a.md" "see ..${slash}..${slash}srv${slash}archive"
check pass "a relative data dir" "a.md" "files go to data${slash}store, or .${slash}data${slash}store"
check fail "a drive letter without a colon" "a.md" "keep blobs on the E"" drive"
check fail "a drive letter after the word" "a.md" "copy it to drive"" E today"
check pass "a drive in plain words" "a.md" "A drive, the drive, a drive called Chrome"
check pass "I and drive in plain words" "a.md" "If I drive the upload from a phone. The drive I use is fine."
check fail "a disk id" "fstab.txt" "UUID""=1b2c3d4e-5f60-4a7b-8c9d-0e1f2a3b4c5d <ARCHIVE_STORE_DIR> auto"
check fail "a disk by id" "a.md" "mount ${slash}dev${slash}disk${slash}by-""uuid${slash}1b2c3d4e there"
check fail "a Windows volume serial number" "a.md" "Volume Serial ""Number is 1A2B-3C4D"
check fail "a Windows disk id" "a.md" "Disk ""ID: 1A2B3C4D"
check fail "a Windows disk id GUID" "a.md" "Disk ""ID: {1B2C3D4E-5F60-4A7B-8C9D-0E1F2A3B4C5D}"
check fail "an MSYS home path" "a.md" "logs in ${slash}c${slash}Users${slash}someone${slash}Archive"
check fail "a Git Bash drive root" "a.md" "blobs in ${slash}d${slash}archive"
check fail "a Git Bash drive root in a file URL" "a.md" "open file:${slash}${slash}${slash}d${slash}archive"
check fail "a Cygwin drive path" "a.md" "blobs in ${slash}cygdrive${slash}d${slash}archive"
check fail "a home-relative path with backslashes" "a.md" "blobs go in ~\\Documents\\Archive"
check pass "one-letter folders in relative paths" "a.md" "src${slash}a${slash}b.kt, .${slash}x${slash}y, ..${slash}z${slash}w and s${slash}a${slash}b${slash}"
check_bytes fail "a Git Bash drive path in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000${slash}d${slash}Archive${slash}x\000" pin
check_bytes fail "a home-relative path with backslashes in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000~\\\\Documents\\\\x\000" pin

# Windows paths without a drive letter: home and temp folders, devices and volumes.
check fail "a home path with backslashes and no drive letter" "a.md" "cd \\""Users\\someone\\Archive"
check fail "a lower-case home path with backslashes" "a.md" "cd \\""users\\someone"
check fail "a home path in escaped backslashes" "a.kt" "val dir = \"\\\\""Users\\\\someone\\\\x\""
check fail "a home path with backslashes reached from a relative one" "a.md" "see ..\\..\\""Users\\someone"
check fail "a Linux home path with backslashes" "a.md" "logs in \\""home\\someone\\x"
check fail "a Windows temp path with backslashes" "a.md" "scratch in \\""Windows\\Temp\\archive"
check fail "a Windows disk device" "a.md" "mount \\\\.\\""PHYSICALDRIVE2 first"
check fail "a Windows volume id" "a.md" "volume \\\\?\\""Volume{1b2c3d4e-5f60-4a7b-8c9d-0e1f2a3b4c5d}\\ is the disk"
check fail "a Windows device path" "a.md" "seen as \\""Device\\HarddiskVolume3\\x"
check fail "a raw Windows drive" "a.md" "read \\\\.\\""D: directly"
check fail "a Windows long network share path" "a.md" "copy to \\\\?\\""UNC\\nas\\photos"
check pass "relative backslash paths and escapes" "a.kt" "web\\src\\home\\Page.tsx, .\\Users\\x, Regex(\"\\\\.\\\\d\"), \"\\\\n\", disk ids and the Users folder"
check_bytes fail "a Windows disk device in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000\\\\\\\\.\\\\""PhysicalDrive0\000" pin
check_bytes fail "a home path with backslashes in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000\\\\""Users\\\\someone\\\\x\000" pin
check_bytes fail "ffmpeg's version in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000Lavf63.16.100\000" pin "Lavf63.16.100"
check_bytes fail "x264's version in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000x264 - core 165 r3222\000" pin "x264 - core 165"
check_bytes fail "x265's version in a pinned binary file" "fixtures/photo.heic" "\000\000\000\030ftypheic\000x265 (build 217)\000" pin "x265 (build 217)"
check_bytes pass "encoder names without a version in a pinned binary file" "fixtures/clip.mp4" "\000\000\000\030ftypmp42\000Lavc libx264\000Lavf\000" pin

# Machines and their addresses.
check fail "a MAC address" "a.md" "the PC's mac is 3c:22:""fb:12:34:56"
check fail "a MAC address with dashes" "a.md" "adapter 3C-22-""FB-12-34-56"
check pass "times, ids and versions that look a bit like one" "a.md" "at 12:34:56, id 1b2c3d4e-5f60-4a7b-8c9d-0e1f2a3b4c5d, 2026-12-17-13-04"
check fail "a default Windows machine name" "a.md" "the PC is DESKTOP-""7QK2ABC"
check fail "a default Mac machine name" "a.md" "built on Someones-""MacBook-Pro"
check pass "a machine name placeholder" "a.md" "the PC is <PC_NAME>, a DESKTOP like any other"

# Credentials in URLs.
check fail "a password with a slash" "a.md" "postgres://u:pa/ss""word@db.example.com/x"
check fail "an upper-case scheme" "a.md" "POSTGRES://archive:Sup3r""Secret@db.example.com/x"
check pass "a port then a path is not a password" "a.md" "http://127.0.0.1:4873/@scope/pkg"

# Registries.
check fail "a lockfile from another registry" "package-lock.json" "  \"resolved\": \"https://npm.example""-registry.test/x/-/x-1.0.0.tgz\","
check fail "an .npmrc naming another registry" ".npmrc" "registry=https://npm.example""-registry.test/"
check fail "a scope on another registry" ".npmrc" "@archive:registry=https://npm.example""-registry.test/"
check pass "the public npm registry" "package-lock.json" "  \"resolved\": \"https://registry.npmjs.org/x/-/x-1.0.0.tgz\",
registry=https://registry.npmjs.org/"

# This machine's own leak patterns, kept out of the repo.
internal="wiki.example""-employer.test"
check_patterns fail "a name from the leak patterns in the git dir" git-dir "# the build machine's network

example-employer\\.test" "docs/notes.md" "see https://$internal/page"
check_patterns fail "a name from the leak patterns ARCHIVE_LEAK_PATTERNS names" env "EXAMPLE-employer\\.test" "a.md" "see https://$internal/page"
check_patterns pass "the same name without leak patterns" none "" "a.md" "see https://$internal/page"
check_patterns pass "leak patterns of comments and blank lines only" git-dir "# nothing yet

  " "a.md" "see https://$internal/page"
check_patterns fail "a leak pattern that isn't a regex" git-dir "(unclosed" "a.md" "hello"
check_patterns fail "leak patterns saved with Windows line ends" git-dir "# the network"$'\r'"
example-employer\\.test"$'\r' "a.md" "see https://$internal/page"
check_patterns fail "a leak pattern with blanks after it" git-dir "example-employer\\.test   " "a.md" "see https://$internal/page"

# check_patterns_in_tree expect, a name, and whether the repo ignores the patterns file.
check_patterns_in_tree() {
  local expect=$1 name=$2 ignored=$3
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  printf 'example-employer\\.test\n' > "$dir/leak-patterns"
  [ "$ignored" = ignored ] && printf 'leak-patterns\n' > "$dir/.gitignore"
  ARCHIVE_LEAK_PATTERNS="$dir/leak-patterns" run_guard "$expect" "$name" "$dir" ""
}
check_patterns_in_tree fail "a leak patterns file in the work tree that a commit could take" no
check_patterns_in_tree pass "a leak patterns file in the work tree that is ignored" ignored

# Links: git stores and a push publishes the link's own text, so that is what is read.
# check_link expect, a name, the link's target, and whether to commit it.
check_link() {
  local expect=$1 name=$2 target=$3 commit=$4
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  ln -s "$target" "$dir/data-link"
  if [ "$commit" = commit ]; then
    git -C "$dir" add -- data-link
    git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "a link"
  fi
  run_guard "$expect" "$name" "$dir" "$target"
}
check_link fail "a committed link to a home path" "${slash}${h}${slash}someone${slash}notes.txt" commit
check_link fail "a link to a mount path, about to be added" "${slash}mnt${slash}archive${slash}blobs" add
check_link fail "a link to nothing, on a drive" "D:\\Archive\\blobs" add
check_link pass "a link to a file in the repo" "docs/notes.md" commit
count=$((count + 1))
dir=$(new_repo)
cp "$(dirname "$guard")/../.gitignore" "$dir/.gitignore"
ln -s "$work" "$dir/data"
if [ -n "$(git -C "$dir" status --porcelain -- data)" ]; then
  echo "FAIL: the repo's .gitignore keeps a data link out"
  failures=$((failures + 1))
else
  echo "ok: the repo's .gitignore keeps a data link out"
fi

# A file whose name fails a rule is named by a stand-in in every finding, so its name never shows.
count=$((count + 1))
dir=$(new_repo)
leaky="10.0.0.7"
mkdir -p "$dir/docs"
printf 'the store is at %s\n' "$leaky" > "$dir/docs/$leaky.md"
git -C "$dir" add -- "docs/$leaky.md"
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "notes"
printf 'the store moved\n' > "$dir/docs/$leaky.md"
run_guard fail "a file whose name and text both hold a leak" "$dir" "$leaky"

# The top folder of this machine's home, temp dir and clone, read at run time.
# check_root expect, a name, the top folder HOME starts with, and the file's content.
check_root() {
  local expect=$1 name=$2 top=$3 content=$4
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  printf '%s\n' "$content" > "$dir/a.md"
  HOME="${slash}${top}${slash}someone" run_guard "$expect" "$name" "$dir" "$content"
}
root="archroot$$"
check_root fail "this machine's path root" "$root" "logs in ${slash}${root}${slash}someone${slash}x"
check_root fail "this machine's path root at the start of a line" "$root" "${slash}${root}${slash}someone${slash}x holds the logs"
check_root fail "this machine's path root reached from a relative path" "$root" "logs in ..${slash}..${slash}${root}${slash}someone${slash}x"
check_root fail "this machine's path root in a file URL" "$root" "open file:${slash}${slash}${slash}${root}${slash}someone${slash}x"
check_root pass "this machine's path root as a word" "$root" "a word $root and a path ${root}${slash}x"
check_root pass "this machine's path root deeper in a system path" "$root" "installed in ${slash}usr${slash}${root}${slash}lib"
check_root pass "a path root's dot is a dot" "arch.root$$" "logs in ${slash}archXroot$$${slash}x"

# From a linked worktree, the main clone's top folder is one too. Every folder a test makes shares
# the temp dir's top folder, so a git in front of the real one says the main clone is under $root.
count=$((count + 1))
dir=$(new_repo)
git -C "$dir" worktree add -q --detach "$work/worktree$count"
real_git=$(command -v git)
mkdir -p "$work/shim"
printf '#!/usr/bin/env bash\nif [ "${*: -1}" = --git-common-dir ]; then\n  printf "%%s%%s\\n" "%s" "$("%s" "$@")"\nelse\n  exec "%s" "$@"\nfi\n' \
  "${slash}${root}" "$real_git" "$real_git" > "$work/shim/git"
chmod +x "$work/shim/git"
printf 'logs in %s\n' "${slash}${root}${slash}someone${slash}x" > "$work/worktree$count/a.md"
PATH="$work/shim:$PATH" run_guard fail "the main clone's path root, from a linked worktree" "$work/worktree$count" "${slash}${root}${slash}someone${slash}x"

me=${USER:-$(id -un)}
if [ ${#me} -ge 3 ]; then
  check fail "this machine's user name in a path" "a.md" "see ~${slash}..${slash}${me}${slash}x"
fi
host=$(hostname)
if [ ${#host} -ge 4 ] && [ "$host" != localhost ]; then
  check fail "this machine's host name" "a.md" "built on ${host}"
fi
domain=$(hostname -f 2> /dev/null | sed -n 's/^[^.]*\.//p')
domain=$(printf '%s' "$domain" | awk -F. 'NF >= 2 {print $(NF-1) "." $NF}')
case "$domain" in "" | example.* | home.arpa | *.localdomain) ;; *)
  check fail "this machine's domain name" "a.md" "see https://wiki.${domain}/x"
  ;;
esac

# Who made each commit and tag, and the tags: a push publishes them with the commits.
# check_identity expect, a name, who (author, committer or both), the name and the email.
check_identity() {
  local expect=$1 name=$2 who=$3 person=$4 email=$5
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  printf 'hello\n' > "$dir/a.txt"
  git -C "$dir" add -- a.txt
  case "$who" in
    author) git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q --author="$person <$email>" -m "add" ;;
    committer) GIT_COMMITTER_NAME=$person GIT_COMMITTER_EMAIL=$email git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "add" ;;
    both) git -C "$dir" -c user.name="$person" -c user.email="$email" commit -q -m "add" ;;
  esac
  run_guard "$expect" "$name" "$dir" "$email"
}

check_identity pass "a placeholder identity" both "A Person" "a.person@example.com"
check_identity fail "a machine name in an author's email" author "someone" "someone@DESKTOP-""7QK2ABC"
check_identity fail "a private network host in a committer's email" committer "someone" "someone@my-pc"".local"
check_identity fail "a machine name as the author's name" author "DESKTOP-""7QK2ABC" "t@example.com"
if [ ${#me} -ge 3 ] && [ ${#host} -ge 4 ] && [ "$host" != localhost ]; then
  check_identity fail "this machine's own git identity" committer "$me" "$me@$(hostname -f 2> /dev/null || hostname)"
fi

# check_tag expect, a name, the tag's name, its message, and the tagger's email.
check_tag() {
  local expect=$1 name=$2 tag=$3 message=$4 email=$5
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  GIT_COMMITTER_NAME=t GIT_COMMITTER_EMAIL=$email git -C "$dir" tag -a -m "$message" -- "$tag"
  run_guard "$expect" "$name" "$dir" "$message"
}

check_tag pass "a clean tag" "v1.0.0" "First release" "t@example.com"
check_tag fail "an address in a tag's message" "v1.0.0" "Built against 10.0.0.7 today" "t@example.com"
check_tag fail "a private network host in a tagger's email" "v1.0.0" "First release" "someone@my-pc"".local"
check_tag fail "a leak in a tag's name" "v1-nvme0n1p3" "First release" "t@example.com"
count=$((count + 1))
dir=$(new_repo)
git -C "$dir" tag -- "a-nvme0n1p3"
git -C "$dir" tag -- "b-clean"
run_guard fail "a leak in one of two tags on the same commit" "$dir" "a-nvme0n1p3"

# Older versions: every file a commit reachable from HEAD holds.
# check_history expect, a name, the file name, what an earlier commit put in it, and what HEAD has
# (none: the file is deleted; edit: HEAD keeps the earlier text and only the working copy changes).
check_history() {
  local expect=$1 name=$2 file=$3 before=$4 after=$5
  count=$((count + 1))
  local dir
  dir=$(new_repo)
  mkdir -p "$(dirname "$dir/$file")"
  printf '%s\n' "$before" > "$dir/$file"
  git -C "$dir" add -- "$file"
  git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "add"
  case "$after" in
    none) git -C "$dir" rm -q -- "$file" && git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "remove" ;;
    edit) printf 'hello\n' > "$dir/$file" ;;
    *)
      printf '%s\n' "$after" > "$dir/$file"
      git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -am "change"
      ;;
  esac
  run_guard "$expect" "$name" "$dir" "$before"
}

check_history fail "a leak an earlier commit made and HEAD fixed" "a.md" "data at ${slash}mnt${slash}archive" "data at <ARCHIVE_STORE_DIR>"
check_history fail "a leak in a file HEAD deleted" "docs/old.md" "the store is at 10.0.0.7" none
check_history fail "a leak in a file name HEAD renamed away" "docs/setup-nt""fs.md" "hello" none
check_history fail "a committed leak the working copy drops" "a.md" "the store is at 10.0.0.7" edit
check_history pass "a clean history" "a.md" "data at <ARCHIVE_STORE_DIR>" "data at <ARCHIVE_STORE_DIR> and more"
count=$((count + 1))
dir=$(new_repo)
mkdir -p "$dir/fixtures" "$dir/scripts"
printf "\377\330\377\000192.168.1.20\000\377\331" > "$dir/fixtures/photo.jpg"
git -C "$dir" add -- fixtures/photo.jpg
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "add a photo"
git -C "$dir" rm -q -- fixtures/photo.jpg
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "drop it"
run_guard fail "a private address in a binary file HEAD deleted" "$dir" "192.168.1.20"

# The keyring is key material: its base64 is never read as text, now or in older versions.
count=$((count + 1))
dir=$(new_repo)
mkdir -p "$dir/gradle"
printf 'mQINBF\n%s\n' "${slash}mnt${slash}archive" > "$dir/gradle/verification-keyring.keys"
git -C "$dir" add -- gradle/verification-keyring.keys
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "keys"
printf 'mQINBF\n%s\nmore\n' "${slash}mnt${slash}archive" > "$dir/gradle/verification-keyring.keys"
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -am "more keys"
run_guard pass "the keyring and its older versions" "$dir" ""

# The guard's own files hold its rules, so only this machine's names are looked for in them.
count=$((count + 1))
dir=$(new_repo)
mkdir -p "$dir/scripts"
printf 'the rule names %s\n' "${slash}mnt${slash}archive" > "$dir/scripts/check-no-leaks.sh"
git -C "$dir" add -- scripts/check-no-leaks.sh
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "a rule"
printf 'the rules name %s and more\n' "${slash}mnt${slash}archive" > "$dir/scripts/check-no-leaks.sh"
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -am "another"
run_guard pass "a rule's words in the guard and its older versions" "$dir" ""
count=$((count + 1))
dir=$(new_repo)
mkdir -p "$dir/scripts"
printf 'see https://%s/page\n' "$internal" > "$dir/scripts/check-no-leaks.test.sh"
git -C "$dir" add -- scripts/check-no-leaks.test.sh
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -m "a test"
printf 'hello\n' > "$dir/scripts/check-no-leaks.test.sh"
git -C "$dir" -c user.name=t -c user.email=t@example.com commit -q -am "another"
printf 'example-employer\\.test\n' > "$dir/.git/leak-patterns"
run_guard fail "this machine's leak patterns in an older version of the guard's test" "$dir" "see https://$internal/page"

# Email addresses: only the reserved example names, in the files as they are now. Who made a
# commit is the owner's choice, and older versions are read for machine details only.
check fail "an email address on a registrable domain" "a.kt" "listOf(\"first.last+tag@mail.example.co\")"
check fail "an email address on a look-alike of a reserved name" "a.md" "write to someone@notexample.com"
check fail "an email address past a reserved name" "a.md" "write to someone@example.com.co"
check pass "reserved addresses and things that only look like one" "a.kt" "owner@example.com, a_b-c@sub-domain.example.org, Owner@Example.com:owner,
user@a.example, t@x.test, n@host.invalid, l@app.localhost, this@Store.idle(), super@Base.close(),
java@temurin-25.0.5+8.0.LTS, postgres@127.0.0.1:5432, actions/checkout@de0fac2e4500dabe0009e67214ff5f5447ce83dd, a@example.c, \"@scope/pkg\""
check_identity pass "a real address as the author's email" both "A Person" "a.person@example-mail.net"
check_history pass "an email address only an older version had" "a.kt" "first.last+tag@mail.example.co" "first.last+tag@mail.example.com"

echo "check-no-leaks tests: $count run, $failures failed"
[ $failures -eq 0 ]
