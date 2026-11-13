/* SPDX-License-Identifier: Apache-2.0
 * Link-time test-only wrapper: controlled before/AFTER actual close failures.
 * Fixture native cleanup never upgrades the production logical held owner.
 */
#define _GNU_SOURCE
#include "journal.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
static int target=-1,fault,attempts;
int __real_close(int fd);
int __wrap_close(int fd){
 if(fd==target){attempts++;if(fault==1){errno=EIO;return -1;}if(fault==2){assert(__real_close(fd)==0);errno=EIO;return -1;}}
 return __real_close(fd);
}
static int child_lock(const char *path){
 pid_t p=fork();assert(p>=0);if(!p){int fd=open(path,O_RDWR|O_NOFOLLOW);if(fd<0)_exit(3);struct flock lock={.l_type=F_WRLCK,.l_whence=SEEK_SET};_exit(fcntl(fd,F_SETLK,&lock)<0?0:4);}
 int status;assert(waitpid(p,&status,0)==p);return WIFEXITED(status)&&WEXITSTATUS(status)==0;
}
static void testcase(int after,int primary){
 char root[]="/tmp/fx-custodian-close-XXXXXX";assert(mkdtemp(root));
 struct fxc_journal init;fxc_journal_init(&init);assert(fxc_journal_initialize(&init,root));
 struct fxc_journal actual;fxc_journal_init(&actual);assert(fxc_journal_open(&actual,root));
 char owner[256];snprintf(owner,sizeof(owner),"%s/owner.lock",root);
 if(primary==2)target=actual.directory;
 else if(primary==1)target=actual.lock;
 else{actual.auxiliary=openat(actual.directory,"state",O_RDONLY|O_NOFOLLOW);assert(actual.auxiliary>=0);target=actual.auxiliary;}
 fault=after?2:1;assert(!fxc_journal_close(&actual));assert(actual.held&&attempts==1);
 assert(!fxc_journal_close(&actual)&&attempts==1); /* never retry/no-op upgrade */
 if(primary!=1||!after)assert(child_lock(owner)); /* aux unknown retains actual owner; before-close retains native lock */
 struct fxc_journal duplicate;fxc_journal_init(&duplicate);assert(!fxc_journal_open(&duplicate,root));assert(duplicate.directory==-1);
 // Exact captured fixture descriptors only, with injected close stage known to THIS test.
 if(!after)assert(__real_close(target)==0);
 if(actual.lock>=0&&actual.lock!=target)assert(__real_close(actual.lock)==0);
 if(actual.directory>=0&&actual.directory!=target)assert(__real_close(actual.directory)==0);
 const char *names[]={"owner.lock","state","anchor"};for(unsigned i=0;i<3;i++){char p[256];snprintf(p,sizeof(p),"%s/%s",root,names[i]);assert(unlink(p)==0);}assert(rmdir(root)==0);
 assert(actual.held);_exit(0); // no reset/released receipt; logical state remains held until process exit
}
int main(void){
 for(int primary=0;primary<3;primary++)for(int after=0;after<2;after++){
  pid_t p=fork();assert(p>=0);if(!p)testcase(after,primary);int status;assert(waitpid(p,&status,0)==p);assert(WIFEXITED(status)&&WEXITSTATUS(status)==0);
 }
 puts("PASS6 controlled actual aux/directory/primary close faults before/after native close; sticky once-only owner custody");return 0;
}
