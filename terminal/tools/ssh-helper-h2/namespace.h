/* SPDX-License-Identifier: Apache-2.0 — H2 HOST PROOF ONLY. */
#ifndef FX_NAMESPACE_H
#define FX_NAMESPACE_H
#include <stdint.h>
#include <stddef.h>
#include <sys/types.h>
#define FX_NAME "namespace-v1@filexplorer.invalid"
#define FX_REQUEST 137
#define FX_REPORT 208
#define FX_POLICY "/opt/filexplorer-h2/policy.bin"
enum { FX_OK=0, FX_INVALID=1, FX_UNSUPPORTED=2, FX_REFUSED=3 };
enum { FX_REASON_OK=0, FX_REASON_EVIDENCE=1, FX_REASON_POLICY=2,
       FX_REASON_PROTOCOL=3, FX_REASON_TRAFFIC=4, FX_REASON_SLOT=5 };
struct fx_sample { int root, ns, pidfd; pid_t child; uint64_t mask;
    unsigned char policy[40], boot[16], incarnation[32]; };
uint32_t fx_u32(const unsigned char *p);
uint64_t fx_u64(const unsigned char *p);
void fx_p32(unsigned char *p, uint32_t n);
void fx_p64(unsigned char *p, uint64_t n);
int fx_read_exact(int fd, void *p, size_t n);
int fx_write_exact(int fd, const void *p, size_t n);
int fx_prepare(struct fx_sample *s, int helper);
int fx_spawn(struct fx_sample *s, int *in, int *out, int helper);
void fx_report(struct fx_sample *s, const unsigned char request[96], unsigned char report[FX_REPORT]);
void fx_release(struct fx_sample *s);
#endif
