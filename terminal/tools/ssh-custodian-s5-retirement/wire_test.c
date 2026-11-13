/* SPDX-License-Identifier: Apache-2.0 */
#include "wire.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
int main(void){
 unsigned char p[FXC_HEADER];struct fxc_header h;
 assert(fxc_make_header(p,FXC_INPUT,FXC_ENVELOPE+10,1));
 assert(fxc_header(p,sizeof(p),1,0,&h)&&h.type==FXC_INPUT&&h.length==130&&h.serial==1);
 assert(!fxc_header(p,sizeof(p),0,0,&h));assert(!fxc_header(p,19,1,0,&h));
 assert(!fxc_header(p,sizeof(p),1,1,&h)); /* replay */
 fxc_p32(p+8,0x7fffffff);assert(!fxc_header(p,sizeof(p),1,0,&h));
 fxc_p32(p+8,129);assert(!fxc_header(p,sizeof(p),1,0,&h)); /* no PTY bytes */
 fxc_p32(p+8,FXC_ENVELOPE+9+16385);assert(!fxc_header(p,sizeof(p),1,0,&h));
 assert(!fxc_make_header(p,FXC_SOURCE_QUERY,120,1));
 assert(fxc_make_header(p,FXC_SOURCE_QUERY,128,1));assert(fxc_header(p,20,1,0,&h));assert(!fxc_header(p,20,0,0,&h));
 assert(!fxc_make_header(p,FXC_SOURCE_STATUS,120+99,1));assert(!fxc_make_header(p,FXC_SOURCE_STATUS,120+100+16*28+1,1));
 assert(fxc_make_header(p,FXC_ATTACH,FXC_ENVELOPE+32,1));assert(!fxc_header(p,20,0,0,&h));
 assert(!fxc_make_header(p,FXC_ATTACH,FXC_ENVELOPE+31,1));
 assert(!fxc_make_header(p,FXC_CONTROL_STATUS,120+64+14001,1));assert(!fxc_make_header(p,FXC_HELLO,32,0));
 assert(fxc_make_header(p,FXC_HELLO,32,FXC_LIMIT));assert(!fxc_header(p,sizeof(p),1,FXC_LIMIT,&h));
 assert(fxc_make_header(p,FXC_HELLO,32,1));p[5]=1;assert(!fxc_header(p,sizeof(p),1,0,&h));
 assert(fxc_make_header(p,FXC_OUTPUT_QUERY,FXC_ENVELOPE+12,1));assert(fxc_header(p,20,1,0,&h)&&!fxc_header(p,20,0,0,&h));
 assert(!fxc_make_header(p,FXC_OUTPUT_QUERY,FXC_ENVELOPE+11,1));
 assert(!fxc_make_header(p,FXC_OUTPUT_CONSUME,FXC_ENVELOPE+41,1));
 assert(!fxc_make_header(p,FXC_OUTPUT_RETIRE,FXC_ENVELOPE+63,1));
 assert(fxc_make_header(p,FXC_OUTPUT_RANGE,FXC_ENVELOPE+92+16384,1));assert(fxc_header(p,20,0,0,&h)&&!fxc_header(p,20,1,0,&h));
 assert(!fxc_make_header(p,FXC_OUTPUT_RANGE,FXC_ENVELOPE+92+16385,1));
 assert(!fxc_make_header(p,FXC_OUTPUT_STATE,FXC_ENVELOPE+93,1));
 assert(fxc_make_header(p,FXC_CONTROL_RETIRE,FXC_ENVELOPE+9,1));assert(fxc_header(p,20,1,0,&h)&&!fxc_header(p,20,0,0,&h));
 assert(!fxc_make_header(p,FXC_CONTROL_RETIRE,FXC_ENVELOPE+8,1));assert(!fxc_make_header(p,FXC_CONTROL_RETIRE,FXC_ENVELOPE+14009,1));
 assert(!fxc_make_header(p,FXC_ATTACHMENT_RETIRE,FXC_ENVELOPE+255,1));
 assert(fxc_make_header(p,FXC_RETIRE_QUERY,FXC_ENVELOPE+9,1));assert(!fxc_make_header(p,FXC_RETIRE_QUERY,FXC_ENVELOPE+10,1));
 assert(fxc_make_header(p,FXC_METADATA_RETIRED,FXC_ENVELOPE+36,1));assert(fxc_header(p,20,0,0,&h)&&!fxc_header(p,20,1,0,&h));
 assert(!fxc_make_header(p,FXC_METADATA_RETIRE_STATUS,FXC_ENVELOPE+35,1));
 unsigned char bytes[FXC_ENVELOPE];struct fxc_envelope a={{1},{2},{3},4,5,6},b;
 fxc_envelope_write(bytes,&a);assert(fxc_envelope_read(bytes,sizeof(bytes),&b)&&fxc_equal_identity(&a,&b));
 assert(b.correlation==5&&b.cursor==6);b.cursor=9;assert(fxc_equal_identity(&a,&b));
 b.generation++;assert(!fxc_equal_identity(&a,&b));fxc_p64(bytes+96,FXC_LIMIT+1);assert(!fxc_envelope_read(bytes,sizeof(bytes),&b));
 assert(!fxc_nonzero((const unsigned char[32]){0},32));assert(fxc_nonzero(a.source,32));
 puts("PASS bounded direction/type/header/serial/envelope malformed vectors; no body allocation");return 0;
}
