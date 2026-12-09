#!/bin/bash
# SPDX-License-Identifier: BSD-3-Clause
# Download the pinned third-party sources into OPACRA_SOURCES and check every hash and commit.
# Files already present are checked, not downloaded again.
set -euo pipefail
: "${OPACRA_SOURCES:?Set OPACRA_SOURCES to a folder for the third-party sources}"
HERE=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$OPACRA_SOURCES"
while read -r kind a b c d; do
  case "$kind" in
    archive)
      f="$OPACRA_SOURCES/$a"
      [ -f "$f" ] || curl -fL --retry 2 -o "$f" "$c"
      echo "$b  $f" | sha256sum -c - ;;
    git)
      g="$OPACRA_SOURCES/$a"
      [ -d "$g/.git" ] || git -c advice.detachedHead=false clone --quiet --branch "$c" "$d" "$g"
      got=$(git -C "$g" rev-parse HEAD)
      [ "$got" = "$b" ] || { echo "$a: expected commit $b, found $got"; exit 1; }
      [ -z "$(git -C "$g" status --porcelain)" ] || { echo "$a: working tree is not clean"; exit 1; }
      echo "$a: commit $got OK" ;;
  esac
done < <(grep -v '^#' "$HERE/sources.txt")
