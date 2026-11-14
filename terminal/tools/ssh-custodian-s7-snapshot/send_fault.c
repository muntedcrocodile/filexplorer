/* SPDX-License-Identifier: Apache-2.0
 * TEST LINK ONLY. Real native send happens FIRST, then EIO exactly once. No
 * production fault hook or bypass. Marker permits actual syscall-count proof.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>
ssize_t __real_send(int,const void *,size_t,int);
ssize_t __wrap_send(int fd,const void *bytes,size_t n,int flags){
 static int faulted;
 if(n==11&&!memcmp(bytes,"SNAPSHOT|1|",11)){
  const char *path=getenv("FXC_TEST_NATIVE_SEND_MARKER");
  if(path){int marker=open(path,O_WRONLY|O_CREAT|O_APPEND|O_CLOEXEC,0600);if(marker<0)_exit(117);if(write(marker,"S",1)!=1||close(marker))_exit(118);}
  ssize_t actual=__real_send(fd,bytes,n,flags);
  if(path&&!faulted&&actual==(ssize_t)n){faulted=1;errno=EIO;return -1;}
  return actual;
 }
 return __real_send(fd,bytes,n,flags);
}
