# SPDX-License-Identifier: AGPL-3.0-or-later
cmake_minimum_required(VERSION 3.22.1)
project(filexplorer_pty C)
add_library(filexplorer_pty SHARED pty.c fsops.c)
target_compile_features(filexplorer_pty PRIVATE c_std_11)
target_compile_options(filexplorer_pty PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
# Keep the checkout path and a per-build ID out of the library, so that separate builds can match.
get_filename_component(repo_root "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
target_compile_options(filexplorer_pty PRIVATE "-ffile-prefix-map=${repo_root}=.")
target_link_options(filexplorer_pty PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384 -Wl,--build-id=none)
