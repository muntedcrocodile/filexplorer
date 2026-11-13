/* SPDX-License-Identifier: Apache-2.0
 * TEST BINARY ONLY. Actual before/after accepted peer close fault, no runtime switch
 * exists in the normal custodian binary. No raw-close bypass exposed to production.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <unistd.h>
int __real_close(int fd);
int __wrap_close(int fd){
 static int attempted;const char *stage=getenv("FXC_TEST_PEER_CLOSE"),*marker=getenv("FXC_TEST_CLOSE_MARKER");
 struct ucred peer;socklen_t size=sizeof(peer);int type=0;socklen_t t=sizeof(type);
 if(!attempted&&stage&&marker&&!getsockopt(fd,SOL_SOCKET,SO_TYPE,&type,&t)&&type==SOCK_SEQPACKET&&
    !getsockopt(fd,SOL_SOCKET,SO_PEERCRED,&peer,&size)&&size==sizeof(peer)&&peer.pid>0&&peer.pid!=getpid()){
  attempted=1;
  if(!strcmp(stage,"after")&&__real_close(fd))_exit(85);
  int record=open(marker,O_WRONLY|O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC,0600);if(record<0)_exit(83);
  char text[64];int n=snprintf(text,sizeof(text),"%d:%s",fd,stage);if(n<=0||write(record,text,(size_t)n)!=n||__real_close(record))_exit(84);
  errno=EIO;return -1;
 }
 return __real_close(fd);
}
