/* SPDX-License-Identifier: Apache-2.0
 * TEST LINK ONLY; exact original supervisor close before/after native effect.
 * Not linked into the normal supervisor or unchanged S5 keeper/bridge. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>
int __real_close(int fd);
static pid_t parent;
static unsigned calls,fired,attempts;static int target_fd=-1;
__attribute__((constructor)) static void original_process(void){parent=getpid();}
static void marker(void){
 const char *path=getenv("FXS6_TEST_CLOSE_MARKER");if(!path)_exit(96);
 int fd=open(path,O_WRONLY|O_CREAT|O_TRUNC|O_NOFOLLOW|O_CLOEXEC,0600);if(fd<0)_exit(96);
 char text[96];int n=snprintf(text,sizeof(text),"%ld:%d:%u",(long)parent,target_fd,attempts);
 if(n<=0||n>=(int)sizeof(text)||write(fd,text,(size_t)n)!=n||fsync(fd)||__real_close(fd))_exit(97);
}
int __wrap_close(int fd){
 if(getpid()!=parent)return __real_close(fd);
 if(fired&&fd==target_fd){attempts++;marker();}
 unsigned selected=(unsigned)strtoul(getenv("FXS6_TEST_CLOSE_INDEX")?getenv("FXS6_TEST_CLOSE_INDEX"):"0",NULL,10);
 if(!fired&&++calls==selected){
  fired=attempts=1;target_fd=fd;marker();
  const char *after=getenv("FXS6_TEST_CLOSE_AFTER");if(after&&!strcmp(after,"1")&&__real_close(fd))_exit(98);
  errno=EIO;return -1;
 }
 return __real_close(fd);
}
