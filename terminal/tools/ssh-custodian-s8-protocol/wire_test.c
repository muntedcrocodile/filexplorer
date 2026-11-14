/* SPDX-License-Identifier: Apache-2.0 */
#include "wire.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
int main(void){
 unsigned char h[20],request[FXC_HELLO_BYTES]={1},reply[FXC_HELLO_REPLY_BYTES],challenge[32]={1},policy[16]={2};struct fxc_header parsed;
 assert(FXC_SELECTION_BYTES==sizeof(FXC_SELECTION)-1&&FXC_CAPABILITIES==255);
 assert(!(FXC_CAPABILITIES&(FXC_RESERVED_ROOT_WITNESS|FXC_RESERVED_SOURCE_REFERENCE_RELEASE)));
 memcpy(request+32,FXC_SELECTION,16);fxc_p64(request+48,FXC_CAPABILITIES);assert(fxc_hello_request_valid(request,sizeof(request)));
 assert(fxc_make_header(h,FXC_HELLO,FXC_HELLO_BYTES,1)&&!memcmp(h,"FXC3",4)&&fxc_u16(h+4)==3&&fxc_header(h,20,1,0,&parsed));
 memcpy(h,"FXC2",4);assert(!fxc_header(h,20,1,0,&parsed));memcpy(h,"FXC3",4);fxc_p16(h+4,2);assert(!fxc_header(h,20,1,0,&parsed));fxc_p16(h+4,3);
 assert(!fxc_header(h,19,1,0,&parsed)&&!fxc_header(h,20,0,0,&parsed)&&!fxc_header(h,20,1,1,&parsed));
 fxc_p32(h+8,0x7fffffff);assert(!fxc_header(h,20,1,0,&parsed));assert(!fxc_make_header(h,FXC_HELLO,32,1));
 assert(!fxc_hello_request_valid(request,55)&&!fxc_hello_request_valid(request,57));request[32]^=1;assert(!fxc_hello_request_valid(request,56));request[32]^=1;
 const uint64_t bad[]={19,51,55,119,247,503,1015,FXC_CAPABILITIES|FXC_RESERVED_ROOT_WITNESS,FXC_CAPABILITIES|FXC_RESERVED_SOURCE_REFERENCE_RELEASE,FXC_CAPABILITIES|((uint64_t)1<<63)};
 for(unsigned i=0;i<sizeof(bad)/sizeof(*bad);i++){fxc_p64(request+48,bad[i]);assert(!fxc_hello_request_valid(request,56));}fxc_p64(request+48,FXC_CAPABILITIES);
 fxc_hello_reply(reply,challenge,policy,1);assert(fxc_hello_reply_valid(reply,80,challenge,policy,1));
 assert(!fxc_hello_reply_valid(reply,79,challenge,policy,1)&&!fxc_hello_reply_valid(reply,81,challenge,policy,1));
 for(unsigned i=0;i<80;i++){reply[i]^=1;assert(!fxc_hello_reply_valid(reply,80,challenge,policy,1));reply[i]^=1;}
 assert(!fxc_hello_reply_valid(reply,80,challenge,policy,0)&&!fxc_hello_reply_valid(reply,80,challenge,policy,2));
 assert(fxc_make_header(h,FXC_HELLO_REPLY,FXC_ENVELOPE+80,1)&&fxc_header(h,20,0,0,&parsed));assert(!fxc_make_header(h,FXC_HELLO_REPLY,FXC_ENVELOPE+64,1));
 assert(FXC_SOURCE_QUERY==9&&FXC_ATTACH==10&&FXC_ATTACH_CONSUME==11&&FXC_ATTACH_QUERY==12); /* S8 allocation, never the old proposed table. */
 assert(!fxc_make_header(h,114,120+32,1)&&!fxc_make_header(h,115,120+32,1)&&!fxc_make_header(h,117,120+32,1));
 assert(!fxc_make_header(h,110,120+104,1));
 unsigned char vector[FXC_HEADER+FXC_ENVELOPE+FXC_HELLO_REPLY_BYTES];struct fxc_envelope envelope={{3},{0},{0},0,0,0};
 assert(fxc_make_header(vector,FXC_HELLO_REPLY,FXC_ENVELOPE+FXC_HELLO_REPLY_BYTES,1));fxc_envelope_write(vector+FXC_HEADER,&envelope);fxc_hello_reply(vector+FXC_HEADER+FXC_ENVELOPE,challenge,policy,1);
 fputs("HELLO_VECTOR=",stdout);for(unsigned i=0;i<sizeof(vector);i++)printf("%02x",vector[i]);putchar('\n');
 puts("PASS FXC3/version3/exact S8 namespace + all reply bytes/legacy/unknown caps; no witness/reference release");return 0;
}
