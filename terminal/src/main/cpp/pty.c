/* SPDX-License-Identifier: AGPL-3.0-or-later
 * PTY bridge: spawns a program on a new pseudo-terminal as a session leader with a
 * controlling terminal, optionally passing one extra descriptor (a socketpair end)
 * as fd 3 for the shell integration side channel. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define JNI(name) Java_dev_muntedcrocodile_filexplorer_terminal_Pty_##name

static void throw_io(JNIEnv *env, const char *what, int err) {
    char message[256];
    snprintf(message, sizeof(message), "%s: %s", what, strerror(err));
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls) (*env)->ThrowNew(env, cls, message);
}

static char **string_array(JNIEnv *env, jobjectArray array) {
    if (!array) return NULL;
    jsize n = (*env)->GetArrayLength(env, array);
    char **out = calloc((size_t)n + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
        out[i] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
    }
    return out;
}

static void free_array(char **array) {
    if (!array) return;
    for (char **p = array; *p; p++) free(*p);
    free(array);
}

/* Returns {masterFd, pid, sideFd}. sideFd is -1 unless withSideChannel. */
JNIEXPORT jintArray JNICALL JNI(spawn)(JNIEnv *env, jclass cls, jstring jpath, jobjectArray jargv,
                                       jobjectArray jenv, jstring jcwd, jint rows, jint cols,
                                       jboolean withSideChannel) {
    (void)cls;
    const char *path_utf = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *cwd_utf = (*env)->GetStringUTFChars(env, jcwd, NULL);
    char *path = strdup(path_utf), *cwd = strdup(cwd_utf);
    (*env)->ReleaseStringUTFChars(env, jpath, path_utf);
    (*env)->ReleaseStringUTFChars(env, jcwd, cwd_utf);
    char **argv = string_array(env, jargv), **envp = string_array(env, jenv);
    int master = -1, side[2] = {-1, -1};
    jintArray result = NULL;
    char slave_name[128];

    master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) { throw_io(env, "posix_openpt", errno); goto done; }
    if (grantpt(master) || unlockpt(master)) { throw_io(env, "unlockpt", errno); goto done; }
    int rc = ptsname_r(master, slave_name, sizeof(slave_name));
    if (rc) { throw_io(env, "ptsname_r", rc); goto done; }
    if (withSideChannel && socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, side)) {
        throw_io(env, "socketpair", errno); goto done;
    }
    struct rlimit limit;
    getrlimit(RLIMIT_NOFILE, &limit);
    rlim_t max_fd = limit.rlim_cur == RLIM_INFINITY || limit.rlim_cur > 65536 ? 65536 : limit.rlim_cur;

    pid_t pid = fork();
    if (pid < 0) { throw_io(env, "fork", errno); goto done; }
    if (pid == 0) {
        sigset_t none;
        sigemptyset(&none);
        sigprocmask(SIG_SETMASK, &none, NULL);
        for (int s = 1; s < 32; s++) signal(s, SIG_DFL);
        setsid();
        int slave = open(slave_name, O_RDWR);
        if (slave < 0) _exit(126);
        ioctl(slave, TIOCSCTTY, 0);
        struct winsize ws = {(unsigned short)rows, (unsigned short)cols, 0, 0};
        ioctl(slave, TIOCSWINSZ, &ws);
        struct termios t;
        if (tcgetattr(slave, &t) == 0) {
            t.c_iflag |= IUTF8;
            tcsetattr(slave, TCSANOW, &t);
        }
        dup2(slave, 0); dup2(slave, 1); dup2(slave, 2);
        int keep = 3;
        if (side[1] >= 0) { dup2(side[1], 3); fcntl(3, F_SETFD, 0); keep = 4; }
        for (rlim_t fd = (rlim_t)keep; fd < max_fd; fd++) close((int)fd);
        if (chdir(cwd) != 0 && chdir("/") != 0) _exit(125);
        execve(path, argv, envp);
        _exit(127);
    }
    if (side[1] >= 0) { close(side[1]); side[1] = -1; }
    jint values[3] = {master, pid, side[0]};
    result = (*env)->NewIntArray(env, 3);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, 3, values);
    master = -1; side[0] = -1;

done:
    if (master >= 0) close(master);
    if (side[0] >= 0) close(side[0]);
    if (side[1] >= 0) close(side[1]);
    free(path); free(cwd); free_array(argv); free_array(envp);
    return result;
}

JNIEXPORT void JNICALL JNI(resize)(JNIEnv *env, jclass cls, jint fd, jint rows, jint cols) {
    (void)env; (void)cls;
    struct winsize ws = {(unsigned short)rows, (unsigned short)cols, 0, 0};
    ioctl(fd, TIOCSWINSZ, &ws);
}

/* Blocks until the child exits; returns exit code, or 128+signal. */
JNIEXPORT jint JNICALL JNI(waitFor)(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

JNIEXPORT void JNICALL JNI(hangup)(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    if (pid > 0) kill(-pid, SIGHUP);
}

JNIEXPORT void JNICALL JNI(close)(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
}

/* Foreground process group of the terminal, or -1. */
JNIEXPORT jint JNICALL JNI(foregroundGroup)(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    return tcgetpgrp(fd);
}
