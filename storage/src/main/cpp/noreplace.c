#define _GNU_SOURCE
#include "noreplace.h"
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>

int fx_component_valid(const unsigned char *name, size_t length) {
    return name && length > 0 && length <= 65536 &&
        !(length == 1 && name[0] == '.') && !(length == 2 && name[0] == '.' && name[1] == '.') &&
        !memchr(name, 0, length) && !memchr(name, '/', length);
}
int fx_rename_noreplace(int from_fd, const char *from, int to_fd, const char *to) {
    /* One public libc call, fixed flag. Never retry EINTR or emulate absence with rename/link. */
    if (renameat2(from_fd, from, to_fd, to, RENAME_NOREPLACE) == 0) return 0;
    return errno ? errno : EIO;
}
int fx_rename_status(int error) {
    switch (error) {
        case 0: return FX_OK;
        case EEXIST: case ENOTEMPTY: return FX_CONFLICT;
        case ENOSYS: case EOPNOTSUPP: case EINVAL: case EXDEV: return FX_UNSUPPORTED;
        case EACCES: case EPERM: return FX_DENIED;
        case ENOENT: return FX_MISSING;
        case ENAMETOOLONG: return FX_INVALID;
        default: return FX_AMBIGUOUS; /* Includes EINTR/EIO/EBADF/unexpected platform outcomes. */
    }
}

int fx_unlink_alias(int parent_fd, const char *name) {
    /* Fixed flags 0: NEVER rmdir a directory that arrived after the CHECKED leaf observation. */
    if (unlinkat(parent_fd, name, 0) == 0) return 0;
    return errno ? errno : EIO;
}
int fx_unlink_status(int error) {
    switch (error) {
        case 0: return FX_OK;
        case ENOSYS: case EOPNOTSUPP: return FX_UNSUPPORTED;
        case EACCES: case EPERM: return FX_DENIED;
        case ENOENT: return FX_MISSING;
        case ENAMETOOLONG: return FX_INVALID;
        default: return FX_AMBIGUOUS; /* EINVAL, EISDIR, EINTR, bad fd etc are NOT rename's flag cases. */
    }
}
