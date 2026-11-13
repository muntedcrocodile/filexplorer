/* SPDX-License-Identifier: Apache-2.0
 * Explicit independently owned service supervisor. No automatic initialization,
 * source replacement, process adoption, remote install, or mapped admission.
 * Standalone single-thread C before fork; manual administrative argv only.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
struct actual_fd {int value;unsigned attempted,unknown;};
struct actual_opening {
 struct actual_fd program,exec_read,exec_write,null_device;
 pid_t child;unsigned fork_started,child_reaped,local_unknown;
};
static struct actual_opening actual={.program={-1,0,0},.exec_read={-1,0,0},.exec_write={-1,0,0},.null_device={-1,0,0},.child=-1};
static volatile sig_atomic_t stop_requested;
static void stop_signal(int signal_number){(void)signal_number;stop_requested=1;}
static uint64_t now_ms(void){struct timespec n;if(clock_gettime(CLOCK_MONOTONIC,&n))return 0;return (uint64_t)n.tv_sec*1000+(unsigned)n.tv_nsec/1000000;}
static void fact(const char *state,long value){
 char b[128];int n=snprintf(b,sizeof(b),"FXS6|%s|%ld\n",state,value);
 if(n>0&&n<(int)sizeof(b)){ssize_t sent=write(STDOUT_FILENO,b,(size_t)n);(void)sent;}
 /* Bounded lifecycle facts, never current source/native/graph authority. A failed
  * output cannot release/kill/recreate an actual child or replay a status write. */
}
static int close_once(struct actual_fd *fd){
 if(fd->value<0)return !fd->unknown;
 if(fd->attempted){fd->unknown=actual.local_unknown=1;return 0;}
 fd->attempted=1;
 if(close(fd->value)){fd->unknown=actual.local_unknown=1;return 0;}
 fd->value=-1;return 1;
}
static void close_exec_observation(void){if(!close_once(&actual.exec_read))fact("LOCAL_REFERENCE_HELD",(long)actual.child);}
static void child_error(int fd,unsigned stage){
 unsigned char b[8]={'F','X','S','6',(unsigned char)stage,0,0,0};
 ssize_t n=write(fd,b,sizeof(b));(void)n;_exit(125);
}
static int close_child_extras(int program,int error_write,rlim_t limit){
 int keep[2]={program,error_write};if(keep[1]<keep[0]){int swap=keep[0];keep[0]=keep[1];keep[1]=swap;}
 unsigned first=3;
 for(unsigned i=0;i<3;i++){
  unsigned last=i==2?UINT_MAX:(unsigned)keep[i]-1;
  if(i==2||first<(unsigned)keep[i]){
#ifdef SYS_close_range
   if(syscall(SYS_close_range,first,last,0)<0)
#endif
    for(rlim_t fd=first;fd<=last&&fd<limit&&fd<INT_MAX;fd++){
     /* Child-only inherited descriptors: no parent POSIX lock can be released by
      * this different process. No source/native actor has been executed yet. */
     if(close((int)fd)&&errno!=EBADF)return 0;
    }
  }
  if(i<2)first=(unsigned)keep[i]+1;
 }
 return 1;
}
int main(int argc,char **argv){
 if(argc!=9)return 64;
 /* Freeze bounded manual argv BEFORE pipe/fork, never SSH input/profile/env. */
 char frozen[8][4097];char *child_argv[9];
 for(unsigned i=0;i<8;i++){size_t n=strnlen(argv[i+1],4097);if(!n||n>4096)return 64;memcpy(frozen[i],argv[i+1],n+1);child_argv[i]=frozen[i];}
 child_argv[8]=NULL;if(frozen[0][0]!='/')return 64;
 signal(SIGPIPE,SIG_IGN);struct sigaction action;memset(&action,0,sizeof(action));action.sa_handler=stop_signal;sigemptyset(&action.sa_mask);
 if(sigaction(SIGTERM,&action,NULL)||sigaction(SIGHUP,&action,NULL))return 65;
 actual.program.value=open(frozen[0],O_PATH|O_NOFOLLOW|O_CLOEXEC);
 struct stat program;
 if(actual.program.value<3||fstat(actual.program.value,&program)||!S_ISREG(program.st_mode)||(program.st_uid!=0&&program.st_uid!=geteuid())||(program.st_mode&022)||!(program.st_mode&0111)){fact("PROGRAM_HELD",0);return 66;}
 actual.null_device.value=open("/dev/null",O_RDWR|O_CLOEXEC|O_NOFOLLOW);struct stat null_stat;
 if(actual.null_device.value<3||fstat(actual.null_device.value,&null_stat)||!S_ISCHR(null_stat.st_mode)||major(null_stat.st_rdev)!=1||minor(null_stat.st_rdev)!=3){fact("OPENING_HELD",0);return 66;}
 int endpoints[2];if(pipe2(endpoints,O_NONBLOCK|O_CLOEXEC)){fact("OPENING_HELD",0);return 66;}
 actual.exec_read.value=endpoints[0];actual.exec_write.value=endpoints[1];
 if(actual.exec_read.value<3||actual.exec_write.value<3){fact("OPENING_HELD",0);return 66;}
 struct rlimit limit;if(getrlimit(RLIMIT_NOFILE,&limit)){fact("OPENING_HELD",0);return 66;}
 actual.fork_started=1;actual.child=fork();
 if(actual.child<0){fact("FORK_REFUSED",0);return 67;}
 if(!actual.child){
  /* Actual kernel child, still owned by the pre-fork opening. No shell wrapper,
   * double fork, daemon PID adoption, or caller environment inheritance. */
  if(setsid()<0)child_error(actual.exec_write.value,1);
  for(int fd=0;fd<3;fd++)if(dup2(actual.null_device.value,fd)!=fd)child_error(actual.exec_write.value,2);
  if(!close_child_extras(actual.program.value,actual.exec_write.value,limit.rlim_cur))child_error(actual.exec_write.value,4);
  char *environment[]={"PATH=/usr/bin:/bin","LC_ALL=C.UTF-8",NULL};
#ifdef SYS_execveat
  (void)syscall(SYS_execveat,actual.program.value,"",child_argv,environment,AT_EMPTY_PATH);
#endif
  child_error(actual.exec_write.value,3);
 }
 /* Actual returned child PID captured BEFORE any close, getter or result delivery. */
 (void)close_once(&actual.exec_write);(void)close_once(&actual.program);(void)close_once(&actual.null_device);
 fact("CHILD_CAPTURED",(long)actual.child);if(actual.local_unknown)fact("LOCAL_REFERENCE_HELD",(long)actual.child);
 uint64_t start=now_ms();int exec_active=1,exec_observed=0,timeout_reported=0,stop_reported=0,wait_unknown=0;
 unsigned char exec_error[8];size_t exec_bytes=0;
 for(;;){
  if(stop_requested&&!stop_reported){stop_reported=1;fact("STOP_HELD",(long)actual.child);} /* Never signal source/descendants. */
  if(exec_active){
   struct pollfd p={actual.exec_read.value,POLLIN,0};int ready=poll(&p,1,20);
   if(ready>0&&(p.revents&(POLLIN|POLLHUP|POLLERR))){
    ssize_t n=read(actual.exec_read.value,exec_error+exec_bytes,sizeof(exec_error)-exec_bytes);
    if(n>0){exec_bytes+=(size_t)n;if(exec_bytes==sizeof(exec_error)){exec_observed=1;fact(!memcmp(exec_error,"FXS6",4)&&exec_error[4]>=1&&exec_error[4]<=4&&!exec_error[5]&&!exec_error[6]&&!exec_error[7]?"EXEC_FAILED_HELD":"EXEC_UNKNOWN",(long)actual.child);exec_active=0;close_exec_observation();}}
    else if(n==0){exec_observed=1;fact(exec_bytes?"EXEC_PARTIAL_HELD":"EXEC_PIPE_EOF",(long)actual.child);exec_active=0;close_exec_observation();}
    else if(errno!=EINTR&&errno!=EAGAIN){exec_active=0;actual.local_unknown=1;fact("EXEC_UNKNOWN",(long)actual.child);close_exec_observation();}
   }else if(ready<0&&errno!=EINTR){exec_active=0;actual.local_unknown=1;fact("EXEC_UNKNOWN",(long)actual.child);}
  }else{struct pollfd none={-1,0,0};(void)poll(&none,0,20);}
  if(!exec_observed&&!timeout_reported&&now_ms()-start>=3000){timeout_reported=1;fact("EXEC_PENDING_UNKNOWN",(long)actual.child);}
  if(!wait_unknown){int status;pid_t reaped=waitpid(actual.child,&status,WNOHANG);
   if(reaped==actual.child){actual.child_reaped=1;if(exec_active){exec_active=0;close_exec_observation();}fact("CHILD_EXIT_SOURCE_UNKNOWN",(long)actual.child);return 70;}
   if(reaped<0&&errno!=EINTR){wait_unknown=1;fact("CHILD_WAIT_HELD",(long)actual.child);}
  }
 }
}
