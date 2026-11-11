#define _GNU_SOURCE
#include "noreplace.h"
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/* Host tests ONLY, never linked into Android. These owners close their own descriptors. */
JNIEXPORT jint JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeRenameHostSupport_open0(JNIEnv *env, jobject self, jbyteArray path) {
    (void)self;
    jsize n = (*env)->GetArrayLength(env, path);
    if (n <= 0 || n > 65536) return -1;
    char *value = malloc((size_t)n + 1); if (!value) return -1;
    (*env)->GetByteArrayRegion(env, path, 0, n, (jbyte *)value); value[n] = 0;
    int fd = (*env)->ExceptionCheck(env) || memchr(value, 0, (size_t)n) ? -1 : open(value, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    free(value); return fd;
}
JNIEXPORT jint JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeRenameHostSupport_close0(JNIEnv *env, jobject self, jint fd) {
    (void)env; (void)self; return close(fd);
}
JNIEXPORT jint JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeRenameHostSupport_sync0(JNIEnv *env, jobject self, jint fd) {
    (void)env; (void)self; return fsync(fd);
}

JNIEXPORT jint JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeRenameHostSupport_classification0(JNIEnv *env, jobject self, jint index) {
    (void)env; (void)self;
    const int errors[] = { ENOSYS, EOPNOTSUPP, EINVAL, EXDEV, EINTR, EIO, EBADF, ENOTDIR, ELOOP };
    return index < 0 || index >= (jint)(sizeof(errors) / sizeof(errors[0])) ? -1 : fx_rename_status(errors[index]);
}

JNIEXPORT jint JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeRenameHostSupport_unlinkClassification0(JNIEnv *env, jobject self, jint index) {
    (void)env; (void)self;
    const int errors[] = { ENOSYS, EOPNOTSUPP, EINVAL, EXDEV, EISDIR, EINTR, EIO, EBADF };
    return index < 0 || index >= (jint)(sizeof(errors) / sizeof(errors[0])) ? -1 : fx_unlink_status(errors[index]);
}
