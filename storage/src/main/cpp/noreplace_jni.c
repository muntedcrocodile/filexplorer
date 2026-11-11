#include "noreplace.h"
#include <jni.h>
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>

static char *component(JNIEnv *env, jbyteArray bytes) {
    if (!bytes) return NULL;
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size <= 0 || size > 65536) return NULL;
    char *name = malloc((size_t)size + 1);
    if (!name) return NULL;
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)name);
    if ((*env)->ExceptionCheck(env) || !fx_component_valid((unsigned char *)name, (size_t)size)) { free(name); return NULL; }
    name[size] = 0;
    return name;
}
JNIEXPORT jlong JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeNoReplace_rename0(
    JNIEnv *env, jobject self, jint from_fd, jbyteArray from, jint to_fd, jbyteArray to) {
    (void)self;
    char *old_name = component(env, from);
    if ((*env)->ExceptionCheck(env)) { free(old_name); return ((jlong)FX_INVALID << 32) | EINVAL; }
    char *new_name = component(env, to);
    int error;
    int status;
    if (!old_name || !new_name || from_fd < 0 || to_fd < 0) { error = EINVAL; status = FX_INVALID; }
    else { error = fx_rename_noreplace(from_fd, old_name, to_fd, new_name); status = fx_rename_status(error); }
    free(new_name); free(old_name);
    /* No descriptor close/dup, callbacks, path resolution or Java allocation after the effect. */
    return (jlong)(((uint64_t)(unsigned)status << 32) | (uint32_t)error);
}

JNIEXPORT jlong JNICALL Java_dev_muntedcrocodile_filexplorer_storage_NativeNoReplace_unlinkAlias0(
    JNIEnv *env, jobject self, jint parent_fd, jbyteArray name) {
    (void)self;
    char *value = component(env, name);
    int error;
    int status;
    if (!value || parent_fd < 0) { error = EINVAL; status = FX_INVALID; }
    else { error = fx_unlink_alias(parent_fd, value); status = fx_unlink_status(error); }
    free(value);
    return (jlong)(((uint64_t)(unsigned)status << 32) | (uint32_t)error);
}
