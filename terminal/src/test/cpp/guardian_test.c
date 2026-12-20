/* SPDX-License-Identifier: AGPL-3.0-or-later
 * Exercise the production shutdown rounds with an uninterruptible shell and
 * visible job. The kernel continues to accept signals but neither exits.
 * No PID is actually signalled. The waitid, kill and time calls are wrapped
 * at link time. Both procfs paths supply multi-round listings. */
#include "../../main/cpp/pty.c"
#include <assert.h>
#include <stdarg.h>

static struct job {
    int pid;
    int hup, escalation;
    int64_t hup_at;
} jobs[] = {{.pid = 100}, {.pid = 3000000}, {.pid = 105}, {.pid = 150000}};
static int64_t millis;
static int checks, sleeps;

static int use_proc, directory_reads, reaps, cancel_checks;

int __wrap_open(const char *path, int flags, ...) {
    (void)flags;
    if (use_proc) {
        if (!strcmp(path, "/proc/thread-self/children")) { errno = ENOENT; return -1; }
        assert(!strcmp(path, "/proc"));
        return dup(STDOUT_FILENO);
    }
    assert(!strcmp(path, "/proc/thread-self/children"));
    int fds[2];
    assert(pipe(fds) == 0);
    // A full batch of entries, then a PID split across reads two and three.
    char buf[2 * LIST_BATCH + 255 + 8];
    for (int i = 0; i < 2 * LIST_BATCH; i += 2) memcpy(buf + i, "1 ", 2);
    for (int i = 0; i < 255; i += 5) memcpy(buf + 2 * LIST_BATCH + i, "2222 ", 5);
    memcpy(buf + sizeof(buf) - 8, "3000000 ", 8);
    assert(write(fds[1], buf, sizeof(buf)) == sizeof(buf));
    close(fds[1]);
    return fds[0];
}

long __wrap_syscall(long number, ...) {
    assert(number == SYS_getdents64 && use_proc);
    va_list args;
    va_start(args, number);
    (void)va_arg(args, int);
    char *buf = va_arg(args, char *);
    size_t size = va_arg(args, size_t);
    va_end(args);
    assert(size == 24 * LIST_BATCH);
    // A never-ending /proc listing. No second read before the next sleep.
    assert(++directory_reads == sleeps + 1);
    for (size_t off = 0; off < size; off += 24) {
        struct entry64 *entry = (struct entry64 *)(buf + off);
        entry->size = 24;
        strcpy(entry->name, "1");
    }
    return (long)size;
}

pid_t __wrap_waitpid(pid_t pid, int *status, int options) {
    assert(pid == -1 && options == WNOHANG);
    if (reaps == REAP_BATCH * 3) { errno = ECHILD; return -1; }
    assert(reaps / REAP_BATCH == sleeps);
    *status = 0;
    return 10000 + 2 * reaps++;
}

static struct job *owned(int pid) {
    for (size_t i = 0; i < sizeof(jobs) / sizeof(*jobs); i++)
        if (jobs[i].pid == pid) return &jobs[i];
    return NULL;
}

int __wrap_waitid(idtype_t type, id_t pid, siginfo_t *info, int options) {
    assert(type == P_PID && options == (WEXITED | WNOHANG | WNOWAIT));
    // Simulate four milliseconds of kernel work per batch.
    if (++checks % 1024 == 0) millis++;
    info->si_pid = 0;
    if (owned(pid)) return 0;
    errno = ECHILD;
    return -1;
}

int __wrap_kill(pid_t pid, int sig) {
    struct job *job = owned(pid);
    assert(job);
    if (sig == SIGHUP) {
        assert(++job->hup == 1);
        job->hup_at = millis;
    } else {
        assert(sig == SIGKILL && job->hup == 1 && millis >= job->hup_at + 500);
        assert(++job->escalation == 1);
    }
    return 0;
}

int __wrap_clock_gettime(clockid_t clock, struct timespec *ts) {
    assert(clock == CLOCK_MONOTONIC);
    ts->tv_sec = millis / 1000;
    ts->tv_nsec = millis % 1000 * 1000000;
    return 0;
}

int __wrap_poll(struct pollfd *fds, nfds_t n, int timeout) {
    if (fds) {
        assert(n == 1 && timeout == 100 && reaps == REAP_BATCH);
        cancel_checks++;
        return 1;
    }
    assert(n == 0 && timeout >= 25);
    assert(checks <= PROBE_BATCH + LIST_BATCH + 6);
    assert(timeout >= 10 * (checks / 1024));
    checks = 0;
    sleeps++;
    millis += timeout;
    return 0;
}

int main(void) {
    struct listing list = {.fd = -1};
    int probe = 100;
    for (int i = 0; i < PID_LIMIT / PROBE_BATCH + 2; i++) {
        shutdown_round(100, &probe, &list, 0);
        assert(sleeps == i + 1);
        if (i == 0) assert(jobs[2].hup == 1 && !jobs[1].hup);
        if (i == 1) assert(list.partial == 3 && !jobs[1].hup);
        if (i == 2) assert(jobs[1].hup == 1);
        if (i == 24) assert(jobs[1].escalation && !jobs[3].hup);
        if (i == 60) assert(jobs[3].escalation);
    }
    for (size_t i = 0; i < sizeof(jobs) / sizeof(*jobs); i++)
        assert(jobs[i].hup == 1 && jobs[i].escalation == 1);
    assert(probe < 100 + PROBE_BATCH * 3); // crossed PID_LIMIT
    assert(pending_count == 0);
    if (list.fd >= 0) close(list.fd);
    printf("%d batches, %d sleeps, %lld ms virtual elapsed\n",
           PID_LIMIT / PROBE_BATCH + 2, sleeps, (long long)millis);

    // Preserve the cursor at capacity, then check that exact PID first.
    sleeps = 0;
    use_proc = 1;
    list.fd = -1;
    probe = 105;
    forget_child(105);
    jobs[2] = (struct job){.pid = 105};
    pending_count = GRACE_SLOTS;
    for (int i = 0; i < GRACE_SLOTS; i++) pending[i].until = millis + 500;
    shutdown_round(-1, &probe, NULL, 0);
    assert(probe == 105 && !jobs[2].hup);
    pending_count = 0;
    sleeps = 0;
    for (int i = 0; i < 5; i++) {
        shutdown_round(-1, &probe, &list, 0);
        assert(jobs[2].hup && directory_reads == i + 1);
    }
    close(list.fd);
    printf("%d proc reads in %d rounds, %d entries per read\n", directory_reads, sleeps, LIST_BATCH);

    // A late adoption behind the numeric cursor is found near a reaped
    // parent without abandoning the forward sweep.
    jobs[2] = (struct job){.pid = 10005};
    forget_child(105);
    sleeps = 0;
    struct pollfd cancel = {.fd = -1};
    assert(wait_for_jobs(200000, &cancel, 1) == 125);
    assert(cancel_checks == 1 && sleeps == 3 && jobs[2].hup == 1);
    printf("%d exits in %d rounds, cancellation checked after %d\n", reaps, sleeps, REAP_BATCH);
}
