/* SPDX-License-Identifier: Apache-2.0
 * TEST LINK OBJECT ONLY: pause the actual metadata child AFTER its forced record
 * but BEFORE its real acknowledgment send. No switch is linked into custodian.
 */
#define _GNU_SOURCE
#include "wire.h"
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
ssize_t __real_send(int,const void *,size_t,int);
ssize_t __wrap_send(int fd,const void *buffer,size_t size,int flags){
 static int fired;const unsigned char *p=buffer;
 const char *target=getenv("FXC_TEST_ATTACHMENT_TICKET"),*marker=getenv("FXC_TEST_ATTACHMENT_MARKER");
 if(!fired&&target&&marker&&size==21&&!memcmp(p,"FXW2",4)&&fxc_u16(p+6)==101&&p[20]==1&&fxc_u64(p+12)==strtoull(target,NULL,10)){
  fired=1;int actual=open(marker,O_WRONLY|O_CREAT|O_EXCL|O_CLOEXEC|O_NOFOLLOW,0600);if(actual<0)_exit(91);
  char text[96];int n=snprintf(text,sizeof(text),"%ld:%llu",(long)getpid(),(unsigned long long)fxc_u64(p+12));
  if(n<=0||n>=(int)sizeof(text)||write(actual,text,(size_t)n)!=n||fsync(actual)||close(actual))_exit(92);
  if(raise(SIGSTOP))_exit(93);
 }
 return __real_send(fd,buffer,size,flags);
}
