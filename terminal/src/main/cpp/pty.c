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
#include <sys/prctl.h>
#include <stdint.h>
#include <time.h>
#include <poll.h>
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

/* In both post-fork children avoid stdio, allocation and Android's fdsan
 * bookkeeping for inherited VM descriptors. No close_range: a vendor 4.9
 * backport spins on UINT_MAX. Enumerate the actual table, even above rlim_cur. */
struct entry64 {
    uint64_t ino;
    int64_t off;
    unsigned short size;
    unsigned char type;
    char name[];
};

static int number(const char *s) {
    int n = 0;
    for (; *s; s++) {
        if (*s < '0' || *s > '9' || n > (INT_MAX - (*s - '0')) / 10) return -1;
        n = n * 10 + *s - '0';
    }
    return n;
}

struct endpoints { int cancel, status, requests, reports; };

static int visit_proc(const struct endpoints *keep, int sig) {
    int dir = open(keep ? "/proc/self/fd" : "/proc", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    for (;;) {
        _Alignas(struct entry64) char buf[4096];
        long count = syscall(SYS_getdents64, dir, buf, sizeof(buf));
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) {
            int error = errno;
            close(dir);
            errno = error;
            return (int)count;
        }
        for (long off = 0; off < count;) {
            struct entry64 *ent = (struct entry64 *)(buf + off);
            off += ent->size;
            int id = number(ent->name);
            if (id < 0) continue;
            if (keep) {
                if (id != dir && id != keep->cancel && id != keep->status &&
                    id != keep->requests && id != keep->reports)
                    syscall(SYS_close, id);
            } else if (id > 0) {
                /* Never signal a PID merely because it was listed. Only this
                 * single-threaded subreaper can reap one of its own children,
                 * so the number stays pinned until after kill returns. */
                siginfo_t info = {0};
                if (waitid(P_PID, (id_t)id, &info, WEXITED | WNOHANG | WNOWAIT) == 0 &&
                    info.si_pid == 0) kill(id, sig);
            }
        }
    }
}

struct startup { int error; char stage[32]; };

static void report(int fd, const char *stage, int error) {
    struct startup msg = {.error = error};
    for (size_t i = 0; i + 1 < sizeof(msg.stage) && stage[i]; i++) msg.stage[i] = stage[i];
    ssize_t n;
    do { n = write(fd, &msg, sizeof(msg)); } while (n < 0 && errno == EINTR);
    if (n != sizeof(msg) || error) _exit(126);
}

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void run_shell(struct endpoints e, const char *slave_name, struct winsize ws,
                      const char *path, char **argv, char **envp, const char *cwd) {
    syscall(SYS_close, e.cancel);
    if (setsid() < 0) report(e.status, "setsid", errno);
    int slave = open(slave_name, O_RDWR | O_NOCTTY);
    if (slave < 0) report(e.status, "open slave", errno);
    if (ioctl(slave, TIOCSCTTY, 0) < 0) report(e.status, "TIOCSCTTY", errno);
    if (ioctl(slave, TIOCSWINSZ, &ws) < 0) report(e.status, "TIOCSWINSZ", errno);
    struct termios t;
    if (tcgetattr(slave, &t) == 0) {
        t.c_iflag |= IUTF8;
        tcsetattr(slave, TCSANOW, &t);
    }
    for (int i = 0; i <= 2; i++)
        if (dup2(slave, i) < 0) report(e.status, "dup2 stdio", errno);
    if (slave > 2) close(slave);
    if (e.requests >= 0 && (dup2(e.requests, 3) < 0 || dup2(e.reports, 4) < 0))
        report(e.status, "dup2 sync", errno);
    if (chdir(cwd) < 0) report(e.status, "chdir", errno);
    report(e.status, "execve", 0);
    execve(path, argv, envp);
    report(e.status, "execve", errno);
}

static int exit_code(int status) {
    return WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
}

/* One guardian per terminal. It never owns the master while waiting. Death
 * of the app closes the sole write end of cancel. The shell may set up job
 * control, and its children may fork again; orphaned jobs become our own
 * children when each parent dies, irrespective of their process groups. */
static void supervise(struct endpoints e, const char *slave_name, struct winsize ws,
                      const char *path, char **argv, char **envp, const char *cwd) {
    sigset_t none;
    sigemptyset(&none);
    for (int s = 1; s < 32; s++) signal(s, SIG_DFL);
    sigprocmask(SIG_SETMASK, &none, NULL);
    /* No other app handles (including the PTY master) survive this sweep. */
    if (visit_proc(&e, 0) < 0) report(e.status, "enumerate fds", errno);
    if (prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) < 0) report(e.status, "subreaper", errno);
    struct pollfd cancel = {.fd = e.cancel, .events = POLLIN};
    if (poll(&cancel, 1, 0) > 0) _exit(125);
    pid_t shell = fork();
    if (shell < 0) report(e.status, "fork shell", errno);
    if (shell == 0) {
        run_shell(e, slave_name, ws, path, argv, envp, cwd);
        _exit(126);
    }
    close(e.status);
    if (e.requests >= 0) { close(e.requests); close(e.reports); }

    int code = 125, status;
    int64_t deadline = 0;
    for (;;) {
        pid_t child = waitpid(-1, &status, WNOHANG);
        if (child == -1) {
            if (errno == EINTR) continue;
            _exit(errno == ECHILD ? code : 125);
        }
        if (child > 0) {
            if (child == shell) {
                code = exit_code(status);
                shell = -1;
                if (!deadline) deadline = now_ms() + 500;
            }
            continue;
        }
        if (!deadline) {
            int rc = poll(&cancel, 1, 100);
            if (rc == 0 || (rc < 0 && errno == EINTR)) continue;
            deadline = now_ms() + 500;
            kill(shell, SIGHUP); // unreaped direct child, including before setsid
        } else {
            int sig = now_ms() < deadline ? SIGHUP : SIGKILL;
            if (shell > 0) kill(shell, sig);
            else if (visit_proc(NULL, sig) < 0) _exit(125);
            poll(NULL, 0, 25);
        }
    }
}

/* Reserve descriptors outside the stdio and sync range before fork. */
static int high(int *fd) {
    if (*fd > 4) return 0;
    int moved = fcntl(*fd, F_DUPFD_CLOEXEC, 5);
    if (moved < 0) return -1;
    close(*fd);
    *fd = moved;
    return 0;
}

JNIEXPORT jintArray JNICALL JNI(spawn)(JNIEnv *env, jclass cls, jstring jpath, jobjectArray jargv,
                                       jobjectArray jenv, jstring jcwd, jint rows, jint cols,
                                       jboolean withSideChannel, jint cancel) {
    (void)cls;
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    const char *cwd = (*env)->GetStringUTFChars(env, jcwd, NULL);
    char **argv = string_array(env, jargv), **envp = string_array(env, jenv);
    int master = -1, req[2] = {-1, -1}, evt[2] = {-1, -1}, status[2] = {-1, -1};
    jintArray result = (*env)->NewIntArray(env, 5);
    char slave_name[128];
    if (!result) goto done;
    master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    if (master < 0) { throw_io(env, "posix_openpt", errno); goto done; }
    if (grantpt(master) || unlockpt(master)) { throw_io(env, "unlockpt", errno); goto done; }
    int rc = ptsname_r(master, slave_name, sizeof(slave_name));
    if (rc) { throw_io(env, "ptsname_r", rc); goto done; }
    if (pipe2(status, O_CLOEXEC) || high(&status[1]) ||
        (withSideChannel && (pipe2(req, O_CLOEXEC) || pipe2(evt, O_CLOEXEC) ||
                             high(&req[0]) || high(&evt[1]) ||
                             fcntl(req[1], F_SETFL, O_NONBLOCK) < 0 ||
                             fcntl(evt[0], F_SETFL, O_NONBLOCK) < 0))) {
        throw_io(env, "setup pipes", errno); goto done;
    }
    struct endpoints ends = {cancel, status[1], req[0], evt[1]};
    struct winsize ws = {(unsigned short)rows, (unsigned short)cols, 0, 0};
    pid_t pid = fork();
    if (pid < 0) { throw_io(env, "fork", errno); goto done; }
    if (pid == 0) {
        supervise(ends, slave_name, ws, path, argv, envp, cwd);
        _exit(126);
    }
    jint values[5] = {master, pid, req[1], evt[0], status[0]};
    (*env)->SetIntArrayRegion(env, result, 0, 5, values);
    master = req[1] = evt[0] = status[0] = -1;

done:
    if (master >= 0) close(master);
    for (int i = 0; i < 2; i++) {
        if (req[i] >= 0) close(req[i]);
        if (evt[i] >= 0) close(evt[i]);
        if (status[i] >= 0) close(status[i]);
    }
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
    free_array(argv); free_array(envp);
    return result;
}

JNIEXPORT void JNICALL JNI(awaitExec)(JNIEnv *env, jclass cls, jint status, jint cancel, jint timeout) {
    (void)cls;
    int64_t deadline = now_ms() + timeout;
    struct pollfd fds[] = {{status, POLLIN, 0}, {cancel, POLLIN, 0}};
    int attempted = 0;
    for (;;) {
        int64_t left = deadline - now_ms();
        int rc = left > 0 ? poll(fds, 2, (int)left) : 0;
        if (rc < 0 && errno == EINTR) continue;
        if (rc <= 0) { throw_io(env, "shell startup", rc ? errno : ETIMEDOUT); return; }
        if (fds[1].revents) { throw_io(env, "shell startup", ECANCELED); return; }
        struct startup msg;
        ssize_t n = read(status, &msg, sizeof(msg));
        if (n < 0 && errno == EINTR) continue;
        if (n == 0 && attempted) return; // CLOEXEC
        if (n != sizeof(msg)) { throw_io(env, "shell bootstrap", EIO); return; }
        if (msg.error) { throw_io(env, msg.stage, msg.error); return; }
        attempted = 1;
    }
}

JNIEXPORT jintArray JNICALL JNI(wakeup)(JNIEnv *env, jclass cls) {
    (void)cls;
    jintArray result = (*env)->NewIntArray(env, 2);
    if (!result) return NULL;
    int fds[2];
    if (pipe2(fds, O_CLOEXEC | O_NONBLOCK)) { throw_io(env, "wakeup pipe", errno); return NULL; }
    (*env)->SetIntArrayRegion(env, result, 0, 2, fds);
    return result;
}

JNIEXPORT void JNICALL JNI(resize)(JNIEnv *env, jclass cls, jint fd, jint rows, jint cols) {
    (void)env; (void)cls;
    struct winsize ws = {(unsigned short)rows, (unsigned short)cols, 0, 0};
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT jint JNICALL JNI(waitFor)(JNIEnv *env, jclass cls, jint pid) {
    (void)env; (void)cls;
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {
        if (errno != EINTR) return -1;
    }
    return exit_code(status);
}

JNIEXPORT void JNICALL JNI(close)(JNIEnv *env, jclass cls, jint fd) {
    (void)env; (void)cls;
    if (fd >= 0) close(fd);
}
