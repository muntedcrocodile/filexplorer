#define _GNU_SOURCE
#include "private_io.h"
#include <jni.h>
#include <errno.h>
#include <limits.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

/* Process singleton: no unregistered parallel gate can authorize another Local
 * backend. Native slots exist BEFORE any descriptor allocation. Even Java OOME or
 * cancelled return cannot hide/close an allocated descriptor in this bridge. */
#define FX_SLOTS 64
static pthread_mutex_t bridge = PTHREAD_MUTEX_INITIALIZER;
static struct fx_private_gate gate;
static int initialized;
static int active;
static int64_t serial;
static int64_t gate_id;
static struct { int64_t id; struct fx_private_lease lease; } slots[FX_SLOTS];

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
#define JNI(name) Java_dev_muntedcrocodile_filexplorer_storage_NativePrivateIo_##name
JNIEXPORT jlong JNICALL JNI(create0)(JNIEnv *env, jobject self) {
    (void)env; (void)self;
    pthread_mutex_lock(&bridge);
    int error = 0;
    if (active) error = EBUSY;
    else if (serial == INT64_MAX) error = EOVERFLOW;
    else {
        if (!initialized) { error = fx_private_init(&gate); if (!error) initialized = 1; }
        if (!error) { gate.count = 0; gate.poisoned = 0; gate_id = ++serial; active = 1; }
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
    int error = lease ? fx_private_close(&gate, lease) : EBADF;
    if (!error && lease) for (unsigned i = 0; i < FX_SLOTS; i++) if (slots[i].id == slot) { slots[i].id = 0; break; }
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
