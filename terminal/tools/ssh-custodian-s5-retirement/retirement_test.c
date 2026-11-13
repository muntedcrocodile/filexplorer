/* SPDX-License-Identifier: Apache-2.0 */
#include "retirement.h"
#include "../ssh-custodian-s4-output/wire.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
int main(void){
 struct fxr_ledger a={0},proposed;
 for(uint64_t id=1;id<=64;id++)assert(fxr_issue(&a,id));
 assert(!fxr_issue(&a,65));
 for(uint64_t id=64;id>=2;id--){assert(fxr_propose(&a,id,&proposed));a=proposed;assert(!a.through&&fxr_retired(&a,id)&&!fxr_retired(&a,1));}
 assert(a.holes==UINT64_MAX-1&&!fxr_issue(&a,65));
 unsigned char bytes[FXR_RECORD],anchor[32]={1},service[32]={2},source[32]={3};
 assert(fxr_encode(bytes,1,anchor,service,source,&a));struct fxr_ledger facts={0};
 assert(fxr_decode(bytes,1,anchor,service,source,&facts)&&facts.issued==64&&facts.through==0&&facts.holes==a.holes);
 assert(!fxr_decode(bytes,2,anchor,service,source,&facts));bytes[60]^=1;assert(!fxr_decode(bytes,1,anchor,service,source,&facts));bytes[60]^=1;
 bytes[135]=1;assert(!fxr_decode(bytes,1,anchor,service,source,&facts));bytes[135]=0;
 assert(fxr_propose(&a,1,&proposed));a=proposed;assert(a.through==64&&!a.holes&&fxr_issue(&a,65));
 for(uint64_t id=65;id<=10000;id++){
  if(id>65)assert(fxr_issue(&a,id));
  assert(fxr_propose(&a,id,&proposed));a=proposed;
 }
 assert(a.through==10000&&!a.holes&&!fxr_propose(&a,10000,&proposed));
 a.issued=a.through=FXC_LIMIT;assert(!fxr_issue(&a,FXC_LIMIT+1));
 puts("PASS fixed64 hole-aware durable-metadata candidate/codec, unresolvedfirst holds capacity,10000cycles,corruption/correlation/exhaustion; facts never issuer authority");return 0;
}
