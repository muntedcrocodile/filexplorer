/* SPDX-License-Identifier: Apache-2.0 */
#include "output.h"
#include "wire.h"
#include <assert.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
static struct fxc_output output;
int main(void){
 unsigned char payload[FXO_CHUNK],copy[FXO_CHUNK],nonce[32],other[32],receipt[FXO_RECEIPT],bad[FXO_RECEIPT];
 for(unsigned i=0;i<sizeof(payload);i++)payload[i]=(unsigned char)i;
 memset(nonce,1,32);memset(other,2,32);fxo_init(&output);
 assert(output.base==1&&output.next==1&&fxo_room(&output)==FXO_BYTES);
 for(unsigned i=0;i<FXO_BYTES/FXO_CHUNK;i++)assert(fxo_append(&output,payload,sizeof(payload)));
 assert(!fxo_room(&output)&&!fxo_append(&output,payload,1)&&output.next==FXO_BYTES+1);
 assert(fxo_copy(&output,1,FXO_CHUNK,copy)==FXO_CHUNK&&!memcmp(copy,payload,FXO_CHUNK));
 assert(!fxo_read(&output,0,10,1,1,nonce)&&!fxo_read(&output,2,10,1,1,nonce));
 assert(fxo_read(&output,1,FXO_CHUNK,1,1,nonce));uint64_t id=output.read.id;
 assert(!fxo_consume(&output,1,1,id,nonce,receipt)); /* Actual wire-send acknowledgement missing. */
 assert(fxo_sent(&output,1,id,nonce));assert(!fxo_consume(&output,2,1,id,nonce,receipt));
 assert(!fxo_read(&output,1,FXO_CHUNK,2,1,other));
 assert(!fxo_read(&output,1,FXO_CHUNK,2,2,nonce)); /* No old receipt nonce reused. */
 assert(fxo_read(&output,1,FXO_CHUNK,2,2,other));assert(output.read.original_generation==1&&output.read.history_count==1);
 assert(!fxo_read(&output,1,FXO_CHUNK,3,3,nonce)); /* Historical nonce also refuses. */
 assert(!fxo_consume(&output,1,1,id,nonce,receipt)&&!fxo_consume(&output,2,2,id,other,receipt));
 assert(fxo_sent(&output,2,id,other)&&fxo_consume(&output,2,2,id,other,receipt));
 assert(output.base==FXO_CHUNK+1&&fxo_room(&output)==FXO_CHUNK);
 assert(fxo_consume(&output,2,2,id,other,bad)&&!memcmp(bad,receipt,sizeof(bad))); /* SAME known consume, no second advance. */
 assert(!fxo_read(&output,output.base,10,2,2,other)); /* Non-evicting consumed row until explicit exact ACK. */
 memcpy(bad,receipt,sizeof(bad));bad[17]^=1;assert(!fxo_retire(&output,2,2,bad));
 assert(fxo_retire(&output,3,3,receipt)); /* Actual actor separately proves current-controller membership. */
 assert(fxo_retire(&output,3,3,receipt)&&output.retired==id&&!output.read.phase);
 assert(fxo_append(&output,payload,sizeof(payload))); /* Wrap after positive prefix retirement only. */
 assert(fxo_copy(&output,output.next-FXO_CHUNK,FXO_CHUNK,copy)==FXO_CHUNK&&!memcmp(copy,payload,FXO_CHUNK));
 fxo_init(&output);
 for(unsigned i=0;i<1000;i++){
  assert(fxo_append(&output,payload,sizeof(payload))&&fxo_read(&output,output.base,FXO_CHUNK,5,1,nonce));
  assert(fxo_sent(&output,5,output.read.id,nonce));assert(fxo_consume(&output,5,1,output.read.id,nonce,receipt));
  assert(fxo_retire(&output,5,1,receipt));assert(output.size==0&&output.retired==i+1);
 }
 output.base=output.next=(uint64_t)INT64_MAX-2;
 assert(fxo_room(&output)==2&&!fxo_append(&output,payload,3));assert(fxo_append(&output,payload,2)&&!fxo_room(&output));
 assert(!fxo_append(&output,payload,1));
 puts("PASS raw-byte ring exact/wrap/full-no-overwrite, actual sent receipt before consume, original/current generation, consumed-no-evict/retire,1000cycles and signedLong overflow");return 0;
}
