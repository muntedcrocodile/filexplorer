#define _GNU_SOURCE
#include "private_io.h"
#include <jni.h>
#include <errno.h>
#include <limits.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <sys/vfs.h>
#include <linux/magic.h>
#include <dirent.h>

_Static_assert(offsetof(struct dirent64,d_reclen)==16 && offsetof(struct dirent64,d_type)==18 &&
    offsetof(struct dirent64,d_name)==19,"Selected Linux getdents64 record layout required");

/* Process singleton: no unregistered parallel gate can authorize another Local
 * backend. Native slots exist BEFORE any descriptor allocation. Even Java OOME or
 * cancelled return cannot hide/close an allocated descriptor in this bridge. */
#define FX_SLOTS 64
static pthread_mutex_t bridge = PTHREAD_MUTEX_INITIALIZER;
static struct fx_private_gate gate;
static struct fx_metadata_removal metadata_removals[FX_METADATA_REMOVALS];
static struct fx_private_tree_node tree_manifest[FX_PRIVATE_TREE_NODES];
static int tree_order[FX_PRIVATE_TREE_NODES],tree_scratch[FX_PRIVATE_TREE_NODES];
static int initialized;
static int active;
static int64_t serial;
static int64_t gate_id;
static struct { int64_t id, root, owner; } catalogs[8];
static struct { int64_t id, producer, consumer; int used; } managed_permits[64];
static struct { int64_t id; struct fx_private_lease lease; } slots[FX_SLOTS];
/* Owned per-slot getdents remainder. Never skip records at a page boundary or use
 * a caller-controlled directory offset. Fixed BSS, no large stack/allocation. */
static struct { unsigned char bytes[16384];size_t offset,length;int eof; } user_pages[FX_SLOTS];
static int64_t incomplete_tree_permit;
static int incomplete_disposition; /*0never,1attempted; reset ONLY whole physical retirement*/
static struct {int64_t id,catalog,anchor,owner,consumer,cap,reserved;int frozen,claim_attempted;} tree_catalog;
static struct {int64_t id;int node,used;} tree_permits[64];

static struct fx_private_lease *find(int64_t id) {
    if (!active || id <= 0) return NULL;
    for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id == id) return &slots[i].lease;
    return NULL;
}
static int path_bytes(JNIEnv *env, jbyteArray input, char *path) {
    if (!input) return EINVAL;
    jsize n = (*env)->GetArrayLength(env, input);
    if (n <= 0 || n > FX_PRIVATE_PATH) return EINVAL;
    (*env)->GetByteArrayRegion(env, input, 0, n, (jbyte *)path);
    if ((*env)->ExceptionCheck(env)) return EINVAL;
    if (memchr(path, 0, (size_t)n)) return EINVAL;
    path[n] = 0; return 0;
}
static void compact_confirmed_snapshots(void) {
    struct fx_private_lease *actual[FX_SLOTS]; size_t count = 0;
    for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id) actual[count++] = &slots[i].lease;
    fx_private_compact_controls(&gate, actual, count);
}
#define JNI(name) Java_dev_muntedcrocodile_filexplorer_storage_NativePrivateIo_##name
JNIEXPORT jlong JNICALL JNI(create0)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    int error = 0;
    if (active) error = EBUSY;
    else if (serial == INT64_MAX) error = EOVERFLOW;
    else {
        if (!initialized) { error = fx_private_init(&gate); if (!error) initialized = 1; }
        if (!error) { memset(&tree_catalog,0,sizeof(tree_catalog));memset(tree_permits,0,sizeof(tree_permits));memset(metadata_removals,0,sizeof(metadata_removals));gate.metadata=metadata_removals;gate.count = 0; gate.tree = tree_manifest; gate.tree_order=tree_order; gate.tree_count = 0; gate.tree_manifest_attempted=0;gate.tree_claim_attempted=0;gate.tree_read_attempted=0;gate.tree_incomplete_attempted=0; incomplete_tree_permit=0; incomplete_disposition=0; gate.tree_frozen = 0; gate.content_count = 0; gate.poisoned = 0; memset(catalogs, 0, sizeof(catalogs)); memset(managed_permits, 0, sizeof(managed_permits)); gate_id = ++serial; active = 1; }
    }
    int64_t result = error ? -(int64_t)error : gate_id;
    pthread_mutex_unlock(&bridge); return result;
}
JNIEXPORT jlong JNICALL JNI(reserve0)(JNIEnv *env, jobject self, jlong owner) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    int64_t result = -EBADF;
    if (active && gate_id == owner) {
        result = -ENOSPC;
        for (unsigned i = 0; i < FX_SLOTS; i++) if (!slots[i].id) {
            if (serial == INT64_MAX) { result = -EOVERFLOW; break; }
            fx_private_lease_init(&slots[i].lease);
            user_pages[i].offset=0;user_pages[i].length=0;user_pages[i].eof=0;
            result = slots[i].id = ++serial; break;
        }
    }
    pthread_mutex_unlock(&bridge); return result;
}
JNIEXPORT jint JNICALL JNI(open0)(JNIEnv *env, jobject self, jlong slot, jbyteArray input, jboolean protect) {
    (void)self;
    char path[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, path);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    error = lease ? (protect ? fx_private_protect(&gate, lease, path) : fx_private_open_read(&gate, lease, path)) : EBADF;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(child0)(JNIEnv *env, jobject self, jlong slot, jlong parent, jbyteArray input, jboolean create) {
    (void)self;
    char name[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, name);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent);
    error = lease && root ? fx_private_child(&gate, lease, root, name, create) : EBADF;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(control0)(JNIEnv *env, jobject self, jlong slot, jlong parent, jbyteArray input, jint mode) {
    (void)self;
    char name[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, name);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent);
    error = lease && root ? fx_private_control(&gate, lease, root, name, mode) : EBADF;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(stat0)(JNIEnv *env, jobject self, jlong slot, jboolean metadata, jlongArray output) {
    (void)self;
    if (!output || (*env)->GetArrayLength(env, output) != 16) return EINVAL;
    struct stat stat;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int error = lease ? (metadata ? fx_private_metadata_stat(lease, &stat) : fx_private_stat(lease, &stat)) : EBADF;
    pthread_mutex_unlock(&bridge);
    if (error) return error;
    const jlong facts[16] = { (jlong)stat.st_dev, (jlong)stat.st_ino, stat.st_mode, stat.st_nlink,
        stat.st_uid, stat.st_gid, stat.st_size, stat.st_blocks,
        stat.st_atim.tv_sec, stat.st_atim.tv_nsec, stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec,
        stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec, 0, 0 };
    /* A pending Java exception leaves the actual native lease in SAME slot. */
    (*env)->SetLongArrayRegion(env, output, 0, 16, facts);
    return 0;
}
JNIEXPORT jint JNICALL JNI(read0)(JNIEnv *env, jobject self, jlong slot, jbyteArray output, jint length, jlong offset) {
    (void)self;
    if (!output || length <= 0 || length > 32768 || (*env)->GetArrayLength(env, output) < length) return -EINVAL;
    unsigned char bytes[32768]; ssize_t n = 0;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int error = lease ? fx_private_read(lease, bytes, (size_t)length, offset, &n) : EBADF;
    pthread_mutex_unlock(&bridge);
    if (error) return -error;
    if (n > 0) (*env)->SetByteArrayRegion(env, output, 0, (jsize)n, (const jbyte *)bytes);
    memset(bytes, 0, sizeof(bytes));
    return (jint)n;
}
JNIEXPORT jint JNICALL JNI(write0)(JNIEnv *env, jobject self, jlong slot, jbyteArray input, jlong offset) {
    (void)self;
    if (!input || offset < 0) return -EINVAL;
    jsize length = (*env)->GetArrayLength(env, input);
    if (length <= 0 || length > 32768) return -EINVAL;
    unsigned char bytes[32768];
    (*env)->GetByteArrayRegion(env, input, 0, length, (jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) { memset(bytes, 0, sizeof(bytes)); return -EINVAL; }
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int error = !lease ? EBADF : lease->error;
    ssize_t n = -1;
    if (!error && lease->fd[2] < 0) error = EBADF;
    if (!error && lease->tree_node > 0 && (gate.tree_frozen || gate.tree[lease->tree_node-1].sealed || gate.tree[lease->tree_node-1].closed)) error = EACCES;
    if (!error) for (size_t i = 0; i < gate.content_count; i++) {
        if (gate.content[i].producer == slot && (gate.content[i].sealed || gate.content[i].frozen)) { error = EACCES; break; }
    }
    if (!error) { n = pwrite(lease->fd[2], bytes, (size_t)length, (off_t)offset); if (n < 0) error = errno; }
    if (error && lease && !lease->error) lease->error = error;
    pthread_mutex_unlock(&bridge);
    memset(bytes, 0, sizeof(bytes)); return error ? -error : (jint)n;
}
JNIEXPORT jint JNICALL JNI(force0)(JNIEnv *env, jobject self, jlong slot) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int error = !lease ? EBADF : lease->error;
    if (!error && lease->fd[2] < 0) error = EBADF;
    if (!error && fsync(lease->fd[2])) error = errno;
    if (error && lease && !lease->error) lease->error = error;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(closeSlot0)(JNIEnv *env, jobject self, jlong slot) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int busy = 0;
    for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == slot && gate.content[i].readers) busy = 1;
    /* Negative EBUSY is an explicit NO-CLOSE dependency refusal, distinct from a
     * positive raw close errno. It never upgrades an attempted uncertain close. */
    int error = busy ? -EBUSY : (lease ? fx_private_close(&gate, lease) : EBADF);
    if (!error && lease) {
        for (size_t i = 0; i < gate.content_count; i++) {
            if (gate.content[i].producer == slot) gate.content[i].writer_closed = 1;
            if (gate.content[i].disposition_slot == slot && gate.content[i].disposition == 2) gate.content[i].disposition_dir_closed = 1;
        }
    }
    if (!error && lease) {
        for(unsigned i=0;i<FX_METADATA_REMOVALS;i++){struct fx_metadata_removal *m=&metadata_removals[i];
            if(m->phase>0&&m->phase<3){if(m->file==slot)m->file_closed=1;if(m->directory==slot)m->directory_closed=1;
                if(m->phase==2&&m->file_closed&&m->directory_closed){m->phase=3;gate.denied[m->control_index].metadata_busy=0;gate.denied[m->control_index].retired=1;}}}
    }
    if (!error && lease) {
        for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id == slot) {
            if(user_pages[i].length)memset(&user_pages[i],0,sizeof(user_pages[i]));
            slots[i].id = 0; break;
        }
        compact_confirmed_snapshots();
    }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(closeGate0)(JNIEnv *env, jobject self, jlong owner) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    int error = 0;
    if (!active || gate_id != owner) error = EBADF;
    else {
        for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id) { error = EBUSY; break; }
        if (!error) { active = 0; gate_id = 0; }
    }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jlong JNICALL JNI(facts0)(JNIEnv *env, jobject self, jlong owner) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    int64_t result = -EBADF;
    if (active && gate_id == owner) {
        unsigned count = 0;
        for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id) count++;
        result = ((int64_t)(unsigned)gate.poisoned << 32) | count;
    }
    pthread_mutex_unlock(&bridge); return result;
}

JNIEXPORT jint JNICALL JNI(boot0)(JNIEnv *env, jobject self, jlong slot, jbyteArray output) {
    (void)self;
    if (!output || (*env)->GetArrayLength(env, output) != 38) return -EINVAL;
    unsigned char bytes[38] = {0}; ssize_t n = 0; size_t total = 0;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot);
    int error = lease ? fx_private_open_read(&gate, lease, "/proc/sys/kernel/random/boot_id") : EBADF;
    struct statfs fs;
    if (!error && fstatfs(lease->fd[2], &fs)) error = errno;
    if (!error && fs.f_type != PROC_SUPER_MAGIC) error = ENOTSUP;
    /* Fixed known kernel record; at most38 actual bytes, two calls for valid37B.
     * No second path open, lazy file helper, caller override or random fallback. */
    while (!error && total < sizeof(bytes)) {
        error = fx_private_read(lease, bytes + total, sizeof(bytes) - total, (int64_t)total, &n);
        if (error || n == 0) break;
        total += (size_t)n;
    }
    if (!error && (total != 37 || n != 0 || bytes[36] != '\n')) error = EINVAL;
    if (error && lease && !lease->error) lease->error = error;
    pthread_mutex_unlock(&bridge);
    if (!error) (*env)->SetByteArrayRegion(env, output, 0, (jsize)total, (jbyte *)bytes);
    memset(bytes, 0, sizeof(bytes));
    return error ? -error : (jint)total;
}

JNIEXPORT jint JNICALL JNI(directory0)(JNIEnv *env, jobject self, jlong slot, jlong parent) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent);
    int error = 0; struct stat stat;
    if (!lease || !root || root->error || root->fd[0] < 0 || gate.poisoned) error = EBADF;
    else if (lease->opened) error = EALREADY;
    else if (fstat(root->fd[0], &stat)) error = errno;
    else if (!S_ISDIR(stat.st_mode)) error = ENOTDIR;
    else {
        lease->opened = 1;
        char path[64]; int n = snprintf(path, sizeof(path), "/proc/self/fd/%d", root->fd[0]);
        if (n <= 0 || (size_t)n >= sizeof(path)) error = EOVERFLOW;
        else {
            lease->fd[2] = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK, 0);
            if (lease->fd[2] < 0) error = errno; else lease->ordinary_opens++;
        }
    }
    if (error && lease && !lease->error) lease->error = error;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(replace0)(JNIEnv *env, jobject self, jlong parent, jlong source, jlong target_slot, jbyteArray from, jbyteArray to) {
    (void)self;
    char old_name[FX_PRIVATE_PATH + 1], new_name[FX_PRIVATE_PATH + 1];
    int error = path_bytes(env, from, old_name);
    if (!error) error = path_bytes(env, to, new_name);
    if (error) return error;
    if (strchr(old_name, '/') || strchr(new_name, '/') || !strcmp(old_name, ".") || !strcmp(old_name, "..") ||
        !strcmp(new_name, ".") || !strcmp(new_name, "..") || !strcmp(old_name, new_name) || strlen(old_name) > 255 || strlen(new_name) > 255) return EINVAL;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *root = find(parent), *src = find(source), *target = find(target_slot);
    struct stat held, named, prior;
    if (!root || !src || !target || root->error || src->error || gate.poisoned || target->opened) error = EBADF;
    else if (fstat(src->fd[2], &held) || fstatat(root->fd[0], old_name, &named, AT_SYMLINK_NOFOLLOW)) error = errno;
    else if (fx_private_content_inode(&gate, &held, 0)) error = EACCES;
    else if (held.st_dev != named.st_dev || held.st_ino != named.st_ino || !S_ISREG(named.st_mode)) error = ESTALE;
    else {
        struct stat parent_stat;
        if (fstat(root->fd[0], &parent_stat)) error = errno;
        else if (fx_private_content_name(&gate, &parent_stat, new_name) >= 0 ||
            fx_private_metadata_name(&gate, &parent_stat, old_name) ||
            fx_private_metadata_name(&gate, &parent_stat, new_name)) error = EACCES;
        target->opened = 1;
        if (!error) target->fd[0] = (int)syscall(SYS_openat, root->fd[0], new_name, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0);
        if (!error && target->fd[0] < 0 && errno != ENOENT) error = errno;
        else if (!error && target->fd[0] >= 0) {
            target->metadata_opens++;
            if (fstat(target->fd[0], &prior)) error = errno;
            else if (!S_ISREG(prior.st_mode)) error = ENOTSUP;
            else if (fx_private_content_inode(&gate, &prior, 0)) error = EACCES;
            else for (size_t i = 0; i < gate.count; i++) {
                if (!gate.denied[i].retired && gate.denied[i].dev == prior.st_dev && gate.denied[i].ino == prior.st_ino &&
                    (gate.denied[i].active_control || gate.denied[i].metadata_busy)) { error = EBUSY; break; }
            }
        }
        /* Private exclusive-owner boundary: fstatat is NOT an atomic conditional
         * rename. No user target or same-UID adversary safety claim. */
        if (!error && renameat(root->fd[0], old_name, root->fd[0], new_name)) error = errno;
        if (!error && target->fd[0] >= 0) fx_private_snapshot_replaced(&gate, target);
    }
    if (error && target && !target->error) target->error = error;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(probe0)(JNIEnv *env, jobject self, jlong slot, jlong parent, jbyteArray input) {
    (void)self;
    char name[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, name);
    if (error) return error;
    if (strchr(name, '/') || !strcmp(name, ".") || !strcmp(name, "..") || strlen(name) > 255) return EINVAL;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent);
    if (!lease || !root || root->error || root->fd[0] < 0 || gate.poisoned) error = EBADF;
    else if (lease->opened) error = EALREADY;
    else {
        lease->opened = 1;
        lease->fd[0] = (int)syscall(SYS_openat, root->fd[0], name, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0);
        if (lease->fd[0] < 0) error = errno;
        else lease->metadata_opens++;
    }
    if (error && error != ENOENT && lease && !lease->error) lease->error = error;
    pthread_mutex_unlock(&bridge); return error;
}

JNIEXPORT jint JNICALL JNI(contentCreate0)(JNIEnv *env, jobject self, jlong slot, jlong parent, jbyteArray input) {
    (void)self; char name[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, name);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent);
    if (!lease || !root) error = EBADF;
    else {
        error = fx_private_register_content(&gate, root, name, slot);
        if (!error) error = fx_private_create_content(&gate, lease, root, name, slot);
    }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(contentSeal0)(JNIEnv *env, jobject self, jlong slot, jlongArray expected, jbyteArray digest) {
    (void)self;
    if (!expected || !digest || (*env)->GetArrayLength(env, expected) != 16 || (*env)->GetArrayLength(env, digest) != 32) return EINVAL;
    jlong values[16]; unsigned char hash[32];
    (*env)->GetLongArrayRegion(env, expected, 0, 16, values);
    (*env)->GetByteArrayRegion(env, digest, 0, 32, (jbyte *)hash);
    if ((*env)->ExceptionCheck(env)) return EINVAL;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot); struct stat actual; int error = 0;
    if (!lease || lease->error || gate.poisoned) error = EBADF;
    else if (fstat(lease->fd[2], &actual)) error = errno;
    else if ((jlong)actual.st_dev != values[0] || (jlong)actual.st_ino != values[1] || actual.st_size != values[6] ||
        actual.st_mtim.tv_sec != values[10] || actual.st_mtim.tv_nsec != values[11] || actual.st_ctim.tv_sec != values[12] || actual.st_ctim.tv_nsec != values[13]) error = ESTALE;
    else {
        error = EACCES;
        for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == slot && gate.content[i].created == 1 && !gate.content[i].sealed) {
            gate.content[i].sealed = 1; gate.content[i].sealed_stat = actual; memcpy(gate.content[i].sha256, hash, 32); error = 0; break;
        }
    }
    pthread_mutex_unlock(&bridge); memset(hash, 0, sizeof(hash)); return error;
}
JNIEXPORT jint JNICALL JNI(androidRoot0)(JNIEnv *env, jobject self, jlong slot, jlong anchor_slot, jbyteArray package_bytes, jint uid, jbyteArray path_bytes_input) {
    (void)self; char package[FX_PRIVATE_PATH + 1], path[FX_PRIVATE_PATH + 1];
    int error = path_bytes(env, package_bytes, package);
    if (!error) error = path_bytes(env, path_bytes_input, path);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *anchor = find(anchor_slot);
    error = lease && anchor ? fx_private_android_root(&gate, lease, anchor, package, uid, path) : EBADF;
    pthread_mutex_unlock(&bridge); return error;
}

static int borrow_content(int64_t slot, int64_t producer, int role, int64_t catalog, int64_t consumer) {
    struct fx_private_lease *reader = find(slot), *output = find(producer);
    struct fx_private_content *content = NULL;
    for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == producer) { content = &gate.content[i]; break; }
    int error = 0; struct stat actual;
    if (!reader || !output || !content || gate.poisoned || reader->opened || output->error) error = EBADF;
    else if (content->role != role || (role == 2 && (content->catalog != catalog || content->consumer != consumer || content->consumer_frozen))) error = EACCES;
    else if (content->created != 1 || !content->sealed || content->frozen || content->readers >= 32) error = EACCES;
    else if (fstat(output->fd[2], &actual)) error = errno;
    else if (actual.st_dev != content->dev || actual.st_ino != content->ino) error = ESTALE;
    else {
        reader->opened = 1;
        char path[64]; int n = snprintf(path, sizeof(path), "/proc/self/fd/%d", output->fd[2]);
        if (n <= 0 || (size_t)n >= sizeof(path)) error = EOVERFLOW;
        else {
            reader->fd[2] = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC | O_NONBLOCK, 0);
            if (reader->fd[2] < 0) error = errno;
            else { reader->ordinary_opens++; reader->borrowed_from = producer; content->readers++; }
        }
    }
    if (error && reader && !reader->error) reader->error = error;
    return error;
}
JNIEXPORT jint JNICALL JNI(contentBorrow0)(JNIEnv *env, jobject self, jlong slot, jlong producer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = borrow_content(slot, producer, 1, 0, 0);
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(contentFreeze0)(JNIEnv *env, jobject self, jlong producer) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge); int error = EBADF;
    for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == producer) { gate.content[i].frozen = 1; error = 0; break; }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(androidChild0)(JNIEnv *env, jobject self, jlong slot, jlong parent, jint uid) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    struct fx_private_lease *child = find(slot), *app = find(parent); struct stat p, c;
    int error = !child || !app || uid < 0 || (uid_t)uid != getuid() ? EPERM : 0;
    if (!error) error = fx_private_metadata_stat(app, &p);
    if (!error) error = fx_private_metadata_stat(child, &c);
    if (!error) error = fx_private_android_child_permissions(&p, &c, (uid_t)uid);
    pthread_mutex_unlock(&bridge); return error;
}

static int valid_catalog(int64_t id) {
    for (unsigned i = 0; i < 8; i++) if (catalogs[i].id == id) {
        struct fx_private_lease *root = find(catalogs[i].root), *owner = find(catalogs[i].owner);
        return root && owner && !root->error && !owner->error && root->fd[0] >= 0 && owner->fd[2] >= 0 && owner->control_mode == 3 && owner->control_claim >= 0;
    }
    return 0;
}
JNIEXPORT jlong JNICALL JNI(managedSession0)(JNIEnv *env, jobject self, jlong root_id, jlong owner_id) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int64_t result = -EACCES;
    struct fx_private_lease *root = find(root_id), *owner = find(owner_id);
    struct stat root_stat;
    if (root && owner && !root->error && !owner->error && owner->control_mode == 3 && owner->control_claim >= 0 && root->fd[0] >= 0 && owner->fd[2] >= 0 &&
        fstat(root->fd[0], &root_stat) == 0 && root_stat.st_dev == owner->parent_dev && root_stat.st_ino == owner->parent_ino) {
        result = -ENOSPC;
        for (unsigned i = 0; i < 8; i++) {
            if (catalogs[i].id && catalogs[i].owner == owner_id) { result = -EEXIST; break; }
            if (!catalogs[i].id) { if (serial == INT64_MAX) { result = -EOVERFLOW; break; }
                catalogs[i].id = result = ++serial; catalogs[i].root = root_id; catalogs[i].owner = owner_id; break; }
        }
    }
    pthread_mutex_unlock(&bridge); return result;
}
JNIEXPORT jint JNICALL JNI(managedCreate0)(JNIEnv *env, jobject self, jlong session, jlong slot, jlong parent, jbyteArray input) {
    (void)self; char name[FX_PRIVATE_PATH + 1]; int error = path_bytes(env, input, name);
    if (error) return error;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot), *root = find(parent); int exact = 0;
    for (unsigned i = 0; i < 8; i++) if (catalogs[i].id == session && catalogs[i].root == parent) exact = 1;
    if (!lease || !root || !valid_catalog(session) || !exact) error = EACCES;
    else { error = fx_private_register_managed_content(&gate, root, name, slot, session);
        if (!error) error = fx_private_create_content(&gate, lease, root, name, slot); }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jlong JNICALL JNI(managedClaim0)(JNIEnv *env, jobject self, jlong session, jlong producer, jlong total) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int64_t result = -EACCES;
    if (valid_catalog(session) && total > 0) for (size_t i = 0; i < gate.content_count; i++) {
        struct fx_private_content *c = &gate.content[i];
        if (c->producer == producer && c->role == 2 && c->catalog == session && c->sealed && !c->frozen && !c->consumer) {
            if (serial == INT64_MAX) result = -EOVERFLOW;
            else { c->consumer = result = ++serial; c->consumer_cap = total; c->consumer_reserved = 0; }
            break;
        }
    }
    pthread_mutex_unlock(&bridge); return result;
}
JNIEXPORT jlong JNICALL JNI(managedPermit0)(JNIEnv *env, jobject self, jlong session, jlong producer, jlong consumer, jlong cap) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int64_t result = -EACCES;
    if (valid_catalog(session) && cap > 0) for (size_t i = 0; i < gate.content_count; i++) {
        struct fx_private_content *c = &gate.content[i];
        if (c->producer == producer && c->role == 2 && c->catalog == session && c->consumer == consumer && !c->consumer_frozen && !c->frozen && cap <= c->consumer_cap - c->consumer_reserved) {
            result = -ENOSPC;
            for (unsigned k = 0; k < 64; k++) if (!managed_permits[k].id || managed_permits[k].used) {
                if (serial == INT64_MAX) { result = -EOVERFLOW; break; }
                c->consumer_reserved += cap; managed_permits[k].id = result = ++serial;
                managed_permits[k].producer = producer; managed_permits[k].consumer = consumer; managed_permits[k].used = 0; break;
            }
            break;
        }
    }
    pthread_mutex_unlock(&bridge); return result;
}
JNIEXPORT jint JNICALL JNI(managedBorrow0)(JNIEnv *env, jobject self, jlong session, jlong slot, jlong producer, jlong consumer, jlong permit) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int error = EACCES;
    if (valid_catalog(session)) for (unsigned i = 0; i < 64; i++) {
        if (managed_permits[i].id == permit && managed_permits[i].producer == producer && managed_permits[i].consumer == consumer && !managed_permits[i].used) {
            managed_permits[i].used = 1; error = borrow_content(slot, producer, 2, session, consumer); break;
        }
    }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(managedFreeze0)(JNIEnv *env, jobject self, jlong session, jlong producer, jlong consumer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int error = EACCES;
    if (consumer > 0) for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == producer && gate.content[i].catalog == session && gate.content[i].consumer == consumer) { gate.content[i].consumer_frozen = 1; error = 0; break; }
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(listNames0)(JNIEnv *env, jobject self, jlong slot, jint max_entries, jbyteArray output) {
    (void)self;
    if (max_entries <= 0 || max_entries > 4096 || !output || (*env)->GetArrayLength(env, output) != max_entries * 257) return -EINVAL;
    pthread_mutex_lock(&bridge);
    struct fx_private_lease *lease = find(slot); struct stat before, after;
    int error = !lease || lease->error || lease->fd[2] < 0 ? EBADF : 0;
    if (!error && fstat(lease->fd[2], &before)) error = errno;
    if (!error && !S_ISDIR(before.st_mode)) error = ENOTDIR;
    unsigned char buffer[16384]; size_t used = 0; unsigned entries = 0, calls = 0;
    while (!error) {
        if (++calls > (unsigned)max_entries + 3) { error = EOVERFLOW; break; }
        ssize_t n = syscall(SYS_getdents64, lease->fd[2], buffer, sizeof(buffer));
        if (n < 0) { error = errno; break; }
        if (!n) break;
        if ((size_t)n > sizeof(buffer)) { error = EIO; break; }
        size_t offset = 0;
        while (offset < (size_t)n) {
            /* linux_dirent64 fixed header: ino8/off8/reclen2/type1/name. Use memcpy,
             * never cast an unaligned variable record or trust d_type for identity. */
            if ((size_t)n - offset < 20) { error = EIO; break; }
            uint16_t record; memcpy(&record, buffer + offset + 16, sizeof(record));
            if (record < 20 || record > (size_t)n - offset) { error = EIO; break; }
            unsigned char *name = buffer + offset + 19;
            size_t len = strnlen((const char *)name, record - 19);
            if (!len || len > 255 || len == (size_t)record - 19 || memchr(name, '/', len)) { error = EIO; break; }
            if (!((len == 1 && name[0] == '.') || (len == 2 && name[0] == '.' && name[1] == '.'))) {
                if (++entries > (unsigned)max_entries || used + len + 2 > (size_t)max_entries * 257) { error = EOVERFLOW; break; }
                unsigned char size[2] = { (unsigned char)(len >> 8), (unsigned char)len };
                (*env)->SetByteArrayRegion(env, output, (jsize)used, 2, (jbyte *)size);
                (*env)->SetByteArrayRegion(env, output, (jsize)(used + 2), (jsize)len, (jbyte *)name);
                if ((*env)->ExceptionCheck(env)) { error = EIO; break; }
                used += len + 2;
            }
            offset += record;
        }
    }
    if (!error && fstat(lease->fd[2], &after)) error = errno;
    if (!error && (before.st_dev != after.st_dev || before.st_ino != after.st_ino || before.st_mode != after.st_mode ||
        before.st_uid != after.st_uid || before.st_gid != after.st_gid || before.st_nlink != after.st_nlink || before.st_size != after.st_size ||
        before.st_mtim.tv_sec != after.st_mtim.tv_sec || before.st_mtim.tv_nsec != after.st_mtim.tv_nsec ||
        before.st_ctim.tv_sec != after.st_ctim.tv_sec || before.st_ctim.tv_nsec != after.st_ctim.tv_nsec)) error = ESTALE;
    if (error && lease && !lease->error) lease->error = error;
    memset(buffer, 0, sizeof(buffer)); pthread_mutex_unlock(&bridge);
    return error ? -error : (jint)used;
}

/* Caller holds bridge; role and original session/consumer are never caller paths. */
static int dispose_content(int64_t producer, int64_t parent, int64_t slot, int role, int64_t catalog, int64_t consumer) {
    struct fx_private_content *c = NULL;
    for (size_t i = 0; i < gate.content_count; i++) if (gate.content[i].producer == producer) { c = &gate.content[i]; break; }
    struct fx_private_lease *root = find(parent), *closing = find(slot); struct stat directory, target;
    int error = 0;
    if (!c || !root || !closing || gate.poisoned || root->error || closing->opened || c->role != role || c->created != 1 || !c->sealed || !c->frozen || !c->writer_closed || c->readers || c->disposition) error = EACCES;
    else if (role == 2 && (!valid_catalog(catalog) || c->catalog != catalog || c->consumer != consumer || (consumer && !c->consumer_frozen))) error = EACCES;
    else if (fstat(root->fd[0], &directory)) error = errno;
    else if (directory.st_dev != c->root_dev || directory.st_ino != c->root_ino) error = ESTALE;
    else {
        c->disposition = 1; c->disposition_slot = slot; closing->opened = 1; // BEFORE effect. Never replay on unknown/missing.
        if (fstatat(root->fd[0], c->name, &target, AT_SYMLINK_NOFOLLOW)) error = errno;
        else if (!S_ISREG(target.st_mode) || target.st_dev != c->dev || target.st_ino != c->ino || target.st_nlink != 1 ||
            target.st_size != c->sealed_stat.st_size || target.st_mode != c->sealed_stat.st_mode || target.st_uid != c->sealed_stat.st_uid || target.st_gid != c->sealed_stat.st_gid ||
            target.st_mtim.tv_sec != c->sealed_stat.st_mtim.tv_sec || target.st_mtim.tv_nsec != c->sealed_stat.st_mtim.tv_nsec ||
            target.st_ctim.tv_sec != c->sealed_stat.st_ctim.tv_sec || target.st_ctim.tv_nsec != c->sealed_stat.st_ctim.tv_nsec) error = ESTALE;
        else {
            char path[64]; int n = snprintf(path, sizeof(path), "/proc/self/fd/%d", root->fd[0]);
            if (n <= 0 || (size_t)n >= sizeof(path)) error = EOVERFLOW;
            else {
                closing->fd[2] = (int)syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NONBLOCK, 0);
                if (closing->fd[2] < 0) error = errno;
                else {
                    closing->ordinary_opens++;
                    /* Exclusive private-owner trust boundary: stat+unlink does NOT
                     * atomically exclude malicious same-UID namespace replacement. */
                    if (unlinkat(root->fd[0], c->name, 0)) error = errno;
                    else if (fsync(closing->fd[2])) error = errno;
                    else c->disposition = 2;
                }
            }
        }
    }
    if (error && closing && !closing->error) closing->error = error;
    return error;
}
JNIEXPORT jint JNICALL JNI(contentDispose0)(JNIEnv *env, jobject self, jlong producer, jlong parent, jlong slot) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = dispose_content(producer, parent, slot, 1, 0, 0);
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(managedDispose0)(JNIEnv *env, jobject self, jlong session, jlong producer, jlong parent, jlong slot, jlong consumer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge); int exact = 0;
    for (unsigned i = 0; i < 8; i++) if (catalogs[i].id == session && catalogs[i].root == parent) exact = 1;
    int error = exact ? dispose_content(producer, parent, slot, 2, session, consumer) : EACCES;
    pthread_mutex_unlock(&bridge); return error;
}
static int confirm_disposed(int64_t producer, int role, int64_t catalog) {
    int error = EACCES;
    for (size_t i = 0; i < gate.content_count; i++) {
        struct fx_private_content *c = &gate.content[i];
        if (c->producer == producer && c->role == role && (role != 2 || (valid_catalog(catalog) && c->catalog == catalog)) && c->disposition == 2 && c->disposition_dir_closed && c->writer_closed && !c->readers) {
            c->disposition = 3; error = 0; break;
        }
    }
    return error;
}
JNIEXPORT jint JNICALL JNI(contentDisposed0)(JNIEnv *env, jobject self, jlong producer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = confirm_disposed(producer, 1, 0); pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(managedDisposed0)(JNIEnv *env, jobject self, jlong session, jlong producer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = confirm_disposed(producer, 2, session); pthread_mutex_unlock(&bridge); return error;
}
static int retire_disposed(int64_t producer, int role, int64_t catalog) {
    int error = EACCES;
    for (size_t i = 0; i < gate.content_count; i++) {
        struct fx_private_content *c = &gate.content[i];
        if (c->producer == producer && c->role == role && (role != 2 || (valid_catalog(catalog) && c->catalog == catalog)) && c->disposition == 3 && c->writer_closed && !c->readers) {
            /* A separate captured metadata opening is not a borrowed reader. Do
             * not forget its inode denial while any actual native description
             * remains, even when it is only O_PATH. Unknown fstat retains too. */
            error = 0;
            for (unsigned s = 0; s < FX_SLOTS && !error; s++) if (slots[s].id) {
                for (unsigned f = 0; f < 3; f++) if (slots[s].lease.fd[f] >= 0) {
                    struct stat held;
                    if (fstat(slots[s].lease.fd[f], &held)) { error = errno; break; }
                    if (held.st_dev == c->dev && held.st_ino == c->ino) { error = EBUSY; break; }
                }
            }
            if (error) break;
            error = EACCES;
            for (size_t k = 0; k < gate.count; k++) {
                if (!gate.denied[k].retired && gate.denied[k].dev == c->dev && gate.denied[k].ino == c->ino) {
                    if (gate.denied[k].active_control || gate.denied[k].pinned || gate.denied[k].aliases) { error = EBUSY; break; }
                    gate.denied[k].retired = 1; error = 0;
                }
            }
            if (!error) {
                c->disposition = 4;
                for (unsigned k = 0; k < 64; k++) if (managed_permits[k].producer == producer) memset(&managed_permits[k], 0, sizeof(managed_permits[k]));
            }
            break;
        }
    }
    return error;
}
JNIEXPORT jint JNICALL JNI(contentRetired0)(JNIEnv *env, jobject self, jlong producer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = retire_disposed(producer, 1, 0); pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(managedRetired0)(JNIEnv *env, jobject self, jlong session, jlong producer) {
    (void)env; (void)self; pthread_mutex_lock(&bridge);
    int error = retire_disposed(producer, 2, session); pthread_mutex_unlock(&bridge); return error;
}

JNIEXPORT jint JNICALL JNI(treeCreate0)(JNIEnv *env,jobject self,jlong slot,jlong anchor,jint parent,jbyteArray name,jboolean directory) {
    (void)self; char raw[FX_PRIVATE_PATH+1]; int error=path_bytes(env,name,raw); if(error) return error;
    pthread_mutex_lock(&bridge); struct fx_private_lease *l=find(slot),*a=find(anchor);
    error=l&&a?fx_private_tree_create(&gate,l,a,parent,raw,directory,slot):EBADF;
    pthread_mutex_unlock(&bridge); return error;
}
JNIEXPORT jint JNICALL JNI(treeNode0)(JNIEnv *env,jobject self,jlong slot) {
    (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);
    int result=l&&l->tree_node>0?l->tree_node-1:-1;pthread_mutex_unlock(&bridge);return result;
}
JNIEXPORT jint JNICALL JNI(treeStat0)(JNIEnv *env,jobject self,jint node,jlongArray out) {
    (void)self; if(!out || (*env)->GetArrayLength(env,out)!=16) return EINVAL;
    pthread_mutex_lock(&bridge); int error=node<0||(size_t)node>=gate.tree_count||gate.tree[node].created!=1?EACCES:0;
    struct stat s; if(!error) s=gate.tree[node].actual;pthread_mutex_unlock(&bridge);if(error)return error;
    jlong v[16]={s.st_dev,s.st_ino,s.st_mode,s.st_nlink,s.st_uid,s.st_gid,s.st_size,s.st_blocks,s.st_atim.tv_sec,s.st_atim.tv_nsec,s.st_mtim.tv_sec,s.st_mtim.tv_nsec,s.st_ctim.tv_sec,s.st_ctim.tv_nsec,0,0};
    (*env)->SetLongArrayRegion(env,out,0,16,v);return 0;
}
JNIEXPORT jint JNICALL JNI(treeSeal0)(JNIEnv *env,jobject self,jlong slot,jlongArray expected,jbyteArray digest) {
    (void)self;if(!expected||(*env)->GetArrayLength(env,expected)!=16||!digest||(*env)->GetArrayLength(env,digest)!=32)return EINVAL;
    unsigned char hash[32];(*env)->GetByteArrayRegion(env,digest,0,32,(jbyte*)hash);
    jlong v[16];(*env)->GetLongArrayRegion(env,expected,0,16,v);if((*env)->ExceptionCheck(env))return EINVAL;
    pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);struct stat s;int error=EACCES;
    if(l&&!l->error&&l->tree_node>0&&!fstat(l->fd[2],&s)&&S_ISREG(s.st_mode)&&s.st_nlink==1&&s.st_dev==(dev_t)v[0]&&s.st_ino==(ino_t)v[1]&&s.st_size==v[6]&&s.st_mtim.tv_sec==v[10]&&s.st_mtim.tv_nsec==v[11]&&s.st_ctim.tv_sec==v[12]&&s.st_ctim.tv_nsec==v[13]) {
        struct fx_private_tree_node *n=&gate.tree[l->tree_node-1];if(n->created==1&&!n->sealed){n->actual=s;memcpy(n->sha256,hash,32);n->sealed=1;error=0;}
    }
    pthread_mutex_unlock(&bridge);return error;
}

static int tree_less(int a,int b){
 struct fx_private_tree_node *x=&gate.tree[a],*y=&gate.tree[b];
 return x->parent==y->parent?strcmp(x->name,y->name)<0:x->parent<y->parent;
}
static void tree_index(void){
 for(size_t i=0;i<gate.tree_count;i++)tree_order[i]=(int)i;
 for(size_t width=1;width<gate.tree_count;width*=2){
  for(size_t start=0;start<gate.tree_count;start+=2*width){
   size_t mid=start+width<gate.tree_count?start+width:gate.tree_count,end=start+2*width<gate.tree_count?start+2*width:gate.tree_count;
   size_t left=start,right=mid,out=start;
   while(left<mid||right<end){if(right==end||(left<mid&&tree_less(tree_order[left],tree_order[right])))tree_scratch[out++]=tree_order[left++];else tree_scratch[out++]=tree_order[right++];}
  }
  memcpy(tree_order,tree_scratch,gate.tree_count*sizeof(int));
 }
}
JNIEXPORT jint JNICALL JNI(treeFreeze0)(JNIEnv *env,jobject self,jlong anchor) {
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *a=find(anchor);struct stat s;int error=0;gate.tree_manifest_attempted=1;
 if(!a || a->error || gate.poisoned || gate.tree_frozen || !gate.tree_count)error=EACCES;
 else if(fstat(a->fd[0],&s) || s.st_dev!=gate.tree_parent_dev || s.st_ino!=gate.tree_parent_ino)error=ESTALE;
 else {gate.tree_frozen=1;for(size_t i=0;i<gate.tree_count;i++)if(gate.tree[i].created!=1 || !gate.tree[i].closed || (!gate.tree[i].directory&&!gate.tree[i].sealed)){error=EACCES;break;}}
 if(!error)tree_index();
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeInspect0)(JNIEnv *env,jobject self,jlong slot,jlong anchor,jint node) {
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(anchor);
 int error=l&&a?fx_private_tree_inspect(&gate,l,a,node,0):EBADF;pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeFinish0)(JNIEnv *env,jobject self) {
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=gate.tree_frozen==1&&!gate.poisoned?0:EACCES;
 for(size_t i=0;!error&&i<gate.tree_count;i++)if(!gate.tree[i].validated)error=EACCES;
 if(!error){gate.tree_frozen=2;}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeEntry0)(JNIEnv *env,jobject self,jint node,jintArray facts,jbyteArray digest) {
 (void)self;if(!facts||!digest||(*env)->GetArrayLength(env,facts)!=2||(*env)->GetArrayLength(env,digest)!=32)return EINVAL;
 pthread_mutex_lock(&bridge);int error=gate.tree_frozen!=2||node<0||(size_t)node>=gate.tree_count?EACCES:0;
 jint f[2];unsigned char hash[32];if(!error){f[0]=gate.tree[node].parent;f[1]=gate.tree[node].directory;memcpy(hash,gate.tree[node].sha256,32);}
 pthread_mutex_unlock(&bridge);if(!error){(*env)->SetIntArrayRegion(env,facts,0,2,f);(*env)->SetByteArrayRegion(env,digest,0,32,(jbyte*)hash);}return error;
}

JNIEXPORT jint JNICALL JNI(treeWork0)(JNIEnv *env,jobject self,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int result=-EACCES;
 if(node>=0&&(size_t)node<gate.tree_count){struct fx_private_tree_node *n=&gate.tree[node];result=(int)(2*n->depth+4+n->child_count+n->child_name_bytes);}
 pthread_mutex_unlock(&bridge);return result;
}

JNIEXPORT jint JNICALL JNI(treeValidateHash0)(JNIEnv *env,jobject self,jlong slot,jbyteArray digest){
 (void)self;if(!digest||(*env)->GetArrayLength(env,digest)!=32)return EINVAL;unsigned char hash[32];(*env)->GetByteArrayRegion(env,digest,0,32,(jbyte*)hash);if((*env)->ExceptionCheck(env))return EINVAL;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=EACCES;
 if(l&&!l->error&&l->tree_validation_node>0){struct fx_private_tree_node *n=&gate.tree[l->tree_validation_node-1];struct stat s;
  if(!n->directory&&!memcmp(hash,n->sha256,32)&&!fstat(l->fd[2],&s)&&s.st_dev==n->actual.st_dev&&s.st_ino==n->actual.st_ino&&s.st_mode==n->actual.st_mode&&s.st_uid==n->actual.st_uid&&s.st_gid==n->actual.st_gid&&s.st_nlink==1&&s.st_size==n->actual.st_size&&s.st_mtim.tv_sec==n->actual.st_mtim.tv_sec&&s.st_mtim.tv_nsec==n->actual.st_mtim.tv_nsec&&s.st_ctim.tv_sec==n->actual.st_ctim.tv_sec&&s.st_ctim.tv_nsec==n->actual.st_ctim.tv_nsec){n->actual=s;l->tree_validation_ready=1;error=0;}
 }
 if(error&&l&&!l->error){l->error=error;}pthread_mutex_unlock(&bridge);return error;
}

static int tree_catalog_valid(int64_t session){
 struct fx_private_lease *a=find(tree_catalog.anchor),*o=find(tree_catalog.owner);
 return !gate.poisoned&&tree_catalog.id==session&&valid_catalog(tree_catalog.catalog)&&a&&o&&!a->error&&!o->error&&a->fd[0]>=0&&o->fd[2]>=0&&o->control_mode==3&&o->control_claim>=0;
}
JNIEXPORT jlong JNICALL JNI(treeCatalog0)(JNIEnv *env,jobject self,jlong catalog,jlong anchor,jlong owner){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int64_t result=-EACCES;struct fx_private_lease *a=find(anchor),*o=find(owner);struct stat s;
 if(!tree_catalog.id&&valid_catalog(catalog)&&a&&o&&!a->error&&!o->error&&o->control_mode==3&&o->control_claim>=0&&o->fd[2]>=0&&!fstat(a->fd[0],&s)&&s.st_dev==o->parent_dev&&s.st_ino==o->parent_ino){
  if(serial==INT64_MAX)result=-EOVERFLOW;else{tree_catalog.id=result=++serial;tree_catalog.catalog=catalog;tree_catalog.anchor=anchor;tree_catalog.owner=owner;}}
 pthread_mutex_unlock(&bridge);return result;
}
JNIEXPORT jlong JNICALL JNI(treeClaim0)(JNIEnv *env,jobject self,jlong session,jlong cap){
 (void)env;(void)self;pthread_mutex_lock(&bridge);gate.tree_claim_attempted=1;int64_t result=-EACCES;struct stat s;struct fx_private_lease *a=find(tree_catalog.anchor);
 if(tree_catalog_valid(session)&&!tree_catalog.claim_attempted&&!tree_catalog.frozen){tree_catalog.claim_attempted=1;}else{pthread_mutex_unlock(&bridge);return -EACCES;}
 if(tree_catalog_valid(session)&&gate.tree_frozen==2&&!tree_catalog.consumer&&cap>0&&a&&!fstat(a->fd[0],&s)&&s.st_dev==gate.tree_parent_dev&&s.st_ino==gate.tree_parent_ino){
  if(serial==INT64_MAX)result=-EOVERFLOW;else{tree_catalog.consumer=result=++serial;tree_catalog.cap=cap;}}
 pthread_mutex_unlock(&bridge);return result;
}
JNIEXPORT jlong JNICALL JNI(treePermit0)(JNIEnv *env,jobject self,jlong session,jlong consumer,jint node,jlong cap){
 (void)env;(void)self;pthread_mutex_lock(&bridge);gate.tree_read_attempted=1;int64_t result=-EACCES;
 if(tree_catalog_valid(session)&&tree_catalog.consumer==consumer&&consumer>0&&!tree_catalog.frozen&&gate.tree_frozen==2&&node>=0&&(size_t)node<gate.tree_count&&!gate.tree[node].directory&&cap>0&&cap<=tree_catalog.cap-tree_catalog.reserved){
  result=-ENOSPC;for(unsigned i=0;i<64;i++)if(!tree_permits[i].id||tree_permits[i].used){if(serial==INT64_MAX){result=-EOVERFLOW;break;}
   tree_catalog.reserved+=cap;tree_permits[i].id=result=++serial;tree_permits[i].node=node;tree_permits[i].used=0;break;}}
 pthread_mutex_unlock(&bridge);return result;
}
JNIEXPORT jint JNICALL JNI(treeBorrow0)(JNIEnv *env,jobject self,jlong session,jlong consumer,jlong permit,jlong slot){
 (void)env;(void)self;pthread_mutex_lock(&bridge);gate.tree_read_attempted=1;int error=EACCES;
 if(tree_catalog_valid(session)&&tree_catalog.consumer==consumer&&consumer>0&&!tree_catalog.frozen){
  for(unsigned i=0;i<64;i++)if(tree_permits[i].id==permit&&!tree_permits[i].used){tree_permits[i].used=1;
   struct fx_private_lease *l=find(slot),*a=find(tree_catalog.anchor);if(l&&a)error=fx_private_tree_inspect(&gate,l,a,tree_permits[i].node,1);break;}}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeConsumerFreeze0)(JNIEnv *env,jobject self,jlong session,jlong consumer){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 if(tree_catalog_valid(session)&&tree_catalog.consumer==consumer&&consumer>0){tree_catalog.frozen=1;error=0;}
 pthread_mutex_unlock(&bridge);return error;
}

JNIEXPORT jint JNICALL JNI(treeFutureFreeze0)(JNIEnv *env,jobject self,jlong session,jlong consumer,jboolean never_claimed){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 if(tree_catalog_valid(session)&&gate.tree_frozen==2&&((never_claimed&&!tree_catalog.claim_attempted&&!tree_catalog.consumer)||(!never_claimed&&consumer>0&&tree_catalog.consumer==consumer))){tree_catalog.frozen=1;error=0;}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeRemove0)(JNIEnv *env,jobject self,jlong session,jlong consumer,jlong slot,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(tree_catalog.anchor);int error=EACCES;
 if(tree_catalog_valid(session)&&tree_catalog.frozen&&tree_catalog.consumer==consumer&&l&&a&&node>=0&&(size_t)node<gate.tree_count){error=0;for(size_t i=0;i<gate.tree_count;i++)if(gate.tree[i].readers){error=EBUSY;break;}
  /* Before unlink, require no other actual Native description of this leaf. After
   * unlink+sync+once-close ACK the dead inode may be reused by healthy controls;
   * do not deny that new allocation by stale historical inode numbers. Name/node
   * history stays retained until WHOLE disposition acknowledgement. */
  for(unsigned s=0;!error&&s<FX_SLOTS;s++)if(slots[s].id)for(unsigned f=0;!error&&f<3;f++)if(slots[s].lease.fd[f]>=0){struct stat st;
   if(fstat(slots[s].lease.fd[f],&st))error=errno;else if(st.st_dev==gate.tree[node].actual.st_dev&&st.st_ino==gate.tree[node].actual.st_ino)error=EBUSY;}
  if(!error)error=fx_private_tree_remove(&gate,l,a,node);}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeRetire0)(JNIEnv *env,jobject self,jlong session,jlong consumer){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 if(tree_catalog_valid(session)&&tree_catalog.frozen&&tree_catalog.consumer==consumer&&gate.tree_frozen==2&&gate.tree_count){error=0;
  for(size_t i=0;!error&&i<gate.tree_count;i++)if(gate.tree[i].disposition!=3||gate.tree[i].readers)error=EBUSY;
  for(unsigned s=0;!error&&s<FX_SLOTS;s++)if(slots[s].id)for(unsigned f=0;!error&&f<3;f++)if(slots[s].lease.fd[f]>=0){struct stat st;
   if(fstat(slots[s].lease.fd[f],&st))error=errno;else if(fx_private_tree_inode(&gate,&st))error=EBUSY;}
  if(!error){gate.tree_count=0;gate.tree_manifest_attempted=0;gate.tree_claim_attempted=0;gate.tree_read_attempted=0;gate.tree_incomplete_attempted=0;incomplete_tree_permit=0; incomplete_disposition=0;gate.tree_frozen=0;memset(tree_permits,0,sizeof(tree_permits));tree_catalog.consumer=0;tree_catalog.claim_attempted=0;tree_catalog.cap=0;tree_catalog.reserved=0;tree_catalog.frozen=0;}}
 pthread_mutex_unlock(&bridge);return error;
}

JNIEXPORT jint JNICALL JNI(treeInspectCurrent0)(JNIEnv *env,jobject self,jlong session,jlong slot,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(tree_catalog.anchor);int error=EACCES;
 if(tree_catalog_valid(session)&&l&&a){error=fx_private_tree_inspect(&gate,l,a,node,2);}
 pthread_mutex_unlock(&bridge);return error;
}

JNIEXPORT jint JNICALL JNI(metadataRemove0)(JNIEnv *env,jobject self,jlong file,jlong parent,jlong directory,jbyteArray raw){
 (void)self;char name[FX_PRIVATE_PATH+1];int error=path_bytes(env,raw,name);if(error)return error;
 if(strchr(name,'/')||!strcmp(name,".")||!strcmp(name,"..")||strlen(name)>255)return EINVAL;
 pthread_mutex_lock(&bridge);struct fx_private_lease *f=find(file),*p=find(parent),*d=find(directory);struct stat current,root,target;struct fx_metadata_removal *m=NULL;
 if(!f||!p||!d||f->error||p->error||d->opened||gate.poisoned||f->fd[2]<0||f->control_claim<0||(f->control_mode!=0&&f->control_mode!=1))error=EACCES;
 else if(fstat(f->fd[2],&current)||fstat(p->fd[0],&root))error=errno;
 else if(!S_ISREG(current.st_mode)||current.st_nlink!=1||root.st_dev!=f->parent_dev||root.st_ino!=f->parent_ino||fx_private_content_inode(&gate,&current,0)||fx_private_tree_inode(&gate,&current)||fx_private_metadata_name(&gate,&root,name))error=EACCES;
 else{struct fx_private_inode *entry=&gate.denied[f->control_claim];
  if(entry->retired||entry->pinned||entry->aliases||entry->metadata_busy||!entry->active_control||entry->dev!=current.st_dev||entry->ino!=current.st_ino)error=EACCES;}
 /* All other actual Native descriptions, including metadata-only probes, block removal. */
 for(unsigned s=0;!error&&s<FX_SLOTS;s++)if(slots[s].id&&slots[s].id!=file)for(unsigned k=0;!error&&k<3;k++)if(slots[s].lease.fd[k]>=0){struct stat held;
  if(fstat(slots[s].lease.fd[k],&held))error=errno;else if(held.st_dev==current.st_dev&&held.st_ino==current.st_ino)error=EBUSY;}
 if(!error){for(unsigned i=0;i<FX_METADATA_REMOVALS;i++)if(metadata_removals[i].phase==0||metadata_removals[i].phase==4){m=&metadata_removals[i];break;}if(!m)error=ENOSPC;}
 if(!error){memset(m,0,sizeof(*m));m->phase=1;m->file=file;m->directory=directory;m->control_index=f->control_claim;
  m->parent_dev=root.st_dev;m->parent_ino=root.st_ino;m->dev=current.st_dev;m->ino=current.st_ino;memcpy(m->name,name,strlen(name)+1);
  gate.denied[m->control_index].metadata_busy=1;d->opened=1; /* Intent BEFORE target check/effect. */
  if(fstatat(p->fd[0],name,&target,AT_SYMLINK_NOFOLLOW))error=errno;
  else if(!S_ISREG(target.st_mode)||target.st_dev!=current.st_dev||target.st_ino!=current.st_ino||target.st_nlink!=1||target.st_mode!=current.st_mode||target.st_uid!=current.st_uid||target.st_gid!=current.st_gid||target.st_size!=current.st_size||target.st_mtim.tv_sec!=current.st_mtim.tv_sec||target.st_mtim.tv_nsec!=current.st_mtim.tv_nsec||target.st_ctim.tv_sec!=current.st_ctim.tv_sec||target.st_ctim.tv_nsec!=current.st_ctim.tv_nsec)error=ESTALE;
  if(!error){char path[64];int n=snprintf(path,sizeof(path),"/proc/self/fd/%d",p->fd[0]);if(n<=0||(size_t)n>=sizeof(path))error=EOVERFLOW;
   else{d->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NONBLOCK,0);if(d->fd[2]<0)error=errno;else d->ordinary_opens++;}
   struct stat held;if(!error&&(fstat(d->fd[2],&held)||held.st_dev!=root.st_dev||held.st_ino!=root.st_ino))error=ESTALE;
   /* Private exclusive owner boundary: no atomic same-UID compare+unlink claim. */
   if(!error&&unlinkat(p->fd[0],name,0))error=errno;
   if(!error&&fsync(d->fd[2]))error=errno;
   if(!error)m->phase=2;
  }
 }
 if(error&&d&&!d->error)d->error=error;
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(metadataRetire0)(JNIEnv *env,jobject self,jlong file,jlong directory){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 for(unsigned i=0;i<FX_METADATA_REMOVALS;i++){struct fx_metadata_removal *m=&metadata_removals[i];if(m->file==file&&m->directory==directory&&m->phase==3&&m->file_closed&&m->directory_closed){m->phase=4;error=0;break;}}
 pthread_mutex_unlock(&bridge);return error;
}

JNIEXPORT jint JNICALL JNI(userMetadata0)(JNIEnv *env,jobject self,jlong slot,jbyteArray raw){
 (void)self;char path[FX_PRIVATE_PATH+1];int error=path_bytes(env,raw,path);if(error)return error;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);error=l?fx_private_user_metadata(&gate,l,path):EBADF;
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userChild0)(JNIEnv *env,jobject self,jlong slot,jlong parent,jbyteArray raw){
 (void)self;char name[FX_PRIVATE_PATH+1];int error=path_bytes(env,raw,name);if(error)return error;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*p=find(parent);error=l&&p?fx_private_user_child(&gate,l,p,name):EBADF;
 pthread_mutex_unlock(&bridge);return error;
}
/* Report raw held-filesystem classification, not a path-derived POSIX claim. Only
 * selected local Linux filesystems enter strict reads; FUSE/unknown stay weak. */
static int user_posix(struct fx_private_lease *l){
 struct statfs fs;if(fstatfs(l->fd[0],&fs))return -errno;
 switch((unsigned long)fs.f_type){case EXT4_SUPER_MAGIC:case F2FS_SUPER_MAGIC:case TMPFS_MAGIC:case XFS_SUPER_MAGIC:case BTRFS_SUPER_MAGIC:case OVERLAYFS_SUPER_MAGIC:return 1;default:return 0;}
}
JNIEXPORT jint JNICALL JNI(userPosix0)(JNIEnv *env,jobject self,jlong slot){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int r=l?fx_private_user_check(&gate,l):EBADF;
 r=r?-r:user_posix(l);pthread_mutex_unlock(&bridge);return r;
}
JNIEXPORT jint JNICALL JNI(userPromote0)(JNIEnv *env,jobject self,jlong slot,jboolean directory){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?fx_private_user_check(&gate,l):EBADF;
 if(!error&&!directory){int p=user_posix(l);if(p!=1)error=p<0?-p:ENOTSUP;}
 if(!error){error=fx_private_user_promote(&gate,l,directory);}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userRead0)(JNIEnv *env,jobject self,jlong slot,jbyteArray output,jint length,jlong offset){
 (void)self;if(!output||length<=0||length>32768||(*env)->GetArrayLength(env,output)<length||offset<0)return -EINVAL;
 unsigned char bytes[32768];ssize_t n=0;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?fx_private_user_check(&gate,l):EBADF;
 if(!error){error=fx_private_read(l,bytes,(size_t)length,offset,&n);}
 pthread_mutex_unlock(&bridge);
 if(!error&&n>0){(*env)->SetByteArrayRegion(env,output,0,(jsize)n,(jbyte*)bytes);}
 memset(bytes,0,sizeof(bytes));return error?-error:(jint)n;
}
/* Unversioned read: regular type + actual private barrier, NO strict fs/evidence
 * claim. Never used as fallback after strict failure. */
static int user_read_policy(struct fx_private_lease *l){
 int error=fx_private_user_check(&gate,l);
 if(!error){int p=user_posix(l);struct statfs fs;
  if(p<0)error=-p;
  else if(!p){if(fstatfs(l->fd[0],&fs))error=errno;else if(fs.f_type!=FUSE_SUPER_MAGIC)error=ENOTSUP;}
 }
 return error;
}
JNIEXPORT jint JNICALL JNI(userReadPolicy0)(JNIEnv *env,jobject self,jlong slot){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?user_read_policy(l):EBADF;
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userPromoteRead0)(JNIEnv *env,jobject self,jlong slot){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?user_read_policy(l):EBADF;
 if(!error){error=fx_private_user_promote(&gate,l,0);}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userLink0)(JNIEnv *env,jobject self,jlong slot,jbyteArray output){
 (void)self;if(!output||(*env)->GetArrayLength(env,output)!=4097)return -EINVAL;char target[4097];
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);struct stat st;int error=l?fx_private_user_check(&gate,l):EBADF;ssize_t n=0;
 if(!error&&fstat(l->fd[0],&st)){error=errno;}
 if(!error&&!S_ISLNK(st.st_mode)){error=EINVAL;}
 if(!error){n=readlinkat(l->fd[0],"",target,sizeof(target));if(n<0)error=errno;else if((size_t)n==sizeof(target))error=EOVERFLOW;}
 pthread_mutex_unlock(&bridge);if(!error&&n>0)(*env)->SetByteArrayRegion(env,output,0,(jsize)n,(jbyte*)target);
 memset(target,0,sizeof(target));return error?-error:(jint)n;
}
JNIEXPORT jint JNICALL JNI(userNext0)(JNIEnv *env,jobject self,jlong slot,jint max_entries,jbyteArray output){
 (void)self;if(max_entries<1||max_entries>128||!output||(*env)->GetArrayLength(env,output)!=1+max_entries*257)return -EINVAL;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?fx_private_user_check(&gate,l):EBADF;unsigned i=0;
 while(!error&&i<FX_SLOTS&&slots[i].id!=slot){i++;}
 if(!error&&(i==FX_SLOTS||l->fd[2]<0)){error=EBADF;}
 size_t used=1;unsigned entries=0,calls=0;
 while(!error&&entries<(unsigned)max_entries&&!user_pages[i].eof){
  if(user_pages[i].offset==user_pages[i].length){
   if(++calls>(unsigned)max_entries+3){error=EOVERFLOW;break;}
   ssize_t n=syscall(SYS_getdents64,l->fd[2],user_pages[i].bytes,sizeof(user_pages[i].bytes));
   if(n<0){error=errno;break;}if(!n){user_pages[i].eof=1;break;}
   if((size_t)n>sizeof(user_pages[i].bytes)){error=EIO;break;}user_pages[i].offset=0;user_pages[i].length=(size_t)n;
  }
  size_t pos=user_pages[i].offset,left=user_pages[i].length-pos;unsigned char *record=user_pages[i].bytes+pos;uint16_t size;
  if(left<20){error=EIO;break;}memcpy(&size,record+16,2);if(size<20||size>left){error=EIO;break;}
  unsigned char *name=record+19;size_t len=strnlen((char*)name,size-19);
  if(!len||len>255||len==(size_t)size-19||memchr(name,'/',len)){error=EIO;break;}
  user_pages[i].offset+=size;
  if((len==1&&name[0]=='.')||(len==2&&name[0]=='.'&&name[1]=='.'))continue;
  unsigned char prefix[2]={(unsigned char)(len>>8),(unsigned char)len};
  (*env)->SetByteArrayRegion(env,output,(jsize)used,2,(jbyte*)prefix);(*env)->SetByteArrayRegion(env,output,(jsize)(used+2),(jsize)len,(jbyte*)name);
  if((*env)->ExceptionCheck(env)){error=EIO;break;}used+=len+2;entries++;
 }
 if(!error){jbyte eof=(jbyte)user_pages[i].eof;(*env)->SetByteArrayRegion(env,output,0,1,&eof);}
 if(error&&l&&!l->error){l->error=error;}
 pthread_mutex_unlock(&bridge);return error?-error:(jint)used;
}
JNIEXPORT jint JNICALL JNI(userSame0)(JNIEnv *env,jobject self,jlong held,jlong named){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *a=find(held),*b=find(named);struct stat x,y;
 int error=a&&b?fx_private_user_check(&gate,a):EBADF;
 if(!error){error=fx_private_user_check(&gate,b);}
 if(!error&&(fstat(a->fd[0],&x)||fstat(b->fd[0],&y))){error=errno;}
 if(!error&&(x.st_dev!=y.st_dev||x.st_ino!=y.st_ino||x.st_mode!=y.st_mode)){error=ESTALE;}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userFacts0)(JNIEnv *env,jobject self,jlong slot,jlongArray output){
 (void)self;if(!output||(*env)->GetArrayLength(env,output)!=3)return EINVAL;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=l?0:EBADF;
 if(!error){const jlong facts[3]={l->metadata_opens,l->ordinary_opens,l->error};(*env)->SetLongArrayRegion(env,output,0,3,facts);}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userCreateFile0)(JNIEnv *env,jobject self,jlong slot,jlong parent,jbyteArray raw){
 (void)self;char name[FX_PRIVATE_PATH+1];int error=path_bytes(env,raw,name);if(error)return error;
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*p=find(parent);error=l&&p?user_read_policy(p):EBADF;
 if(!error){error=fx_private_user_create_file(&gate,l,p,name);}
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(userWrite0)(JNIEnv *env,jobject self,jlong slot,jbyteArray input,jlong offset){
 (void)self;if(!input||offset<0)return -EINVAL;jsize length=(*env)->GetArrayLength(env,input);if(length<1||length>32768)return -EINVAL;
 unsigned char bytes[32768];(*env)->GetByteArrayRegion(env,input,0,length,(jbyte*)bytes);
 if((*env)->ExceptionCheck(env)){memset(bytes,0,sizeof(bytes));return -EIO;}
 pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);ssize_t written=0;
 int error=l?fx_private_user_write(&gate,l,bytes,(size_t)length,offset,&written):EBADF;
 pthread_mutex_unlock(&bridge);memset(bytes,0,sizeof(bytes));return error?-error:(jint)written;
}
JNIEXPORT jint JNICALL JNI(userUnlinkFile0)(JNIEnv *env,jobject self,jlong parent,jlong file,jbyteArray raw){
 (void)self;char name[FX_PRIVATE_PATH+1];int error=path_bytes(env,raw,name);if(error)return error;
 pthread_mutex_lock(&bridge);struct fx_private_lease *p=find(parent),*f=find(file);error=p&&f?user_read_policy(p):EBADF;
 if(!error){error=user_read_policy(f);}
 if(!error){error=fx_private_user_unlink_file(&gate,p,f,name);}
 pthread_mutex_unlock(&bridge);return error;
}

/* Incomplete proof cannot use normal manifest/read/remove paths. Its separate
 * catalog-private disposition below requires the same confirmed permit. Every proof metadata lease is captured by caller. */
JNIEXPORT jint JNICALL JNI(treeManifestAttempt0)(JNIEnv *env,jobject self){
 (void)env;(void)self;pthread_mutex_lock(&bridge);gate.tree_manifest_attempted=1;pthread_mutex_unlock(&bridge);return 0;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteWriter0)(JNIEnv *env,jobject self,jlong slot,jlong written){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot);int error=EACCES;struct stat s;
 if(l&&!l->error&&l->tree_node>0&&written>=0&&!gate.tree_frozen&&!fstat(l->fd[2],&s)){
  struct fx_private_tree_node *n=&gate.tree[l->tree_node-1];
  if(n->created==1&&n->writer==slot&&!n->closed&&!n->directory&&!n->validated&&s.st_dev==n->actual.st_dev&&s.st_ino==n->actual.st_ino&&s.st_mode==n->actual.st_mode&&s.st_uid==n->actual.st_uid&&s.st_gid==n->actual.st_gid&&S_ISREG(s.st_mode)&&s.st_nlink==1&&s.st_size==written){n->actual=s;n->cleanup_recorded=1;error=0;}
 }
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteFreeze0)(JNIEnv *env,jobject self,jlong anchor){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *a=find(anchor);struct stat s;int error=EACCES;
 int first=!gate.tree_incomplete_attempted;gate.tree_incomplete_attempted=1;
 if(first&&a&&!a->error&&!gate.poisoned&&!gate.tree_frozen&&!gate.tree_manifest_attempted&&!gate.tree_claim_attempted&&!gate.tree_read_attempted&&!tree_catalog.claim_attempted&&!tree_catalog.consumer&&!tree_catalog.reserved&&gate.tree_count&&!fstat(a->fd[0],&s)&&s.st_dev==gate.tree_parent_dev&&s.st_ino==gate.tree_parent_ino){
  gate.tree_frozen=3;error=0;
  for(size_t i=0;!error&&i<gate.tree_count;i++){struct fx_private_tree_node *n=&gate.tree[i];if(n->created!=1||!n->closed||n->readers||n->validated||n->disposition||(!n->directory&&!n->sealed&&!n->cleanup_recorded))error=EACCES;}
  for(unsigned i=0;!error&&i<FX_SLOTS;i++)if(slots[i].id)for(unsigned f=0;!error&&f<3;f++)if(slots[i].lease.fd[f]>=0){struct stat st;if(fstat(slots[i].lease.fd[f],&st))error=errno;else if(fx_private_tree_inode(&gate,&st))error=EBUSY;}
  if(!error)tree_index();
 }
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteInspect0)(JNIEnv *env,jobject self,jlong slot,jlong anchor,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(anchor);int error=l&&a?fx_private_tree_inspect(&gate,l,a,node,3):EBADF;pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jlong JNICALL JNI(treeIncompleteFinish0)(JNIEnv *env,jobject self){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int64_t result=-EACCES;
 if(gate.tree_frozen==3&&!gate.poisoned&&!gate.tree_manifest_attempted&&!gate.tree_claim_attempted&&!gate.tree_read_attempted&&!tree_catalog.claim_attempted&&!tree_catalog.consumer&&!tree_catalog.reserved&&!incomplete_tree_permit){
  int ready=1;for(size_t i=0;i<gate.tree_count;i++)if(!gate.tree[i].closed||!gate.tree[i].incomplete_validated||gate.tree[i].readers)ready=0;
  if(ready&&serial<INT64_MAX)result=incomplete_tree_permit=++serial;
 }
 pthread_mutex_unlock(&bridge);return result;
}
JNIEXPORT jint JNICALL JNI(treeIncompletePermitValid0)(JNIEnv *env,jobject self,jlong permit){
 (void)env;(void)self;pthread_mutex_lock(&bridge);
 int valid=permit>0&&incomplete_tree_permit==permit&&gate.tree_frozen==3&&!gate.poisoned&&!gate.tree_manifest_attempted&&!gate.tree_claim_attempted&&!gate.tree_read_attempted&&!tree_catalog.claim_attempted&&!tree_catalog.consumer&&!tree_catalog.reserved;
 pthread_mutex_unlock(&bridge);return valid?0:EACCES;
}

/* Private post-durable-intent callsite ONLY; this bridge does not prove a journal
 * commit. All independent never-manifest/claim/read facts remain mandatory. */
static int incomplete_valid(int64_t session,int64_t permit){
 return tree_catalog_valid(session)&&permit>0&&incomplete_tree_permit==permit&&gate.tree_frozen==3&&gate.tree_count&&
  !gate.tree_manifest_attempted&&!gate.tree_claim_attempted&&!gate.tree_read_attempted&&
  !tree_catalog.claim_attempted&&!tree_catalog.consumer&&!tree_catalog.reserved;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteDisposeBegin0)(JNIEnv *env,jobject self,jlong session,jlong permit){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 if(incomplete_valid(session,permit)&&!incomplete_disposition){incomplete_disposition=1;tree_catalog.frozen=1;error=0;
  for(size_t i=0;!error&&i<gate.tree_count;i++)if(!gate.tree[i].incomplete_validated||gate.tree[i].disposition||gate.tree[i].readers)error=EBUSY;
 }
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteValidate0)(JNIEnv *env,jobject self,jlong session,jlong permit,jlong slot,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(tree_catalog.anchor);int error=EACCES;
 if(incomplete_valid(session,permit)&&incomplete_disposition==1&&tree_catalog.frozen&&l&&a)error=fx_private_tree_inspect(&gate,l,a,node,4);
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteRemove0)(JNIEnv *env,jobject self,jlong session,jlong permit,jlong slot,jint node){
 (void)env;(void)self;pthread_mutex_lock(&bridge);struct fx_private_lease *l=find(slot),*a=find(tree_catalog.anchor);int error=EACCES;
 if(incomplete_valid(session,permit)&&incomplete_disposition==1&&tree_catalog.frozen&&l&&a&&node>=0&&(size_t)node<gate.tree_count){error=0;
  for(size_t i=0;!error&&i<gate.tree_count;i++)if(gate.tree[i].readers)error=EBUSY;
  for(unsigned s=0;!error&&s<FX_SLOTS;s++)if(slots[s].id)for(unsigned f=0;!error&&f<3;f++)if(slots[s].lease.fd[f]>=0){struct stat st;
   if(fstat(slots[s].lease.fd[f],&st))error=errno;else if(st.st_dev==gate.tree[node].actual.st_dev&&st.st_ino==gate.tree[node].actual.st_ino)error=EBUSY;}
  if(!error)error=fx_private_tree_remove_incomplete(&gate,l,a,node);
 }
 pthread_mutex_unlock(&bridge);return error;
}
JNIEXPORT jint JNICALL JNI(treeIncompleteRetire0)(JNIEnv *env,jobject self,jlong session,jlong permit){
 (void)env;(void)self;pthread_mutex_lock(&bridge);int error=EACCES;
 if(incomplete_valid(session,permit)&&incomplete_disposition==1&&tree_catalog.frozen){error=0;
  for(size_t i=0;!error&&i<gate.tree_count;i++)if(gate.tree[i].disposition!=3||gate.tree[i].readers)error=EBUSY;
  for(unsigned s=0;!error&&s<FX_SLOTS;s++)if(slots[s].id)for(unsigned f=0;!error&&f<3;f++)if(slots[s].lease.fd[f]>=0){struct stat st;
   if(fstat(slots[s].lease.fd[f],&st))error=errno;else if(fx_private_tree_inode(&gate,&st))error=EBUSY;}
  if(!error){gate.tree_count=0;gate.tree_manifest_attempted=0;gate.tree_claim_attempted=0;gate.tree_read_attempted=0;gate.tree_incomplete_attempted=0;incomplete_tree_permit=0;incomplete_disposition=0;gate.tree_frozen=0;
   memset(tree_permits,0,sizeof(tree_permits));tree_catalog.consumer=0;tree_catalog.claim_attempted=0;tree_catalog.cap=0;tree_catalog.reserved=0;tree_catalog.frozen=0;}
 }
 pthread_mutex_unlock(&bridge);return error;
}
