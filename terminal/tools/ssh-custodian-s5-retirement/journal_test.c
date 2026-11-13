/* SPDX-License-Identifier: Apache-2.0 */
#define _GNU_SOURCE
#include "journal.h"
#include "../ssh-custodian-s4-output/wire.h"
#include <assert.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
static int child_lock(const char *path){
 pid_t child=fork();assert(child>=0);
 if(!child){int fd=open(path,O_RDWR|O_NOFOLLOW);if(fd<0)_exit(4);struct flock lock={.l_type=F_WRLCK,.l_whence=SEEK_SET};_exit(fcntl(fd,F_SETLK,&lock)<0?0:5);}
 int status;assert(waitpid(child,&status,0)==child);return WIFEXITED(status)&&WEXITSTATUS(status)==0;
}
int main(void){
 char path[]="/tmp/fx-custodian-journal-XXXXXX";assert(mkdtemp(path));
 struct fxc_journal init;fxc_journal_init(&init);assert(fxc_journal_initialize(&init,path));
 struct fxc_journal j;fxc_journal_init(&j);assert(fxc_journal_open(&j,path)&&j.phase==0);
 char lock[256];assert(snprintf(lock,sizeof(lock),"%s/owner.lock",path)>0);assert(child_lock(lock));
 struct fxc_journal duplicate;fxc_journal_init(&duplicate);assert(!fxc_journal_open(&duplicate,path));assert(duplicate.directory==-1&&duplicate.lock==-1);assert(child_lock(lock));
 unsigned char service[32]={1},source[32]={2};assert(fxc_journal_start_epoch(&j,service,source));assert(j.phase==1&&j.input_high==FXC_LIMIT);
 assert(!fxc_journal_start_epoch(&j,service,source));assert(fxc_journal_close(&j));
 struct fxc_journal reopened;fxc_journal_init(&reopened);assert(fxc_journal_open(&reopened,path));assert(reopened.phase==1&&reopened.input_high==FXC_LIMIT);
 assert(!fxc_journal_start_epoch(&reopened,service,source)); /* inherited start => historical/unknown, never fresh replay */
 assert(fxc_journal_close(&reopened));
 const char *names[]={"owner.lock","state","anchor"};
 for(unsigned i=0;i<3;i++){char file[256];assert(snprintf(file,sizeof(file),"%s/%s",path,names[i])>0);assert(unlink(file)==0);}assert(rmdir(path)==0);
 puts("PASS actual privateFS initialization/epoch/reopen, duplicate beforeFD preserves child-tested lock; no START replay");return 0;
}
