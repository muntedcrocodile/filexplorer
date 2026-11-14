/* SPDX-License-Identifier: Apache-2.0 */
#include "wire.h"
#include <assert.h>
#include <stdio.h>
int main(void){
 unsigned char p[FXC_HEADER];struct fxc_header h;
 const unsigned types[]={FXC_SOURCE_SNAPSHOT,FXC_SNAPSHOT_ACK,FXC_SNAPSHOT_QUERY};
 const size_t sizes[]={FXC_ENVELOPE,FXC_ENVELOPE+40,FXC_ENVELOPE+8};
 for(unsigned i=0;i<3;i++){
  assert(fxc_make_header(p,types[i],sizes[i],1));assert(fxc_header(p,20,1,0,&h)&&!fxc_header(p,20,0,0,&h));
  assert(!fxc_header(p,19,1,0,&h)&&!fxc_header(p,20,1,1,&h));
  assert(!fxc_make_header(p,types[i],sizes[i]-1,1)&&!fxc_make_header(p,types[i],sizes[i]+1,1));
  fxc_p32(p+8,0x7fffffff);assert(!fxc_header(p,20,1,0,&h));
 }
 const unsigned replies[]={FXC_CURRENT_SNAPSHOT,FXC_HISTORICAL_SNAPSHOT};
 for(unsigned i=0;i<2;i++){
  assert(fxc_make_header(p,replies[i],FXC_ENVELOPE+96,1));assert(fxc_header(p,20,0,0,&h)&&!fxc_header(p,20,1,0,&h));
  assert(fxc_make_header(p,replies[i],FXC_ENVELOPE+96+20000,1)&&fxc_header(p,20,0,0,&h));
  assert(!fxc_make_header(p,replies[i],FXC_ENVELOPE+95,1)&&!fxc_make_header(p,replies[i],FXC_ENVELOPE+96+20001,1));
 }
 assert(!fxc_make_header(p,FXC_PRE_ANCHOR_NATIVE,FXC_ENVELOPE,1));assert(fxc_make_header(p,FXC_PRE_ANCHOR_NATIVE,FXC_ENVELOPE+20000,1));
 assert(fxc_header(p,20,0,0,&h)&&!fxc_header(p,20,1,0,&h));
 assert(!fxc_make_header(p,FXC_SNAPSHOT_ACKNOWLEDGED,FXC_ENVELOPE+23,1));assert(!fxc_make_header(p,FXC_SNAPSHOT_ACKNOWLEDGED,FXC_ENVELOPE+25,1));
 assert(fxc_make_header(p,FXC_SNAPSHOT_ACKNOWLEDGED,FXC_ENVELOPE+24,1)&&fxc_header(p,20,0,0,&h));
 assert(!fxc_header(p,20,0,FXC_LIMIT,&h));fxc_p16(p+6,132);assert(!fxc_header(p,20,0,0,&h));
 puts("PASS S7 exact snapshot direction/type/serial/length/cap before body allocation");return 0;
}
