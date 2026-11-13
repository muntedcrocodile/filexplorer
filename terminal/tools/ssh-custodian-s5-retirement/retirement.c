/* SPDX-License-Identifier: Apache-2.0
 * Original authored fixed-window retirement metadata. No effect/IO/authority. */
#include "retirement.h"
#include "../ssh-custodian-s4-output/wire.h"
#include <string.h>
static uint32_t checksum(const unsigned char *p,unsigned n){uint32_t v=~0U;for(unsigned i=0;i<n;i++){v^=p[i];for(unsigned k=0;k<8;k++)v=(v>>1)^((0U-(v&1U))&0xedb88320U);}return ~v;}
static int valid(const struct fxr_ledger *a){
 if(a->through>a->issued||a->issued>FXC_LIMIT||a->issued-a->through>FXR_WINDOW||(a->holes&1))return 0;
 unsigned span=(unsigned)(a->issued-a->through);
 return span==64||!(a->holes>>span);
}
int fxr_retired(const struct fxr_ledger *a,uint64_t id){
 if(!valid(a)||!id||id>a->issued)return 0;
 return id<=a->through||((a->holes>>(unsigned)(id-a->through-1))&1);
}
int fxr_issue(struct fxr_ledger *a,uint64_t id){
 if(!valid(a)||a->issued==FXC_LIMIT||id!=a->issued+1||id-a->through>FXR_WINDOW)return 0;
 a->issued=id;return 1;
}
int fxr_propose(const struct fxr_ledger *a,uint64_t id,struct fxr_ledger *p){
 if(!valid(a)||!id||id>a->issued||fxr_retired(a,id))return 0;
 *p=*a;p->holes|=UINT64_C(1)<<(unsigned)(id-a->through-1);
 while(p->holes&1){p->through++;p->holes>>=1;}
 return valid(p);
}
int fxr_encode(unsigned char b[FXR_RECORD],unsigned kind,const unsigned char anchor[32],const unsigned char service[32],const unsigned char source[32],const struct fxr_ledger *a){
 if((kind!=1&&kind!=2)||!valid(a)||!fxc_nonzero(anchor,32)||!fxc_nonzero(service,32)||!fxc_nonzero(source,32))return 0;
 memset(b,0,FXR_RECORD);memcpy(b,"FXC5RET",7);b[7]=(unsigned char)kind;
 memcpy(b+8,anchor,32);memcpy(b+40,service,32);memcpy(b+72,source,32);
 fxc_p64(b+104,a->issued);fxc_p64(b+112,a->through);fxc_p64(b+120,a->holes);
 fxc_p32(b+128,checksum(b,128));return 1;
}
int fxr_decode(const unsigned char b[FXR_RECORD],unsigned kind,const unsigned char anchor[32],const unsigned char service[32],const unsigned char source[32],struct fxr_ledger *facts){
 if((kind!=1&&kind!=2)||!fxc_nonzero(anchor,32)||!fxc_nonzero(service,32)||!fxc_nonzero(source,32)||fxc_u32(b+128)!=checksum(b,128)||fxc_u32(b+132)||memcmp(b,"FXC5RET",7)||b[7]!=kind||memcmp(b+8,anchor,32)||memcmp(b+40,service,32)||memcmp(b+72,source,32))return 0;
 struct fxr_ledger a={fxc_u64(b+104),fxc_u64(b+112),fxc_u64(b+120)};
 if(!valid(&a))return 0;
 *facts=a;return 1;
}
