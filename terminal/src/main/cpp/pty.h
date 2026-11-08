/* FileXplorer's own PTY bridge. SPDX-License-Identifier: Apache-2.0 */
#pragma once
#include <stddef.h>
#include <sys/types.h>

/* Negative errno on failure. No JNI or Android dependency: host harness uses this code. */
int fx_spawn(const char *shell, const char *cwd, char *const env[],
             unsigned short rows, unsigned short columns,
             unsigned short width, unsigned short height, int result[2]);
int fx_read(int fd, void *buffer, size_t count, int timeout_ms);
int fx_write(int fd, const void *buffer, size_t count);
int fx_resize(int fd, unsigned short rows, unsigned short columns,
              unsigned short width, unsigned short height);
int fx_wait(pid_t pid); /* INT_MIN while running; exit code or negative signal otherwise */
int fx_signal(int fd, pid_t shell, int signal_number); /* foreground AND shell group */
int fx_close(int fd);
