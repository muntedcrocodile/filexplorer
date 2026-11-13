/* SPDX-License-Identifier: Apache-2.0
 * TEST LINK ONLY: actual nonblocking send refusal for one already captured
 * control-status packet. Never linked into production custodian. */
#define _GNU_SOURCE
#include "wire.h"
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
ssize_t __real_send(int,const void *,size_t,int);
ssize_t __wrap_send(int fd,const void *buffer,size_t size,int flags){
 const unsigned char *b=buffer;const char *root=getenv("FXC_TEST_RETIRE_QUEUE_ROOT");
 if(root&&size>=FXC_HEADER&&!memcmp(b,"FXC2",4)&&fxc_u16(b+6)==FXC_CONTROL_STATUS){
  char marker[256],release[256];size_t n=strlen(root);if(n>220)_exit(94);
  memcpy(marker,root,n);memcpy(marker+n,"/blocked",9);memcpy(release,root,n);memcpy(release+n,"/release",9);
  if(access(release,F_OK)){
   static int captured;
   if(!captured){int actual=open(marker,O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600);if(actual<0||write(actual,"actual-captured-control-status",30)!=30||fsync(actual)||close(actual))_exit(95);captured=1;}
   errno=EAGAIN;return -1; /* Known no datagram; actor keeps SAME packet/ref. */
  }
 }
 return __real_send(fd,buffer,size,flags);
}
