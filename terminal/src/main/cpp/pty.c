/* SPDX-License-Identifier: AGPL-3.0-or-later
 * PTY bridge: spawns a program on a new pseudo-terminal as a session leader with a
 * controlling terminal, optionally passing a two-pipe side channel for the shell
 * integration: fd 3 is the read end of the app->shell pipe and fd 4 is the write end
 * of the shell->app pipe. Pipes (unlike sockets) can be reopened close-on-exec through
 * /proc/self/fd by the shell, so programs started from the shell do not inherit them. */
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

/* Moves fd to a descriptor >= 10 (close-on-exec), closing the original. */
static int move_high(int fd) {
    if (fd < 0) return fd;
    int moved = fcntl(fd, F_DUPFD_CLOEXEC, 10);
    close(fd);
    return moved;
}

/* Returns {masterFd, pid, toShellFd, fromShellFd}; the side fds are -1 unless
 * withSideChannel. */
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
    int master = -1, req[2] = {-1, -1}, evt[2] = {-1, -1};
    jintArray result = NULL;
    char slave_name[128];

    master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) { throw_io(env, "posix_openpt", errno); goto done; }
    if (grantpt(master) || unlockpt(master)) { throw_io(env, "unlockpt", errno); goto done; }
    int rc = ptsname_r(master, slave_name, sizeof(slave_name));
    if (rc) { throw_io(env, "ptsname_r", rc); goto done; }
    if (withSideChannel && (pipe2(req, O_CLOEXEC) || pipe2(evt, O_CLOEXEC))) {
        throw_io(env, "pipe2", errno); goto done;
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
        if (req[0] >= 0 && evt[1] >= 0) {
            /* Move both ends out of the way first so dup2 onto 3/4 cannot clobber them. */
            int in = move_high(req[0]), out = move_high(evt[1]);
            if (in < 0 || out < 0 || dup2(in, 3) != 3 || dup2(out, 4) != 4) _exit(124);
            keep = 5;
        }
        /* Close inherited descriptors with a bounded loop. close_range(keep, ~0U) is avoided:
         * some vendor 4.9 kernels carry a backport that walks the whole 32-bit range inside a
         * single uninterruptible syscall, spinning forever and ignoring SIGKILL. */
        for (rlim_t fd = (rlim_t)keep; fd < max_fd; fd++) close((int)fd);
        if (chdir(cwd) != 0 && chdir("/") != 0) _exit(125);
        execve(path, argv, envp);
        _exit(127);
    }
    if (req[0] >= 0) { close(req[0]); req[0] = -1; }
    if (evt[1] >= 0) { close(evt[1]); evt[1] = -1; }
    jint values[4] = {master, pid, req[1], evt[0]};
    result = (*env)->NewIntArray(env, 4);
    if (result) {
        (*env)->SetIntArrayRegion(env, result, 0, 4, values);
        master = -1; req[1] = -1; evt[0] = -1;
    }

done:
    if (master >= 0) close(master);
    for (int i = 0; i < 2; i++) {
        if (req[i] >= 0) close(req[i]);
        if (evt[i] >= 0) close(evt[i]);
    }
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

/* Sends a signal to the session's process group (the shell is its leader). */
JNIEXPORT void JNICALL JNI(signalGroup)(JNIEnv *env, jclass cls, jint pid, jint sig) {
    (void)env; (void)cls;
    if (pid > 0) kill(-pid, sig);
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
