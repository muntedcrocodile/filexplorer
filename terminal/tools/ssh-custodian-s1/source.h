/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_SOURCE_H
#define FX_CUSTODIAN_SOURCE_H
#include <sys/types.h>
#include <stdint.h>
#include <stddef.h>
struct fxc_policy { const char *shell,*cwd,*home,*terminfo; };
struct fxc_source {
 int master,control,exec_error;
 int owned[8],failed_fd[32];unsigned failed_count;
 pid_t child;
 int started,parent_exited,parent_status,pty_eof,control_lost,close_unknown;
 uint64_t native_sequence,native_epoch;
 char native_session[17];
};
void fxc_source_init(struct fxc_source *s);
/* Actual source is registered/epoch durable BEFORE this function. No command/env is
 * accepted from a client. All owned argv/env bytes are computed before fork. */
int fxc_source_start(struct fxc_source *s,const struct fxc_policy *p,const unsigned short size[4]);
/* Returns native report length, 0=would block, -1=lost. Not child PTY bytes. */
int fxc_source_native(struct fxc_source *s,unsigned char bytes[20001]);
void fxc_source_reap(struct fxc_source *s);
/* Single actual PTY syscall; short/error is UNKNOWN and MUST NOT be replayed. */
int fxc_source_input(struct fxc_source *s,const unsigned char *bytes,size_t n);
int fxc_source_resize(struct fxc_source *s,const unsigned short size[4]);
#endif
