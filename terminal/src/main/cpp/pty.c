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
#include <sys/socket.h>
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

static void free_array(char **array) {
    if (!array) return;
    for (char **p = array; *p; p++) free(*p);
    free(array);
}

static const char *string_chars(JNIEnv *env, jstring s) {
    const char *utf = s ? (*env)->GetStringUTFChars(env, s, NULL) : NULL;
    if (!utf && !(*env)->ExceptionCheck(env)) throw_io(env, "shell string", s ? ENOMEM : EINVAL);
    return utf;
}

static char **string_array(JNIEnv *env, jobjectArray array) {
    if (!array) { throw_io(env, "shell vector", EINVAL); return NULL; }
    jsize n = (*env)->GetArrayLength(env, array);
    if ((*env)->ExceptionCheck(env)) return NULL;
    char **out = calloc((size_t)n + 1, sizeof(char *));
    if (!out) { throw_io(env, "shell vector", ENOMEM); return NULL; }
    for (jsize i = 0; i < n; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, array, i);
        if ((*env)->ExceptionCheck(env)) goto fail;
        const char *utf = string_chars(env, s);
        if (!utf) {
            if (s) (*env)->DeleteLocalRef(env, s);
            goto fail;
        }
        out[i] = strdup(utf);
        (*env)->ReleaseStringUTFChars(env, s, utf);
        (*env)->DeleteLocalRef(env, s);
        if (!out[i]) { throw_io(env, "shell argument", ENOMEM); goto fail; }
    }
    return out;
fail:
    free_array(out);
    return NULL;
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

/* Linux PID_MAX_LIMIT. The guardian alone dirties pages in this bitmap.
 * Clear on reap, so a later adoption reusing the number gets its own HUP. */
#define PID_LIMIT (1 << 22)
static unsigned char hung_up[PID_LIMIT / 8];

static int64_t now_ms(void);

/* Keep a bounded set of timers, with no post-fork allocation. If occupied,
 * subsequent discoveries wait for a free slot before receiving HUP. A job
 * stuck after KILL retains its bitmap bit but no longer occupies a timer. */
#define GRACE_SLOTS 1024
static struct grace { pid_t pid; int64_t until; } pending[GRACE_SLOTS];
static int pending_count;

static int signal_child(int id, int sig) {
    /* The sole waiter pins the PID between the ownership check and kill. */
    siginfo_t info = {0};
    return waitid(P_PID, (id_t)id, &info, WEXITED | WNOHANG | WNOWAIT) == 0 &&
           !info.si_pid && kill(id, sig) == 0;
}

static void begin_grace(int id) {
    if (id <= 0 || id >= PID_LIMIT || pending_count == GRACE_SLOTS) return;
    unsigned char mask = 1u << (id % 8);
    if (hung_up[id / 8] & mask || !signal_child(id, SIGHUP)) return;
    hung_up[id / 8] |= mask;
    pending[pending_count++] = (struct grace){id, now_ms() + 500};
}

static void forget_child(int id) {
    if (id <= 0 || id >= PID_LIMIT) return;
    hung_up[id / 8] &= ~(1u << (id % 8));
    for (int i = 0; i < pending_count; i++) {
        if (pending[i].pid == id) {
            pending[i] = pending[--pending_count];
            break;
        }
    }
}

static void escalate(int64_t now) {
    for (int i = pending_count - 1; i >= 0; i--) {
        if (now >= pending[i].until && signal_child(pending[i].pid, SIGKILL))
            pending[i] = pending[--pending_count];
    }
}

/* At shutdown consume at most one read per round. A PID plus its
 * separator takes at least two bytes, a getdents64 record at least 24.
 * The open fd holds the position; partial decimal PIDs span reads. */
#define LIST_BATCH 128
struct listing { int fd, task, partial; };

static int read_children(struct listing *list) {
    char buf[2 * LIST_BATCH];
    ssize_t n = read(list->fd, buf, sizeof(buf));
    for (ssize_t i = 0; i < n; i++) {
        if (buf[i] >= '0' && buf[i] <= '9')
            list->partial = list->partial * 10 + (buf[i] - '0');
        else {
            begin_grace(list->partial);
            list->partial = 0;
        }
    }
    if (n == 0 && list->partial) begin_grace(list->partial);
    return (int)n;
}

static int read_proc(int dir, const struct endpoints *keep) {
    _Alignas(struct entry64) char buf[24 * LIST_BATCH];
    long count = syscall(SYS_getdents64, dir, buf, sizeof(buf));
    for (long off = 0; off < count;) {
        struct entry64 *ent = (struct entry64 *)(buf + off);
        off += ent->size;
        int id = number(ent->name);
        if (id < 0) continue;
        if (keep) {
            if (id != dir && id != keep->cancel && id != keep->status &&
                id != keep->requests && id != keep->reports)
                syscall(SYS_close, id);
        } else begin_grace(id);
    }
    return (int)count;
}

/* Startup must finish the inherited descriptor sweep before forking. */
static int close_inherited(const struct endpoints *keep) {
    int dir = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return -1;
    int n;
    do { n = read_proc(dir, keep); } while (n > 0 || (n < 0 && errno == EINTR));
    int error = errno;
    close(dir);
    errno = error;
    return n;
}

static void list_children(struct listing *list) {
    if (list->fd < 0) {
        list->fd = open("/proc/thread-self/children", O_RDONLY | O_CLOEXEC);
        list->task = list->fd >= 0;
        list->partial = 0;
        if (!list->task) // optional CONFIG_PROC_CHILDREN
            list->fd = open("/proc", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (list->fd < 0) return;
    }
    int n = list->task ? read_children(list) : read_proc(list->fd, NULL);
    if (n == 0 || (n < 0 && errno != EINTR)) {
        close(list->fd);
        list->fd = -1;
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

/* Discovery never depends on how many visible jobs survived a signal.
 * Each round advances an independent cursor even while the shell is alive.
 * Throttle every batch, including after KILL and at PID-space wraparound.
 * Scale the pause with scan time, capped at one second for responsiveness. */
#define PROBE_BATCH 4096
static void shutdown_round(pid_t shell, int *probe, struct listing *list, pid_t adopted_near) {
    int64_t start = now_ms();
    escalate(start);
    if (shell > 0) begin_grace(shell);
    // Check hidden PIDs before the listing can take the last grace slots.
    // Never step past an unchecked PID when the timer table fills.
    for (int i = 0; i < PROBE_BATCH && pending_count < GRACE_SLOTS; i++) {
        begin_grace(*probe);
        if (++(*probe) == PID_LIMIT) *probe = 1;
    }
    // Newly adopted descendants may be just behind the sweep cursor.
    if (adopted_near > 0)
        for (int i = 1; i <= LIST_BATCH; i++) begin_grace(adopted_near + i);
    if (list && pending_count < GRACE_SLOTS) list_children(list);
    int64_t elapsed = now_ms() - start;
    int pause_ms = elapsed < 3 ? 25 : elapsed > 100 ? 1000 : (int)elapsed * 10;
    while (poll(NULL, 0, pause_ms) < 0 && errno == EINTR) {}
}

/* Revisit cancellation and escalation even during a stream of exits. */
#define REAP_BATCH 64
static int wait_for_jobs(pid_t shell, struct pollfd *cancel, int skip_listing) {
    struct listing list = {.fd = -1};
    int code = 125, stopping = 0, probe = shell;
    for (;;) {
        pid_t adopted_near = 0;
        for (int i = 0; i < REAP_BATCH; i++) {
            int status;
            pid_t child = waitpid(-1, &status, WNOHANG);
            if (child == -1) {
                if (errno == EINTR) continue;
                return errno == ECHILD ? code : 125;
            }
            if (!child) break;
            forget_child(child);
            if (child == shell) {
                code = exit_code(status);
                probe = shell;
                shell = -1;
                stopping = 1;
            } else if (!adopted_near) adopted_near = child;
        }
        if (!stopping) {
            int rc = poll(cancel, 1, 100);
            if (rc == 0 || (rc < 0 && errno == EINTR)) continue;
            stopping = 1;
        }
        shutdown_round(shell, &probe, skip_listing ? NULL : &list, adopted_near);
    }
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
    if (close_inherited(&e) < 0) report(e.status, "enumerate fds", errno);
#ifdef FX_PTY_TEST
    if (ws.ws_row == 901) raise(SIGSTOP); // controlled pre-release stall
#endif
    if (prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) < 0) report(e.status, "subreaper", errno);
    struct pollfd cancel = {.fd = e.cancel, .events = POLLIN};
    if (poll(&cancel, 1, 0) > 0) _exit(125);
    // Until the app acknowledges readiness it can kill us without
    // orphaning a shell. After that point only this guardian owns teardown.
    report(e.status, "guardian", 0);
    char go;
    ssize_t n;
    do { n = read(e.status, &go, 1); } while (n < 0 && errno == EINTR);
    if (n != 1 || poll(&cancel, 1, 0) > 0) _exit(125);
    // Fork semantics without re-entering inherited pthread_atfork handlers.
    pid_t shell = (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0);
    if (shell < 0) report(e.status, "fork shell", errno);
    if (shell == 0) {
#ifdef FX_PTY_TEST
        if (ws.ws_row == 902) syscall(SYS_kill, syscall(SYS_getpid), SIGSTOP);
#endif
        run_shell(e, slave_name, ws, path, argv, envp, cwd);
        _exit(126);
    }
    close(e.status);
    if (e.requests >= 0) { close(e.requests); close(e.reports); }

    int skip_listing = 0;
#ifdef FX_PTY_TEST
    skip_listing = ws.ws_row == 903;
#endif
    _exit(wait_for_jobs(shell, &cancel, skip_listing));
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
    const char *path = NULL, *cwd = NULL;
    char **argv = NULL, **envp = NULL;
    int master = -1, req[2] = {-1, -1}, evt[2] = {-1, -1}, status[2] = {-1, -1};
    jintArray result = NULL;
    if (!(path = string_chars(env, jpath)) || !(cwd = string_chars(env, jcwd)) ||
        !(argv = string_array(env, jargv)) || !(envp = string_array(env, jenv))) goto done;
    result = (*env)->NewIntArray(env, 5);
    char slave_name[128];
    if (!result) goto done;
    master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    if (master < 0) { throw_io(env, "posix_openpt", errno); goto done; }
    if (grantpt(master) || unlockpt(master)) { throw_io(env, "unlockpt", errno); goto done; }
    int rc = ptsname_r(master, slave_name, sizeof(slave_name));
    if (rc) { throw_io(env, "ptsname_r", rc); goto done; }
    if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, status) || high(&status[1]) ||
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
    if (path) (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (cwd) (*env)->ReleaseStringUTFChars(env, jcwd, cwd);
    free_array(argv); free_array(envp);
    return result;
}

JNIEXPORT void JNICALL JNI(awaitExec)(JNIEnv *env, jclass cls, jint status, jint cancel, jint timeout, jint guardian) {
    (void)cls;
    int64_t deadline = now_ms() + timeout;
    struct pollfd fds[] = {{status, POLLIN, 0}, {cancel, POLLIN, 0}};
    int released = 0, attempted = 0;
    for (;;) {
        int64_t left = deadline - now_ms();
        int rc = left > 0 ? poll(fds, 2, (int)left) : 0;
        if (rc < 0 && errno == EINTR) continue;
        if (rc <= 0) { throw_io(env, "shell startup", rc ? errno : ETIMEDOUT); break; }
        if (fds[1].revents) { throw_io(env, "shell startup", ECANCELED); break; }
        struct startup msg;
        ssize_t n = read(status, &msg, sizeof(msg));
        if (n < 0 && errno == EINTR) continue;
        // CLOEXEC or death after the attempt marker. Not proof of a live image.
        if (n == 0 && attempted) return;
        if (n != sizeof(msg)) { throw_io(env, "shell bootstrap", EIO); break; }
        if (msg.error) { throw_io(env, msg.stage, msg.error); break; }
        if (!released) {
            if (send(status, "G", 1, MSG_NOSIGNAL) != 1) {
                throw_io(env, "guardian release", errno);
                break;
            }
            released = 1;
        } else attempted = 1;
    }
    // The caller must not start its waitpid until this method returns.
    if (!released && guardian > 0) kill(guardian, SIGKILL);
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
