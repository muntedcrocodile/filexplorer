/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_WRITER_H
#define FX_CUSTODIAN_WRITER_H
#include "journal.h"
#include "wire.h"
#include <sys/types.h>
#include <stdint.h>
#define FXW_CAP 32
#define FXW_BODY 16384
struct fxw_pending {uint64_t id;unsigned kind,state;size_t size;unsigned char body[FXW_BODY];};
struct fxc_writer {
 int fd,child_endpoint,held,child_exited,close_unknown;
 pid_t child;
 uint64_t next,delivered;
 struct fxw_pending pending[FXW_CAP];
};
uint64_t fxc_writer_retire(struct fxc_writer *w,unsigned kind,uint64_t native,const unsigned char *body,size_t size);
uint64_t fxc_writer_attachment(struct fxc_writer *w,unsigned kind,const unsigned char body[256]);
void fxc_writer_init(struct fxc_writer *w);
/* Actual holder exists before socket/fork. Parent keeps original store exclusion;
 * child owns only metadata IO, never PTY/native/listener/bridge descriptors. */
int fxc_writer_open(struct fxc_writer *w,struct fxc_journal *journal);
/* 0 means pure local capacity refusal, never queued. Actual row precedes send. */
uint64_t fxc_writer_epoch(struct fxc_writer *w,const unsigned char service[32],const unsigned char source[32]);
uint64_t fxc_writer_control(struct fxc_writer *w,const struct fxc_envelope *request,uint64_t native,const char session[16]);
uint64_t fxc_writer_record(struct fxc_writer *w,unsigned kind,uint64_t native,const unsigned char *body,size_t size);
/* Observation pump never waits on fsync; result0pending/1durable/2unknown. */
void fxc_writer_pump(struct fxc_writer *w);
int fxc_writer_consume(struct fxc_writer *w,uint64_t id);
unsigned fxc_writer_result(struct fxc_writer *w,uint64_t id);
#endif
