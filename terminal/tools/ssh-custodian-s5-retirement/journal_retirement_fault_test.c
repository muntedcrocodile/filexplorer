/* SPDX-License-Identifier: Apache-2.0
 * Test-link-only actual close/unlink/force faults. Never linked into runtime.
 * Exact fixture native cleanup does not upgrade logical production custody. */
#define _GNU_SOURCE
#include "journal.h"
#include "../ssh-custodian-s4-output/wire.h"
#include <assert.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>
int __real_close(int fd);int __real_unlinkat(int fd,const char *name,int flags);int __real_fsync(int fd);
static struct fxc_journal *actual;
static unsigned mode,fault_after,fault_at,attempts,fired;static int failed_fd=-1;
int __wrap_close(int fd){
 if(actual&&mode==1&&fd==actual->auxiliary){
  attempts++;if(attempts==fault_at){fired=1;failed_fd=fd;if(fault_after)assert(__real_close(fd)==0);errno=EIO;return -1;}
 }
 return __real_close(fd);
}
int __wrap_unlinkat(int fd,const char *name,int flags){
 if(actual&&mode==2&&fd==actual->directory){
  attempts++;if(attempts==fault_at){fired=1;if(fault_after)assert(__real_unlinkat(fd,name,flags)==0);errno=EIO;return -1;}
 }
 return __real_unlinkat(fd,name,flags);
}
int __wrap_fsync(int fd){
 if(actual&&mode==3&&fd==actual->directory){
  attempts++;if(attempts==fault_at){fired=1;if(fault_after)assert(__real_fsync(fd)==0);errno=EIO;return -1;}
 }
 return __real_fsync(fd);
}
static int other_process_lock(const char *path){
 pid_t p=fork();assert(p>=0);if(!p){alarm(5);int fd=open(path,O_RDWR|O_NOFOLLOW);assert(fd>=0);struct flock l={.l_type=F_WRLCK,.l_whence=SEEK_SET};_exit(fcntl(fd,F_SETLK,&l)<0?0:6);}
 int status;assert(waitpid(p,&status,0)==p);return WIFEXITED(status)&&WEXITSTATUS(status)==0;
}
static void testcase(unsigned kind,unsigned after,unsigned nth){
 alarm(10);
 char root[]="/tmp/fx-custodian-retire-fault-XXXXXX";assert(mkdtemp(root));
 struct fxc_journal init,j;fxc_journal_init(&init);assert(fxc_journal_initialize(&init,root));fxc_journal_init(&j);assert(fxc_journal_open(&j,root));
 unsigned char service[32]={1},source[32]={2},body[144]={0};assert(fxc_journal_start_epoch(&j,service,source));
 memcpy(body,service,32);memcpy(body+32,source,32);memset(body+64,3,32);fxc_p64(body+96,1);fxc_p64(body+104,1);fxc_p64(body+112,1);fxc_p64(body+120,1);memset(body+128,'a',16);assert(fxc_journal_reserve_control(&j,body));
 const unsigned char final[]="LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL";
 assert(fxc_journal_control_step(&j,8,1,final,sizeof(final)-1)&&fxc_journal_control_step(&j,5,1,final,sizeof(final)-1)&&fxc_journal_control_step(&j,6,1,final,sizeof(final)-1));
 mode=kind;fault_after=after;fault_at=nth;actual=&j;
 assert(!fxc_journal_retire_control(&j,1,final,sizeof(final)-1));assert(fired&&attempts==fault_at&&j.held);
 assert(j.control_ids[0]==1&&j.control_phase[0]==5&&!j.control_retired.through); /* no physical-only/known checkpoint upgrade */
 assert(!fxc_journal_retire_control(&j,1,final,sizeof(final)-1)&&!fxc_journal_close(&j)&&attempts==fault_at);
 char owner[256];assert(snprintf(owner,sizeof(owner),"%s/owner.lock",root)>0);assert(other_process_lock(owner));
 struct fxc_journal duplicate;fxc_journal_init(&duplicate);assert(!fxc_journal_open(&duplicate,root)&&duplicate.directory==-1);
 // Deliberate TEST-ONLY exact descriptor cleanup. after-close faults prove that
 // isClosed/no-op success must never replace the retained original failure.
 actual=NULL;
 if(failed_fd>=0&&!after)assert(__real_close(failed_fd)==0);
 assert(__real_close(j.lock)==0&&__real_close(j.directory)==0);
 DIR *d=opendir(root);assert(d);struct dirent *e;unsigned removed=0;
 while((e=readdir(d))){if(!strcmp(e->d_name,".")||!strcmp(e->d_name,".."))continue;assert(++removed<=12);assert(__real_unlinkat(dirfd(d),e->d_name,0)==0);}
 assert(closedir(d)==0&&rmdir(root)==0&&j.held);_exit(0);
}
int main(void){
 unsigned cases=0;
 for(unsigned kind=1;kind<=3;kind++)for(unsigned nth=1;nth<=(kind==2?1:2);nth++)for(unsigned after=0;after<2;after++){
  pid_t p=fork();assert(p>=0);if(!p)testcase(kind,after,nth);int status;assert(waitpid(p,&status,0)==p&&WIFEXITED(status)&&WEXITSTATUS(status)==0);cases++;
 }
 printf("PASS%u actual auxclose/unlink/dirforce faults before+aftereffect, same row+owner held/no retry/no-op upgrade; exact fixture children reaped\n",cases);return 0;
}
