#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
source /opt/fixture/scripts/data.sh
command=${1:-}
service=${2:-all}
case "$service" in
  all) services=(ssh sftp-only sftpgo rclone smb webdav);;
  ssh|sftp-only|sftpgo|rclone|smb|webdav) services=("$service");;
  *) echo 'Unknown service.' >&2; exit 2;;
esac
for service in "${services[@]}"; do
  root="/state/data/$service"
  case "$command" in
    reset)
      # Keep the bind mount's directory inode; replace only its children.
      find "$root" -mindepth 1 -maxdepth 1 -exec rm -rf -- {} +
      seed_tree "$root"
      ;;
    mutate)
      # Change same pathname/inode, length and mtime: no ambiguous clock resolution.
      printf 'object version two: externally modified in place\n' > "$root/changes/object.txt"
      touch -d '2025-01-02 00:00:00 UTC' "$root/changes/object.txt"
      # Change bytes inside an existing transfer to invalidate a captured partial hash.
      printf 'CHANGED PREFIX\n' | dd of="$root/transfers/payload.bin" conv=notrunc status=none
      touch -d '2025-01-02 00:00:00 UTC' "$root/transfers/payload.bin"
      ;;
    replace)
      printf 'replacement object under the same name, version three\n' > "$root/changes/.replacement"
      touch -d '2025-01-03 00:00:00 UTC' "$root/changes/.replacement"
      mv -f "$root/changes/.replacement" "$root/changes/object.txt"
      ;;
    sparse)
      truncate -s 4294967313 "$root/transfers/over-4GiB.sparse"
      printf 'TAIL\n' | dd of="$root/transfers/over-4GiB.sparse" bs=1 seek=4294967308 conv=notrunc status=none
      touch -d '2025-01-01 00:00:00 UTC' "$root/transfers/over-4GiB.sparse"
      ;;
    large-directory)
      mkdir -p "$root/ten-thousand"
      for ((i=0; i<10000; i++)); do printf -v name 'entry-%05d.txt' "$i"; printf '%s\n' "$name" > "$root/ten-thousand/$name"; done
      find "$root/ten-thousand" -exec touch -d '2025-01-01 00:00:00 UTC' {} +
      ;;
    *) echo 'Choose reset, mutate, replace, sparse or large-directory.' >&2; exit 2;;
  esac
  chown -R fixture:fixture "$root"
  find "$root" -type d -exec chmod 755 {} +
  find "$root" -type f -exec chmod 644 {} +
  printf '%s: %s\n' "$service" "$command"
  stat -c 'object inode=%i size=%s mtime=%Y' "$root/changes/object.txt"
  sha256sum "$root/changes/object.txt" "$root/transfers/payload.bin"
done
