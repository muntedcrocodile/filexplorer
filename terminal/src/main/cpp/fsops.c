// SPDX-License-Identifier: AGPL-3.0-or-later
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/fs.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

// Kotlin supplies UTF-8 bytes. JNI's Modified UTF-8 would address the wrong name for emoji.
JNIEXPORT jint JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalRename_noReplace(
        JNIEnv *env, jclass cls, jbyteArray source, jbyteArray destination) {
    (void)cls;
    char from[PATH_MAX], to[PATH_MAX];
    jsize a = (*env)->GetArrayLength(env, source);
    jsize b = (*env)->GetArrayLength(env, destination);
    if (a >= PATH_MAX || b >= PATH_MAX) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, source, 0, a, (jbyte *)from);
    (*env)->GetByteArrayRegion(env, destination, 0, b, (jbyte *)to);
    if ((*env)->ExceptionCheck(env)) return EINVAL;
    if (memchr(from, 0, a) || memchr(to, 0, b)) return EINVAL;
    from[a] = to[b] = '\0';
    return syscall(SYS_renameat2, AT_FDCWD, from, AT_FDCWD, to, RENAME_NOREPLACE) == 0
        ? 0 : errno;
}

// Android's public Os.remove also removes directories. Never substitute one operation for the other.
JNIEXPORT jint JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalRename_unlink(
        JNIEnv *env, jclass cls, jbyteArray name, jboolean directory) {
    (void)cls;
    char path[PATH_MAX];
    jsize n = (*env)->GetArrayLength(env, name);
    if (n >= PATH_MAX) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, name, 0, n, (jbyte *)path);
    if ((*env)->ExceptionCheck(env) || memchr(path, 0, n)) return EINVAL;
    path[n] = '\0';
    return unlinkat(AT_FDCWD, path, directory ? AT_REMOVEDIR : 0) == 0 ? 0 : errno;
}
