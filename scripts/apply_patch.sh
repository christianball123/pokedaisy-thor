#!/bin/bash
# Puts the Thor changes onto any PokeDaisy version with a real three-way merge per file, so they still fit when
# upstream has changed the code around them. patches/thor.patch is made against the version in patches/BASE.
#   scripts/apply_patch.sh SOURCE_DIR UPSTREAM_GIT_URL
# Fails (and names the files) when a change of ours and one of upstream's touch the same lines.
set -euo pipefail
SRC="$(readlink -f "$1")"; URL="$2"
KIT="$(dirname "$(readlink -f "$0")")/.."
PATCH="$KIT/patches/thor.patch"; BASE="$(cat "$KIT/patches/BASE")"
files=$(grep '^diff --git' "$PATCH" | awk '{print $3}' | sed 's|^a/||')

# The base version's copies of those files, and ours = base + the patch.
T="$(mktemp -d)"
git -C "$T" init -q
git -C "$T" fetch -q --depth 1 "$URL" "refs/tags/$BASE:refs/tags/$BASE"
for f in $files; do
  mkdir -p "$T/ours/$(dirname "$f")"
  # A file of our own (new in the patch) has no base copy: it's put in as it is.
  git -C "$T" cat-file -e "$BASE:$f" 2>/dev/null || continue
  git -C "$T" show "$BASE:$f" > "$T/ours/$f"
  cp "$T/ours/$f" "$T/$(echo "$f" | tr / _).base"
done
git -C "$T/ours" init -q 2>/dev/null || true
(cd "$T/ours" && git apply --whitespace=nowarn "$PATCH")

bad=""
for f in $files; do
  if [ ! -f "$T/$(echo "$f" | tr / _).base" ]; then
    if [ -e "$SRC/$f" ]; then bad="$bad $f(upstream added a file of that name)"; continue; fi
    mkdir -p "$SRC/$(dirname "$f")"
    cp "$T/ours/$f" "$SRC/$f"
    echo "added: $f"
    continue
  fi
  if git merge-file -L thor -L "$BASE" -L upstream "$T/ours/$f" "$T/$(echo "$f" | tr / _).base" "$SRC/$f"; then
    cp "$T/ours/$f" "$SRC/$f"
    echo "merged: $f"
  else
    cp "$T/ours/$f" "$SRC/$f"
    bad="$bad $f"
  fi
done
rm -rf "$T"
if [ -n "$bad" ]; then
  echo "::error::The Thor changes clash with upstream's in:$bad (the patch needs updating for this version)"
  exit 1
fi
