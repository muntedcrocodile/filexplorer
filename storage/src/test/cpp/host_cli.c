#define _GNU_SOURCE
#include "noreplace.h"
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

/* Actual native primitive driver for external-byte jobs fixtures. Never shipped to Android. */
int main(int argc, char **argv) {
    if (argc != 5 || !fx_component_valid((unsigned char *)argv[2], strlen(argv[2])) ||
        !fx_component_valid((unsigned char *)argv[4], strlen(argv[4]))) return 2;
    int from = open(argv[1], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int to = open(argv[3], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    int error = from < 0 || to < 0 ? EBADF : fx_rename_noreplace(from, argv[2], to, argv[4]);
    if (from >= 0) close(from);
    if (to >= 0) close(to);
    printf("%d\n", fx_rename_status(error));
    return 0;
}
