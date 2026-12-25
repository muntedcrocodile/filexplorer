// SPDX-License-Identifier: AGPL-3.0-or-later
// Linked with --wrap=readdir: reading fails with EIO on reaching a file named "bad-sector".
#include <dirent.h>
#include <errno.h>
#include <stddef.h>
#include <string.h>

struct dirent *__real_readdir(DIR *dir);

struct dirent *__wrap_readdir(DIR *dir) {
    struct dirent *entry = __real_readdir(dir);
    if (entry == NULL || strcmp(entry->d_name, "bad-sector") != 0) return entry;
    errno = EIO;
    return NULL;
}
