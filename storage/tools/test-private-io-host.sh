#!/usr/bin/env bash
set -euo pipefail
storage_root=$(cd -- "$(dirname -- "$0")/.." && pwd)
output=${1:?owned build output directory required}
mkdir -p -- "$output"
cc -std=c11 -O2 -g -Wall -Wextra -Werror -pthread -I"$storage_root/src/main/cpp" \
  "$storage_root/src/main/cpp/private_io.c" "$storage_root/src/test/cpp/private_io_host.c" \
  -o "$output/private-io-host"
"$output/private-io-host"
