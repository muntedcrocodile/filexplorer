/* SPDX-License-Identifier: AGPL-3.0-or-later
 * Exercise the production shutdown rounds with an uninterruptible shell and
 * visible job. The kernel continues to accept signals but neither exits.
 * No PID is actually signalled. The waitid, kill and time calls are wrapped
 * at link time, and the children file contains only the visible job. */
#include "../../main/cpp/pty.c"
#include <assert.h>

static struct job {
    int pid;
    int hup, escalation;
    int64_t hup_at;
} jobs[] = {{.pid = 100}, {.pid = 101}, {.pid = 105}, {.pid = 150000}};
static int64_t millis;
static int checks, sleeps;

int __wrap_open(const char *path, int flags, ...) {
    (void)flags;
    assert(strcmp(path, "/proc/thread-self/children") == 0);
    int fds[2];
    assert(pipe(fds) == 0);
    assert(write(fds[1], "101 ", 4) == 4);
    close(fds[1]);
    return fds[0];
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
    assert(fds == NULL && n == 0 && timeout >= 25);
    assert(checks <= PROBE_BATCH + 6);
    assert(timeout >= 10 * (checks / 1024));
    checks = 0;
    sleeps++;
    millis += timeout;
    return 0;
}

int main(void) {
    int probe = 100;
    for (int i = 0; i < PID_LIMIT / PROBE_BATCH + 2; i++) {
        shutdown_round(100, &probe, 0);
        assert(sleeps == i + 1);
        if (i == 0) assert(jobs[2].hup == 1);
        if (i == 24) assert(jobs[1].escalation && !jobs[3].hup);
        if (i == 60) assert(jobs[3].escalation);
    }
    for (size_t i = 0; i < sizeof(jobs) / sizeof(*jobs); i++)
        assert(jobs[i].hup == 1 && jobs[i].escalation == 1);
    assert(probe < 100 + PROBE_BATCH * 3); // crossed PID_LIMIT
    assert(pending_count == 0);
    printf("%d batches, %d sleeps, %lld ms virtual elapsed\n",
           PID_LIMIT / PROBE_BATCH + 2, sleeps, (long long)millis);
}
