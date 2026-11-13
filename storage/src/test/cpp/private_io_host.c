#define _GNU_SOURCE
#include "private_io.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

/* Owned temporary files only. Child probes genuine POSIX process locks, not a
 * Java overlapping-lock registry. No device/kernel-close-error claim. */
static int blocked_in_child_cmd(const char *path, int command) {
    pid_t child = fork(); assert(child >= 0);
    if (child == 0) {
        int fd = open(path, O_RDWR); if (fd < 0) _exit(10);
        struct flock lock = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 0 };
        int result = fcntl(fd, command, &lock);
        int blocked = result == -1 && (errno == EACCES || errno == EAGAIN);
        close(fd); _exit(blocked ? 0 : 11);
    }
    int status; assert(waitpid(child, &status, 0) == child);
    return WIFEXITED(status) && WEXITSTATUS(status) == 0;
}
static int blocked_in_child(const char *path) { return blocked_in_child_cmd(path, F_SETLK); }
static void lock_file(int fd) {
    struct flock lock = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 0 };
    assert(fcntl(fd, F_SETLK, &lock) == 0);
}
static void path(char *out, const char *root, const char *name) {
    assert(snprintf(out, FX_PRIVATE_PATH, "%s/%s", root, name) < FX_PRIVATE_PATH);
}
static void controlled_compaction_close_faults(const char *root) {
    for (int after = 0; after < 2; after++) {
        struct fx_private_gate local; assert(fx_private_init(&local) == 0);
        struct fx_private_lease parent, first, next, old;
        fx_private_lease_init(&parent); assert(fx_private_protect(&local, &parent, root) == 0);
        fx_private_lease_init(&first); assert(fx_private_control(&local, &first, &parent, "fault-old", 2) == 0);
        struct stat identity; assert(fx_private_stat(&first, &identity) == 0); assert(fx_private_close(&local, &first) == 0);
        fx_private_lease_init(&next); assert(fx_private_control(&local, &next, &parent, "fault-new", 2) == 0);
        fx_private_lease_init(&old); old.opened = 1;
        old.fd[0] = openat(parent.fd[0], "fault-old", O_PATH | O_NOFOLLOW | O_CLOEXEC); assert(old.fd[0] >= 0);
        assert(renameat(parent.fd[0], "fault-new", parent.fd[0], "fault-old") == 0);
        fx_private_snapshot_replaced(&local, &old);
        size_t index = 0; while (index < local.count && !(local.denied[index].dev == identity.st_dev && local.denied[index].ino == identity.st_ino)) index++;
        assert(index < local.count && local.denied[index].unlinked_snapshot);
        struct fx_private_lease *actual[] = { &parent, &next, &old };
        fx_private_compact_controls(&local, actual, 3); assert(!local.denied[index].retired); // Actual O_PATH still held.
        if (after) { assert(fx_private_close(&local, &old) == 0); old.failed_close = EIO; local.poisoned = 1; }
        else { old.failed_close = EIO; assert(fx_private_close(&local, &old) == EIO); }
        /* Controlled before/after close decorators, NOT kernel error injection. */
        fx_private_compact_controls(&local, actual, 3); assert(!local.denied[index].retired);
        assert(fx_private_close(&local, &next) == 0); assert(fx_private_close(&local, &parent) == 0);
        char filename[FX_PRIVATE_PATH]; path(filename, root, "fault-old"); assert(unlink(filename) == 0);
        assert(pthread_mutex_destroy(&local.mutex) == 0);
    }
    puts("PASS actual unlinked snapshot held metadata blocks retirement; controlled before/after close uncertainty never evicts");
}
struct claim_race { struct fx_private_gate *gate; struct fx_private_lease *parent; struct fx_private_lease lease; pthread_barrier_t *barrier; int result; };
static void *race_claim(void *input) {
    struct claim_race *race = input;
    fx_private_lease_init(&race->lease);
    (void)pthread_barrier_wait(race->barrier);
    race->result = fx_private_control(race->gate, &race->lease, race->parent, "record", 3);
    return NULL;
}
int main(void) {
    struct stat modeled = { .st_mode = S_IFDIR | 0755, .st_uid = 0, .st_gid = 0 };
    assert(fx_private_android_ancestor(&modeled) == 0);
    modeled.st_mode = S_IFDIR | 0771; modeled.st_uid = 1000; modeled.st_gid = 1000;
    assert(fx_private_android_ancestor(&modeled) == 0);
    modeled.st_mode = S_IFDIR | 0777; assert(fx_private_android_ancestor(&modeled) == EACCES);
    modeled.st_mode = S_IFDIR | 0771; modeled.st_gid = 9999; assert(fx_private_android_ancestor(&modeled) == EACCES);
    modeled.st_mode = S_IFDIR | 0755; modeled.st_uid = 9999; assert(fx_private_android_ancestor(&modeled) == EACCES);
    puts("PASS modeled Android ancestor permission policy (NOT device/UID/mount proof)");
    struct stat app = { .st_mode = S_IFDIR | 0700, .st_uid = 12345 };
    struct stat backup = { .st_mode = S_IFDIR | 0771, .st_uid = 12345 };
    assert(fx_private_android_child_permissions(&app, &backup, 12345) == 0);
    backup.st_mode = S_IFDIR | 0700; assert(fx_private_android_child_permissions(&app, &backup, 12345) == 0);
    backup.st_mode = S_IFDIR | 0777; assert(fx_private_android_child_permissions(&app, &backup, 12345) == EACCES);
    backup.st_mode = S_IFDIR | 0771; app.st_mode = S_IFDIR | 0755;
    assert(fx_private_android_child_permissions(&app, &backup, 12345) == EACCES);
    app.st_mode = S_IFDIR | 0700; backup.st_uid = 54321;
    assert(fx_private_android_child_permissions(&app, &backup, 12345) == EACCES);
    puts("PASS modeled own-UID0771 child requires SAME0700 app parent (NOT device proof)");
    char root[] = "/tmp/fx-private-native-XXXXXX"; assert(mkdtemp(root));
    controlled_compaction_close_faults(root);
    char owner[FX_PRIVATE_PATH], alias[FX_PRIVATE_PATH], data[FX_PRIVATE_PATH];
    char hidden[FX_PRIVATE_PATH], child[FX_PRIVATE_PATH], symlink_path[FX_PRIVATE_PATH], fifo[FX_PRIVATE_PATH];
    path(owner, root, "owner.lock"); path(alias, root, "alias"); path(data, root, "data");
    path(hidden, root, "private"); path(child, hidden, "record");
    path(symlink_path, root, "link"); path(fifo, root, "fifo");
    int owner_fd = open(owner, O_CREAT | O_EXCL | O_RDWR, 0600); assert(owner_fd >= 0);
    lock_file(owner_fd); assert(blocked_in_child(owner)); assert(link(owner, alias) == 0);
    struct fx_private_gate gate; assert(fx_private_init(&gate) == 0);
    struct fx_private_lease protected, refused, normal;
    fx_private_lease_init(&protected);
    assert(fx_private_protect(&gate, &protected, owner) == 0);
    assert(protected.ordinary_opens == 0 && protected.metadata_opens > 0);
    assert(fx_private_close(&gate, &protected) == 0);
    assert(blocked_in_child(owner)); /* Real O_PATH close preserved the original lock. */
    fx_private_lease_init(&refused);
    assert(fx_private_open_read(&gate, &refused, alias) == EACCES);
    assert(refused.ordinary_opens == 0);
    assert(fx_private_close(&gate, &refused) == 0); assert(blocked_in_child(owner));
    puts("PASS same-inode outside-name alias rejected before ordinary open; O_PATH close retains real process lock");

    assert(mkdir(hidden, 0700) == 0);
    int fd = open(child, O_CREAT | O_EXCL | O_WRONLY, 0600); assert(fd >= 0); assert(close(fd) == 0);
    fx_private_lease_init(&protected); assert(fx_private_protect(&gate, &protected, hidden) == 0);
    assert(fx_private_close(&gate, &protected) == 0);
    fx_private_lease_init(&refused); assert(fx_private_open_read(&gate, &refused, child) == EACCES);
    assert(refused.ordinary_opens == 0); assert(fx_private_close(&gate, &refused) == 0);
    assert(symlink(owner, symlink_path) == 0); assert(mkfifo(fifo, 0600) == 0);
    const char *invalid[] = { symlink_path, fifo, "/proc/self/fd/0", "/tmp/../tmp", "/tmp//test", "/tmp/", "relative" };
    for (unsigned i = 0; i < sizeof(invalid) / sizeof(invalid[0]); i++) {
        fx_private_lease_init(&refused); assert(fx_private_open_read(&gate, &refused, invalid[i]) != 0);
        assert(refused.ordinary_opens == 0); assert(fx_private_close(&gate, &refused) == 0);
    }
    puts("PASS protected ancestry, symlink/magic-link, special file and noncanonical requests refuse without ordinary opens");

    fd = open(data, O_CREAT | O_EXCL | O_RDWR, 0600); assert(fd >= 0);
    assert(write(fd, "abc\360\237\230\200xyz", 10) == 10); assert(close(fd) == 0);
    fx_private_lease_init(&normal); assert(fx_private_open_read(&gate, &normal, data) == 0);
    assert(normal.ordinary_opens == 1); struct stat before; assert(fx_private_stat(&normal, &before) == 0);
    unsigned char bytes[32]; ssize_t n;
    assert(fx_private_read(&normal, bytes, 3, 7, &n) == 0 && n == 3 && memcmp(bytes, "xyz", 3) == 0);
    assert(fx_private_read(&normal, bytes, sizeof(bytes), 10, &n) == 0 && n == 0);
    assert(unlink(data) == 0); /* Actual held object survives pathname replacement. */
    fd = open(data, O_CREAT | O_EXCL | O_WRONLY, 0600); assert(fd >= 0);
    assert(write(fd, "replacement", 11) == 11); assert(close(fd) == 0);
    struct stat after; assert(fx_private_stat(&normal, &after) == 0);
    assert(before.st_dev == after.st_dev && before.st_ino == after.st_ino);
    assert(fx_private_read(&normal, bytes, 3, 0, &n) == 0 && n == 3 && memcmp(bytes, "abc", 3) == 0);
    assert(fx_private_close(&gate, &normal) == 0); assert(fx_private_close(&gate, &normal) == 0);
    puts("PASS held same-object reopen, actual offset bytes/EOF and replacement separation");

    fx_private_lease_init(&normal); assert(fx_private_open_read(&gate, &normal, data) == 0);
    assert(fx_private_read(&normal, bytes, 32769, 0, &n) == EINVAL);
    assert(fx_private_read(&normal, bytes, 1, 0, &n) == EINVAL); /* No work after poison. */
    assert(fx_private_close(&gate, &normal) == 0);
    struct fx_private_lease member, control, duplicate;
    fx_private_lease_init(&member); assert(fx_private_protect(&gate, &member, hidden) == 0);
    fx_private_lease_init(&control); assert(fx_private_control(&gate, &control, &member, "record", 3) == 0);
    assert(blocked_in_child(child));
    assert(blocked_in_child_cmd(child, F_OFD_SETLK));
    int unrelated = open(child, O_RDWR); assert(unrelated >= 0);
    struct flock posix = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_len = 0 };
    assert(fcntl(unrelated, F_SETLK, &posix) == -1 && (errno == EACCES || errno == EAGAIN));
    assert(close(unrelated) == 0); assert(blocked_in_child(child));
    /* Models an ordinary factory whose wrapper allocation fails and closes before
     * returning. No actual OOME injection or native-owned descriptor export. */
    unrelated = open(child, O_RDONLY); assert(unrelated >= 0); assert(close(unrelated) == 0);
    int metadata_copy = open(child, O_PATH | O_NOFOLLOW | O_CLOEXEC); assert(metadata_copy >= 0);
    int metadata_dup = dup(metadata_copy); assert(metadata_dup >= 0);
    assert(close(metadata_copy) == 0); assert(close(metadata_dup) == 0);
    assert(blocked_in_child(child)); assert(blocked_in_child_cmd(child, F_OFD_SETLK));
    puts("PASS native OFD survives ordinary/opaque-wrapper-modeled/metadata-dup closes; same-process POSIX and child POSIX/OFD conflict");
    fx_private_lease_init(&duplicate);
    assert(fx_private_control(&gate, &duplicate, &member, "record", 0) == EBUSY);
    assert(duplicate.ordinary_opens == 0); assert(fx_private_close(&gate, &duplicate) == 0);
    assert(blocked_in_child(child));
    assert(fx_private_close(&gate, &control) == 0); assert(!blocked_in_child(child)); assert(!blocked_in_child_cmd(child, F_OFD_SETLK));
    pthread_barrier_t barrier; assert(pthread_barrier_init(&barrier, NULL, 2) == 0);
    struct claim_race races[2] = { { .gate = &gate, .parent = &member, .barrier = &barrier }, { .gate = &gate, .parent = &member, .barrier = &barrier } };
    pthread_t workers[2];
    for (unsigned i = 0; i < 2; i++) assert(pthread_create(&workers[i], NULL, race_claim, &races[i]) == 0);
    for (unsigned i = 0; i < 2; i++) assert(pthread_join(workers[i], NULL) == 0);
    assert((races[0].result == 0 && races[1].result == EBUSY) || (races[1].result == 0 && races[0].result == EBUSY));
    assert(races[0].lease.ordinary_opens + races[1].lease.ordinary_opens == 1);
    unsigned winner = races[0].result == 0 ? 0 : 1;
    assert(fx_private_close(&gate, &races[1 - winner].lease) == 0); assert(blocked_in_child(child));
    assert(fx_private_close(&gate, &races[winner].lease) == 0); assert(!blocked_in_child(child));
    assert(pthread_barrier_destroy(&barrier) == 0);
    puts("PASS concurrent owner contenders allocate exactly one ordinary FD; losing close preserves actual lock");
    struct fx_private_lease output, wrong, alias_probe;
    fx_private_lease_init(&output);
    assert(fx_private_register_content(&gate, &member, "archive-output", 12001) == 0);
    fx_private_lease_init(&wrong);
    assert(fx_private_control(&gate, &wrong, &member, "archive-output", 2) == EACCES);
    assert(wrong.ordinary_opens == 0); assert(fx_private_close(&gate, &wrong) == 0);
    assert(fx_private_create_content(&gate, &output, &member, "archive-output", 12002) == EACCES);
    assert(output.ordinary_opens == 0); assert(fx_private_close(&gate, &output) == 0);
    fx_private_lease_init(&output);
    assert(fx_private_create_content(&gate, &output, &member, "archive-output", 12001) == 0);
    char output_path[FX_PRIVATE_PATH], output_alias[FX_PRIVATE_PATH];
    path(output_path, hidden, "archive-output"); path(output_alias, hidden, "archive-alias");
    assert(link(output_path, output_alias) == 0);
    assert(fx_private_close(&gate, &output) == 0);
    fx_private_lease_init(&alias_probe);
    assert(fx_private_control(&gate, &alias_probe, &member, "archive-alias", 0) == EACCES);
    assert(alias_probe.ordinary_opens == 0); assert(fx_private_close(&gate, &alias_probe) == 0);
    fx_private_lease_init(&wrong);
    assert(fx_private_control(&gate, &wrong, &member, "archive-output", 0) == EACCES);
    assert(wrong.ordinary_opens == 0); assert(fx_private_close(&gate, &wrong) == 0);
    assert(unlink(output_alias) == 0); assert(unlink(output_path) == 0);
    puts("PASS producer registered before CREATE; wrong issuer/control/closed-output alias reads allocate zero ordinary FDs");
    assert(fx_private_close(&gate, &member) == 0);
    puts("PASS actual trusted control lock and duplicate refusal before ordinary FD preserves process lock");
    /* Controlled EBADF from exact test descriptor, not a kernel-after-effect fault. */
    fx_private_lease_init(&normal); assert(fx_private_open_read(&gate, &normal, data) == 0);
    int metadata = normal.fd[0]; assert(close(normal.fd[2]) == 0);
    assert(fx_private_close(&gate, &normal) == EBADF);
    assert(fcntl(metadata, F_GETFD) == -1 && errno == EBADF); /* Other resource settled. */
    fd = open(data, O_RDONLY); assert(fd >= 0);
    assert(fx_private_close(&gate, &normal) == EBADF); assert(fcntl(fd, F_GETFD) >= 0);
    assert(close(fd) == 0); fx_private_lease_init(&refused);
    assert(fx_private_open_read(&gate, &refused, data) == EIO && refused.ordinary_opens == 0);
    puts("PASS bounds/poison and sticky once-only close failure without reused-FD retry");

    assert(blocked_in_child(owner)); assert(close(owner_fd) == 0); assert(!blocked_in_child(owner));
    assert(unlink(alias) == 0); assert(unlink(owner) == 0); assert(unlink(data) == 0);
    assert(unlink(child) == 0); assert(rmdir(hidden) == 0); assert(unlink(symlink_path) == 0);
    assert(unlink(fifo) == 0); assert(rmdir(root) == 0); assert(pthread_mutex_destroy(&gate.mutex) == 0);
    return 0;
}
