/* Original implementation for FileXplorer, not copied from Termux JNI.
 * SPDX-License-Identifier: Apache-2.0 */
#define _GNU_SOURCE
#include "pty.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

static void child_failure(int error_fd) {
    int saved = errno;
    /* sizeof(int) <= PIPE_BUF. Never run Java, malloc, stdio or exit handlers after fork. */
    ssize_t ignored;
    do { ignored = write(error_fd, &saved, sizeof(saved)); } while (ignored < 0 && errno == EINTR);
    _exit(127);
}

int fx_spawn(const char *shell, const char *cwd, char *const env[],
             unsigned short rows, unsigned short columns,
             unsigned short width, unsigned short height, int result[2]) {
    if (!rows || !columns) return -EINVAL;
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC | O_NONBLOCK);
    if (master < 0) return -errno;
    int saved = 0, errors[2] = {-1, -1};
    char slave_path[128];
    if (grantpt(master) || unlockpt(master)) { saved = errno; goto fail; }
    int rc = ptsname_r(master, slave_path, sizeof(slave_path));
    if (rc) { saved = rc; goto fail; }
    if (pipe2(errors, O_CLOEXEC)) { saved = errno; goto fail; }
    if (errors[1] <= 3) {
        int moved = fcntl(errors[1], F_DUPFD_CLOEXEC, 4);
        if (moved < 0) { saved = errno; goto fail; }
        close(errors[1]); errors[1] = moved;
    }
    /* Move error writer to fd 3 in the child, then close every inherited app descriptor.
     * close_range is preferred; RLIMIT fallback works on older Android kernels. */
    struct rlimit limit;
    if (getrlimit(RLIMIT_NOFILE, &limit)) { saved = errno; goto fail; }
    rlim_t max_fd = limit.rlim_cur;
    if (max_fd == RLIM_INFINITY || max_fd > INT_MAX) max_fd = INT_MAX;
    struct winsize size = {rows, columns, width, height};
    sigset_t empty;
    sigemptyset(&empty);
    struct sigaction action = {.sa_handler = SIG_DFL};
    sigemptyset(&action.sa_mask);
    char *const args[] = {(char *)shell, "-i", NULL};
    pid_t pid = fork();
    if (pid < 0) { saved = errno; goto fail; }
    if (pid == 0) {
        close(errors[0]);
        if (setsid() < 0) child_failure(errors[1]);
        int slave = open(slave_path, O_RDWR | O_NOCTTY);
        if (slave < 0) child_failure(errors[1]);
        if (ioctl(slave, TIOCSCTTY, 0) || ioctl(slave, TIOCSWINSZ, &size)) child_failure(errors[1]);
        if (tcsetpgrp(slave, getpid())) child_failure(errors[1]);
        /* Explicit sane line discipline. Programs remain free to change it. */
        struct termios term;
        if (tcgetattr(slave, &term)) child_failure(errors[1]);
        term.c_iflag = ICRNL | IXON | IUTF8;
        term.c_oflag = OPOST | ONLCR;
        term.c_lflag = ISIG | ICANON | ECHO | ECHOE | ECHOK | IEXTEN;
        term.c_cflag = (term.c_cflag & ~(CSIZE | PARENB)) | CS8 | CREAD;
        term.c_cc[VINTR] = 3; term.c_cc[VQUIT] = 28; term.c_cc[VERASE] = 127;
        term.c_cc[VKILL] = 21; term.c_cc[VEOF] = 4; term.c_cc[VSUSP] = 26;
        term.c_cc[VSTART] = 17; term.c_cc[VSTOP] = 19;
        term.c_cc[VMIN] = 1; term.c_cc[VTIME] = 0;
        if (tcsetattr(slave, TCSANOW, &term)) child_failure(errors[1]);
        for (int fd = 0; fd < 3; ++fd) if (dup2(slave, fd) < 0) child_failure(errors[1]);
        if (dup3(errors[1], 3, O_CLOEXEC) < 0) child_failure(errors[1]);
        /* No descriptors, including app sockets and credentials, leak into the shell. */
#ifdef SYS_close_range
        if (syscall(SYS_close_range, 4U, ~0U, 0) < 0)
#endif
            for (int fd = 4; (rlim_t)fd < max_fd; ++fd) close(fd);
        for (int sig = 1; sig < NSIG; ++sig) sigaction(sig, &action, NULL);
        sigprocmask(SIG_SETMASK, &empty, NULL);
        if (chdir(cwd)) child_failure(3);
        execve(shell, args, env);
        child_failure(3);
    }
    close(errors[1]); errors[1] = -1;
    /* CLOEXEC closes this pipe only on successful exec. Never advertise a failed chdir/exec. */
    ssize_t got;
    do { got = read(errors[0], &saved, sizeof(saved)); } while (got < 0 && errno == EINTR);
    if (got != 0) {
        if (got < 0) { saved = errno; kill(pid, SIGKILL); }
        int status;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
        if (!saved) saved = EIO;
        goto fail;
    }
    close(errors[0]);
    result[0] = master; result[1] = pid;
    return 0;
fail:
    if (errors[0] >= 0) close(errors[0]);
    if (errors[1] >= 0) close(errors[1]);
    close(master);
    return -saved;
}

int fx_read(int fd, void *buffer, size_t count, int timeout_ms) {
    struct pollfd p = {.fd = fd, .events = POLLIN};
    int rc;
    do { rc = poll(&p, 1, timeout_ms); } while (rc < 0 && errno == EINTR);
    if (rc <= 0) return rc < 0 ? -errno : 0;
    ssize_t n;
    do { n = read(fd, buffer, count); } while (n < 0 && errno == EINTR);
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
    if (n == 0 || (n < 0 && errno == EIO)) return -EPIPE; /* Linux PTY slave closed */
    return n < 0 ? -errno : (int)n;
}
int fx_write(int fd, const void *buffer, size_t count) {
    ssize_t n;
    do { n = write(fd, buffer, count); } while (n < 0 && errno == EINTR);
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return 0;
    return n < 0 ? -errno : (int)n;
}
int fx_resize(int fd, unsigned short rows, unsigned short columns,
              unsigned short width, unsigned short height) {
    if (!rows || !columns) return -EINVAL;
    struct winsize size = {rows, columns, width, height};
    return ioctl(fd, TIOCSWINSZ, &size) < 0 ? -errno : 0;
}
int fx_wait(pid_t pid) {
    int status;
    pid_t result;
    do { result = waitpid(pid, &status, WNOHANG); } while (result < 0 && errno == EINTR);
    if (!result) return INT_MIN;
    if (result < 0) return -255;
    return WIFEXITED(status) ? WEXITSTATUS(status) : -WTERMSIG(status);
}
int fx_signal(int fd, pid_t shell, int signal_number) {
    pid_t foreground = tcgetpgrp(fd);
    if (foreground > 0 && foreground != shell && foreground != getpgrp()) {
        kill(-foreground, signal_number);
        if (signal_number == SIGHUP) kill(-foreground, SIGCONT);
    }
    if (shell > 0 && shell != getpgrp()) {
        if (kill(-shell, signal_number) && errno != ESRCH) return -errno;
        if (signal_number == SIGHUP) kill(-shell, SIGCONT);
    }
    return 0;
}
int fx_close(int fd) { return close(fd) < 0 ? -errno : 0; }
