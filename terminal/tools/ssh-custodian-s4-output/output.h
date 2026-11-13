/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_OUTPUT_H
#define FX_CUSTODIAN_OUTPUT_H
#include <stddef.h>
#include <stdint.h>
#define FXO_BYTES (1024U*1024U)
#define FXO_CHUNK 16384U
#define FXO_RECEIPT 64U
/* One actual observation row: QUEUED/SENT/CONSUMED. No result cache eviction.
 * Peer/controller values come from the actor's actual membership, never a wire DTO. */
struct fxo_read {
 unsigned phase,limit,history_count;uint64_t id,start,end,peer,original_generation,generation;
 unsigned char nonce[32],history_nonce[16][32];
};
struct fxc_output {
 unsigned char bytes[FXO_BYTES];size_t head,size;uint64_t base,next,issued,retired;
 struct fxo_read read;unsigned char last_retired[FXO_RECEIPT];
};
void fxo_init(struct fxc_output *o);
size_t fxo_room(const struct fxc_output *o);
int fxo_append(struct fxc_output *o,const unsigned char *bytes,size_t n);
size_t fxo_copy(const struct fxc_output *o,uint64_t start,unsigned limit,unsigned char *bytes);
/* No data/slot mutation when refusing. Nonce is sampled by the actual actor before
 * this pure memory step; it carries no authentication apart from actual membership. */
int fxo_read(struct fxc_output *o,uint64_t start,unsigned limit,uint64_t peer,uint64_t generation,const unsigned char nonce[32]);
int fxo_sent(struct fxc_output *o,uint64_t peer,uint64_t id,const unsigned char nonce[32]);
int fxo_consume(struct fxc_output *o,uint64_t peer,uint64_t generation,uint64_t id,const unsigned char nonce[32],unsigned char receipt[FXO_RECEIPT]);
int fxo_retire(struct fxc_output *o,uint64_t peer,uint64_t generation,const unsigned char receipt[FXO_RECEIPT]);
#endif
