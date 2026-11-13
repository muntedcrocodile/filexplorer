/* SPDX-License-Identifier: Apache-2.0 */
#define _GNU_SOURCE
#include "writer.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
static void bounded(struct fxc_writer *w,uint64_t id,unsigned expected){
 for(unsigned i=0;i<1000&&fxc_writer_result(w,id)==0;i++){fxc_writer_pump(w);usleep(1000);}
 assert(fxc_writer_result(w,id)==expected);
}
int main(void){
 char root[]="/tmp/fx-writer-XXXXXX";assert(mkdtemp(root));
 pid_t init=fork();assert(init>=0);if(!init){struct fxc_journal j;fxc_journal_init(&j);_exit(fxc_journal_initialize(&j,root)?0:2);}
 int status;assert(waitpid(init,&status,0)==init&&WIFEXITED(status)&&WEXITSTATUS(status)==0);
 struct fxc_journal j;fxc_journal_init(&j);assert(fxc_journal_open(&j,root));
 struct fxc_writer w;fxc_writer_init(&w);assert(fxc_writer_open(&w,&j));
 unsigned char service[32],source[32];memset(service,1,32);memset(source,2,32);
 uint64_t epoch=fxc_writer_epoch(&w,service,source);assert(epoch==1);bounded(&w,epoch,1);assert(fxc_writer_consume(&w,epoch));
 struct fxc_envelope e;memset(&e,0,sizeof(e));memcpy(e.service,service,32);memcpy(e.source,source,32);memset(e.attachment,3,32);e.generation=1;e.correlation=1;
 assert(kill(w.child,SIGSTOP)==0);assert(waitpid(w.child,&status,WUNTRACED)==w.child&&WIFSTOPPED(status));
 uint64_t ids[FXW_CAP];for(unsigned i=0;i<FXW_CAP;i++){e.correlation=i+1;ids[i]=fxc_writer_control(&w,&e,i+1,"0123456789abcdef");assert(ids[i]==i+2);}
 assert(!fxc_writer_control(&w,&e,33,"0123456789abcdef"));
 fxc_writer_pump(&w);assert(fxc_writer_result(&w,ids[0])==0);assert(!fxc_writer_consume(&w,ids[0]));
 assert(kill(w.child,SIGCONT)==0);for(unsigned i=0;i<FXW_CAP;i++)bounded(&w,ids[i],1);
 // Known final knowledge survives later writer loss; unknown rows never evict.
 assert(kill(w.child,SIGTERM)==0);assert(waitpid(w.child,&status,0)==w.child);w.child_exited=1;w.held=1;
 for(unsigned i=0;i<FXW_CAP;i++){assert(fxc_writer_result(&w,ids[i])==1);assert(fxc_writer_consume(&w,ids[i]));}
 assert(!fxc_writer_epoch(&w,service,source));assert(close(w.fd)==0);assert(fxc_journal_close(&j));
 for(unsigned i=1;i<=FXW_CAP;i++){char p[256];snprintf(p,sizeof(p),"%s/control-%09u",root,i);struct stat s;assert(!stat(p,&s)&&s.st_size==256);assert(!unlink(p));}
 const char *names[]={"owner.lock","anchor","state"};for(unsigned i=0;i<3;i++){char p[256];snprintf(p,sizeof(p),"%s/%s",root,names[i]);assert(!unlink(p));}assert(!rmdir(root));
 puts("PASS1 actual independent metadata child/epoch/control/32cap/stop-resume/known-final-after-loss; exact child reaped/private root removed");return 0;
}
