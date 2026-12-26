#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
# Sourced by setup/scenario scripts; no randomness in file contents or baseline times.
seed_tree() {
  local root=$1
  mkdir -p "$root"/{conflicts,changes,transfers,'space dir',empty}
  printf 'FileXplorer protocol fixture v1\n' > "$root/hello.txt"
  printf 'hidden file\n' > "$root/.hidden"
  printf 'Unicode: café 雪 🦎\n' > "$root/space dir/café 雪 🦎.txt"
  printf 'source bytes\n' > "$root/conflicts/source.txt"
  printf 'existing destination bytes\n' > "$root/conflicts/destination.txt"
  printf 'object version one\n' > "$root/changes/object.txt"
  printf 'safe target\n' > "$root/link-target.txt"
  ln -s link-target.txt "$root/link-file"
  ln -s absent-target "$root/broken-link"
  ln -s . "$root/cycle"
  # 16 MiB, deterministic and non-sparse. Avoid a tiny fast transfer for interruptions.
  dd if=/dev/zero of="$root/transfers/payload.bin" bs=1048576 count=16 status=none
  printf 'BEGIN fixture v1\n' | dd of="$root/transfers/payload.bin" conv=notrunc status=none
  printf 'END fixture v1\n' | dd of="$root/transfers/payload.bin" bs=1 seek=16777201 conv=notrunc status=none
  # Everyday-looking files for screenshots and for starting SSH in a quoted folder.
  local shared="$root/Shared files" quoted="$root/Shared files/Folder with spaces 'and quotes'"
  mkdir -p "$shared/Recipes" "$quoted"
  printf 'Weekend jobs\n\n- Water the herbs\n- Fix the shed door\n- Return the library books\n' > "$shared/Weekend jobs.txt"
  printf 'month,rainfall_mm\nJanuary,71.2\nFebruary,54.8\nMarch,48.1\n' > "$shared/Rainfall.csv"
  printf '# Porridge\n\n1. Simmer 50 g of oats in 300 ml of milk for five minutes.\n2. Top with sliced apple.\n' > "$shared/Recipes/Porridge.md"
  printf 'Library   Mon to Sat   09:00 to 18:00\n' > "$quoted/Opening times.txt"
  find "$root" -exec touch -h -d '2025-01-01 00:00:00 UTC' {} +
}
