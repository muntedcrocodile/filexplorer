#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Build the deterministic local fixture tree for device acceptance. See README.md.
set -euo pipefail
export LC_ALL=C TZ=UTC
umask 022

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
name=FileXplorerFixtures

usage() {
  cat >&2 <<'USAGE'
Usage: generate.sh OUTPUT_DIR   build the tree, manifest and tar in OUTPUT_DIR
       generate.sh doctor       check the required and optional tools
Set FFMPEG=/path/to/ffmpeg to use an ffmpeg that is not on PATH.
USAGE
  exit 2
}

if command -v magick >/dev/null; then FIXTURE_MAGICK=magick; else FIXTURE_MAGICK=convert; fi
FIXTURE_FFMPEG=$(command -v "${FFMPEG:-ffmpeg}" || true)
export FIXTURE_MAGICK FIXTURE_FFMPEG

doctor() {
  local tool format formats ok=0
  for tool in python3 "$FIXTURE_MAGICK" openssl tar sha256sum find sort xargs awk; do
    if command -v "$tool" >/dev/null; then echo "ok       $tool"; else echo "MISSING  $tool"; ok=1; fi
  done
  if command -v python3 >/dev/null; then
    if python3 -c 'import lzma, sys, wave, zlib; sys.exit(sys.version_info < (3, 9))'; then
      echo 'ok       Python 3.9+ with lzma and zlib'
    else
      echo 'MISSING  Python 3.9+ with lzma and zlib'; ok=1
    fi
  fi
  if command -v "$FIXTURE_MAGICK" >/dev/null; then
    formats=$("$FIXTURE_MAGICK" -list format)
    for format in JPEG PNG WEBP; do
      if grep -Eq "^ *$format\*? .* rw" <<< "$formats"; then
        echo "ok       ImageMagick $format"
      else
        echo "MISSING  ImageMagick $format"; ok=1
      fi
    done
  fi
  if [[ -n $FIXTURE_FFMPEG ]]; then
    echo 'ok       ffmpeg (optional): Videos/ will be generated'
  else
    echo 'absent   ffmpeg (optional): Videos/ will be omitted'
  fi
  return "$ok"
}

[[ $# -eq 1 ]] || usage
case $1 in
  doctor) doctor; exit ;;
  -*|'') usage ;;
esac
doctor >&2 || { echo 'Required tools are missing.' >&2; exit 1; }

mkdir -p -- "$1"
out=$(cd -- "$1" && pwd)
work=$(mktemp -d "$out/.fixtures.XXXXXX")
trap 'rm -rf -- "$work"' EXIT

python3 -I "$here/build_tree.py" "$here/content" "$work/$name"
(cd "$work/$name" && find . -type f -printf '%P\0' | sort -z | xargs -0 sha256sum --) \
  > "$work/$name.manifest.sha256"
# File times are already fixed; GNU format stores no access or change times.
tar --format=gnu --sort=name --owner=0 --group=0 --numeric-owner \
  -C "$work" -cf "$work/$name.tar" "$name"

rm -rf -- "${out:?}/$name"
mv -f -- "$work/$name" "$work/$name.manifest.sha256" "$work/$name.tar" "$out/"
printf 'Files: %s\nTree bytes: %s\nManifest SHA-256: %s\nTar SHA-256: %s\n' \
  "$(wc -l < "$out/$name.manifest.sha256")" \
  "$(find "$out/$name" -type f -printf '%s\n' | awk '{ n += $1 } END { print n }')" \
  "$(sha256sum < "$out/$name.manifest.sha256" | cut -d' ' -f1)" \
  "$(sha256sum < "$out/$name.tar" | cut -d' ' -f1)"
