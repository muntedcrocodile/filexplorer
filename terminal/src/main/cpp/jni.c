/* SPDX-License-Identifier: Apache-2.0 */
#include "pty.h"
#include <errno.h>
#include <jni.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>

#define JNI_NAME(name) Java_dev_muntedcrocodile_filexplorer_terminal_NativePty_##name
static void fail(JNIEnv *env, int result) {
    jclass exception = (*env)->FindClass(env, "java/io/IOException");
    if (exception) (*env)->ThrowNew(env, exception, strerror(-result));
}
JNIEXPORT jintArray JNICALL JNI_NAME(spawn)(JNIEnv *env, jclass cls,
        jbyteArray cwd, jbyteArray home, jbyteArray tmp,
        jint rows, jint columns, jint width, jint height) {
    (void)cls;(void)cwd;(void)home;(void)tmp;(void)rows;(void)columns;(void)width;(void)height;
    /* No unrelated installed-system-shell fallback after ADR0007. */
    fail(env, -ENOTSUP);return NULL;
}

JNIEXPORT jint JNICALL JNI_NAME(read)(JNIEnv *env, jclass cls, jint fd, jbyteArray output) {
    (void)cls;
    unsigned char bytes[4096];
    jsize length = (*env)->GetArrayLength(env, output);
    if (length < 1) { fail(env, -EINVAL); return -1; }
    int n = fx_read(fd, bytes, length < 4096 ? (size_t)length : sizeof(bytes), 25);
    if (n == -EPIPE) return -1;
    if (n < 0) { fail(env, n); return -1; }
    if (n) (*env)->SetByteArrayRegion(env, output, 0, n, (jbyte *)bytes);
    return n;
}
JNIEXPORT jint JNICALL JNI_NAME(write)(JNIEnv *env, jclass cls, jint fd,
                                      jbyteArray input, jint offset, jint length) {
    (void)cls;
    unsigned char bytes[4096];
    jsize size = (*env)->GetArrayLength(env, input);
    if (offset < 0 || length < 0 || offset > size || length > size - offset) { fail(env, -EINVAL); return -1; }
    int count = length < 4096 ? length : 4096;
    (*env)->GetByteArrayRegion(env, input, offset, count, (jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) return -1;
    int n = fx_write(fd, bytes, (size_t)count);
    if (n < 0) fail(env, n);
    return n;
}
JNIEXPORT void JNICALL JNI_NAME(resize)(JNIEnv *env, jclass cls, jint fd,
                                        jint rows, jint columns, jint width, jint height) {
    (void)cls;
    int result = fx_resize(fd, rows, columns, width, height);
    if (result < 0) fail(env, result);
}
JNIEXPORT jint JNICALL JNI_NAME(waitNoHang)(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls; return fx_wait(pid);
}
JNIEXPORT void JNICALL JNI_NAME(hangup)(JNIEnv *env, jclass cls, jint fd, jint pid, jboolean force) {
    (void)cls;
    int result = fx_signal(fd, pid, force ? SIGKILL : SIGHUP);
    if (result < 0) fail(env, result);
}
JNIEXPORT void JNICALL JNI_NAME(close)(JNIEnv *env, jclass cls, jint fd) {
    (void)cls;
    int result = fx_close(fd);
    if (result < 0) fail(env, result);
}
