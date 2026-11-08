#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Build an already extracted verified release in a caller-owned scratch directory.
set -euo pipefail
source_dir=$(realpath "${1:?verified zsh release source directory}")
build_dir=$(realpath -m "${2:?empty scratch build directory}")
proof_dir=$(cd -- "$(dirname -- "$0")" && pwd)
mkdir -p "$build_dir"
cd "$build_dir"
bash "$source_dir/configure" --disable-dynamic --disable-gdbm --disable-pcre
python3 "$proof_dir/select_modules.py" config.modules
mkdir -p Src/Modules Src/Zle
make -j4
