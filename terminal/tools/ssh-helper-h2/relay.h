/* SPDX-License-Identifier: Apache-2.0 — bounded stream queues; no packet allocation. */
#ifndef FX_RELAY_H
#define FX_RELAY_H
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <string.h>
#include <unistd.h>
#define FX_CAP (16*16384)
struct fx_queue { unsigned char b[FX_CAP]; size_t n; };
static int fx_nb(int fd){int f=fcntl(fd,F_GETFL);return f<0?-1:fcntl(fd,F_SETFL,f|O_NONBLOCK);}
static int fx_flush(struct fx_queue *q,int fd){if(!q->n)return 0;ssize_t n=write(fd,q->b,q->n);if(n<0)return errno==EAGAIN||errno==EINTR?0:-1;if(!n)return -1;memmove(q->b,q->b+n,q->n-(size_t)n);q->n-=(size_t)n;return 0;}
static inline int fx_append(struct fx_queue *q,const void *p,size_t n){if(n>FX_CAP-q->n)return -1;memcpy(q->b+q->n,p,n);q->n+=n;return 0;}
#endif
