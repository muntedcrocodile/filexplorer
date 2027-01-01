// SPDX-License-Identifier: AGPL-3.0-or-later
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/fs.h>
#include <stdint.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

// Kotlin supplies UTF-8 bytes. JNI's Modified UTF-8 would address the wrong name for emoji.
static int copy_path(JNIEnv *env, jbyteArray bytes, char path[PATH_MAX]) {
    jsize n = (*env)->GetArrayLength(env, bytes);
    if (n >= PATH_MAX) return ENAMETOOLONG;
    (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *)path);
    if ((*env)->ExceptionCheck(env) || memchr(path, 0, n)) return EINVAL;
    path[n] = '\0';
    return 0;
}

JNIEXPORT jint JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalRename_noReplace(
        JNIEnv *env, jclass cls, jbyteArray source, jbyteArray destination) {
    (void)cls;
    char from[PATH_MAX], to[PATH_MAX];
    int error = copy_path(env, source, from);
    if (error == 0) error = copy_path(env, destination, to);
    if (error != 0) return error;
    return syscall(SYS_renameat2, AT_FDCWD, from, AT_FDCWD, to, RENAME_NOREPLACE) == 0
        ? 0 : errno;
}

// Android's public Os.remove also removes directories. Never substitute one operation for the other.
JNIEXPORT jint JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalRename_unlink(
        JNIEnv *env, jclass cls, jbyteArray name, jboolean directory) {
    (void)cls;
    char path[PATH_MAX];
    int error = copy_path(env, name, path);
    if (error != 0) return error;
    return unlinkat(AT_FDCWD, path, directory ? AT_REMOVEDIR : 0) == 0 ? 0 : errno;
}

// Local listings must name files exactly as java.io.File.list() does. The runtime implements it
// with these same GetStringUTFChars, readdir and NewStringUTF calls, but ignores readdir errors.
JNIEXPORT jlong JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalDirectory_open(
        JNIEnv *env, jclass cls, jstring path, jintArray error) {
    (void)cls;
    const char *name = (*env)->GetStringUTFChars(env, path, NULL);
    if (name == NULL) return 0; // OutOfMemoryError is pending.
    DIR *dir = opendir(name);
    jint code = dir == NULL ? errno : 0;
    (*env)->ReleaseStringUTFChars(env, path, name);
    (*env)->SetIntArrayRegion(env, error, 0, 1, &code);
    return (jlong)(intptr_t)dir;
}

JNIEXPORT jstring JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalDirectory_read(
        JNIEnv *env, jclass cls, jlong handle, jintArray error) {
    (void)cls;
    struct dirent *entry;
    do {
        errno = 0; // Only errno tells a failure from the end.
        entry = readdir((DIR *)(intptr_t)handle);
    } while (entry != NULL && (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0));
    // readdir retries an interrupted read but can leave EINTR behind after the retry succeeds.
    jint code = entry == NULL && errno != EINTR ? errno : 0;
    (*env)->SetIntArrayRegion(env, error, 0, 1, &code);
    return entry == NULL ? NULL : (*env)->NewStringUTF(env, entry->d_name);
}

JNIEXPORT jint JNICALL
Java_dev_muntedcrocodile_filexplorer_fs_LocalDirectory_close(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    // Linux releases the descriptor even when close is interrupted.
    return closedir((DIR *)(intptr_t)handle) == 0 || errno == EINTR ? 0 : errno;
}
