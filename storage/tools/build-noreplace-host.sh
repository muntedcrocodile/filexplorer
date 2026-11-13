#!/usr/bin/env bash
set -euo pipefail
# Host Linux only; never runs Android artifacts. All outputs are ignored build artifacts.
storage_root=$(cd -- "$(dirname -- "$0")/.." && pwd)
output=${1:?host output directory required}
jdk_root=${2:?JDK root required}
mkdir -p -- "$output"
cc -std=c11 -O2 -g -Wall -Wextra -Werror -fPIC -shared \
    -I"$jdk_root/include" -I"$jdk_root/include/linux" -I"$storage_root/src/main/cpp" \
    "$storage_root/src/main/cpp/noreplace.c" "$storage_root/src/main/cpp/noreplace_jni.c" \
    "$storage_root/src/main/cpp/private_io.c" "$storage_root/src/main/cpp/private_io_jni.c" \
    "$storage_root/src/test/cpp/host_support.c" -o "$output/libfilexplorer_storage_noreplace.so"
cc -std=c11 -O2 -g -Wall -Wextra -Werror -I"$storage_root/src/main/cpp" \
    "$storage_root/src/main/cpp/noreplace.c" "$storage_root/src/test/cpp/host_cli.c" -o "$output/rename-noreplace-host"
