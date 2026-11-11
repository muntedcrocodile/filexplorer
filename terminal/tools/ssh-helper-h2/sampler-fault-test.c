/* SPDX-License-Identifier: Apache-2.0 — TEST ONLY, never selected by sshd.
 * Explicit syscall-result fault injection, NOT evidence of a real chroot/mount.
 * Links the identical sampler implementation; children remain unchanged ELF.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
static int fault;
static int test_statx(int fd,const char *path,int flags,unsigned mask,struct statx *sx){
 if(fault==1){errno=ENOSYS;return -1;}
 int rc=statx(fd,path,flags,mask,sx);if(!rc&&fault==2)sx->stx_mask&=~STATX_MNT_ID;return rc;
}
static int test_ioctl(int fd,unsigned long op){if(fault==3){errno=EPERM;return -1;}return ioctl(fd,op);}
#define statx(...) test_statx(__VA_ARGS__)
#define ioctl(...) test_ioctl(__VA_ARGS__)
#include "namespace.c"
#undef statx
#undef ioctl
int main(void){
 for(fault=0;fault<=3;fault++){
  struct fx_sample s;int in,out;unsigned char req[96]={0},reply[FX_REPORT];
  if(fx_prepare(&s,0)||fx_spawn(&s,&in,&out,0))return 2;
  fx_p32(req,1);memcpy(req+68,s.policy+4,16);memcpy(req+84,s.policy+20,8);fx_p32(req+92,1);
  fx_report(&s,req,reply);uint64_t mask=fx_u64(reply+8);
  if((fault==0&&(mask!=255||fx_u32(reply+4)!=FX_OK))||(fault!=0&&(mask==255||fx_u32(reply+4)==FX_OK)))return 3;
  if(fault==1&&(mask&48))return 4;
  if(fault==2&&(mask&32))return 5;
  if(fault==3&&(mask&4))return 6;
  close(in);close(out);fx_release(&s);if(waitpid(s.child,NULL,0)!=s.child)return 7;
  printf("fault=%d mask=%llu status=%u\n",fault,(unsigned long long)mask,fx_u32(reply+4));
 }
 return 0;
}
