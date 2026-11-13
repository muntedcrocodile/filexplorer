/* SPDX-License-Identifier: Apache-2.0
 * Bounded raw PTY-read byte retention. Not characters, all kernel output, display,
 * safety, journal durability, native result or transport membership authority.
 */
#include "output.h"
#include "wire.h"
#include <limits.h>
#include <string.h>
void fxo_init(struct fxc_output *o){memset(o,0,sizeof(*o));o->base=o->next=1;}
size_t fxo_room(const struct fxc_output *o){
 uint64_t left=(uint64_t)INT64_MAX-o->next;size_t bytes=FXO_BYTES-o->size;
 return left<bytes?(size_t)left:bytes;
}
int fxo_append(struct fxc_output *o,const unsigned char *bytes,size_t n){
 if(!n||n>fxo_room(o))return 0;
 size_t at=(o->head+o->size)%FXO_BYTES,first=FXO_BYTES-at;if(first>n)first=n;
 memcpy(o->bytes+at,bytes,first);if(n>first)memcpy(o->bytes,bytes+first,n-first);
 o->size+=n;o->next+=n;return 1;
}
size_t fxo_copy(const struct fxc_output *o,uint64_t start,unsigned limit,unsigned char *bytes){
 if(!limit||limit>FXO_CHUNK||start<o->base||start>=o->next)return 0;
 size_t n=(size_t)(o->next-start);if(n>limit)n=limit;
 size_t at=(o->head+(size_t)(start-o->base))%FXO_BYTES,first=FXO_BYTES-at;if(first>n)first=n;
 memcpy(bytes,o->bytes+at,first);if(n>first)memcpy(bytes+first,o->bytes,n-first);return n;
}
int fxo_read(struct fxc_output *o,uint64_t start,unsigned limit,uint64_t peer,uint64_t generation,const unsigned char nonce[32]){
 if(!peer||!generation||!limit||limit>FXO_CHUNK||start!=o->base||start>=o->next||!fxc_nonzero(nonce,32))return 0;
 struct fxo_read *r=&o->read;
 if(r->phase){
  if(r->start!=start||r->limit!=limit)return 0;
  if(r->peer==peer&&r->generation==generation)return 1; /* SAME row, never reconsume. */
  if(generation<=r->generation||r->history_count==16||!memcmp(nonce,r->nonce,32))return 0;
  for(unsigned i=0;i<r->history_count;i++)if(!memcmp(nonce,r->history_nonce[i],32))return 0;
  memcpy(r->history_nonce[r->history_count++],r->nonce,32);
  r->peer=peer;r->generation=generation;memcpy(r->nonce,nonce,32);
  if(r->phase!=3)r->phase=1; /* Explicit new-controller delivery, not old delivery certainty. */
  return 1;
 }
 if(o->issued==FXC_LIMIT||o->retired!=o->issued)return 0;
 r->phase=1;r->limit=limit;r->id=++o->issued;r->start=start;
 r->end=o->next-start>limit?start+limit:o->next;r->peer=peer;r->original_generation=r->generation=generation;
 memcpy(r->nonce,nonce,32);return 1;
}
int fxo_sent(struct fxc_output *o,uint64_t peer,uint64_t id,const unsigned char nonce[32]){
 struct fxo_read *r=&o->read;
 if(!r->phase||r->peer!=peer||r->id!=id||memcmp(r->nonce,nonce,32))return 0;
 if(r->phase==1)r->phase=2;
 return 1;
}
static void outcome(const struct fxo_read *r,unsigned char bytes[FXO_RECEIPT]){
 fxc_p64(bytes,r->id);memcpy(bytes+8,r->nonce,32);fxc_p64(bytes+40,r->start);fxc_p64(bytes+48,r->end);fxc_p64(bytes+56,r->generation);
}
int fxo_consume(struct fxc_output *o,uint64_t peer,uint64_t generation,uint64_t id,const unsigned char nonce[32],unsigned char receipt[FXO_RECEIPT]){
 struct fxo_read *r=&o->read;
 if(r->phase<2||r->peer!=peer||r->generation!=generation||r->id!=id||memcmp(r->nonce,nonce,32))return 0;
 if(r->phase==3){outcome(r,receipt);return 1;}
 if(o->base!=r->start||r->end<=r->start||r->end>o->next)return 0;
 size_t n=(size_t)(r->end-r->start),first=FXO_BYTES-o->head;if(first>n)first=n;
 memset(o->bytes+o->head,0,first);if(n>first)memset(o->bytes,0,n-first);
 o->head=(o->head+n)%FXO_BYTES;o->size-=n;o->base=r->end;r->phase=3;
 outcome(r,receipt);return 1;
}
int fxo_retire(struct fxc_output *o,uint64_t peer,uint64_t generation,const unsigned char receipt[FXO_RECEIPT]){
 struct fxo_read *r=&o->read;unsigned char expected[FXO_RECEIPT];
 if(!r->phase)return o->retired&&memcmp(o->last_retired,receipt,FXO_RECEIPT)==0;
 if(r->phase!=3||generation<r->generation||(generation==r->generation&&r->peer!=peer)||r->id!=o->retired+1)return 0;
 outcome(r,expected);if(memcmp(receipt,expected,FXO_RECEIPT))return 0;
 memcpy(o->last_retired,expected,FXO_RECEIPT);o->retired=r->id;memset(r,0,sizeof(*r));return 1;
}
