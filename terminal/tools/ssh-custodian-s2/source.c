/* SPDX-License-Identifier: Apache-2.0
 * PTY/credential primitives adapted from authored H1 helper.c, original unchanged.
 * No daemon/bridge/storage FDs reach a shell child; no navigation bytes are generated.
 */
#define _GNU_SOURCE
#include "source.h"
#include "wire.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
void fxc_source_init(struct fxc_source *s){memset(s,0,sizeof(*s));s->master=s->control=s->exec_error=-1;s->child=-1;for(unsigned i=0;i<8;i++)s->owned[i]=-1;for(unsigned i=0;i<32;i++)s->failed_fd[i]=-1;}
static int close_once(struct fxc_source *s,int *field){
 int actual=*field;if(actual<0)return 1;*field=-1;
 if(close(actual)==0)return 1;
 s->close_unknown=1;if(s->failed_count<32)s->failed_fd[s->failed_count++]=actual;return 0; /* Held facts, NEVER retry/reuse that integer. */
}
static int path(const char *s){return s&&s[0]=='/'&&strnlen(s,4097)<=4096;}
static int own_high(struct fxc_source *s,unsigned index,int fd){
 s->owned[index]=fd;
 if(fd<0)return 0;
 if(fd>=5)return 1;
 int duplicate=fcntl(fd,F_DUPFD_CLOEXEC,5);
 if(duplicate<0)return 0;
 s->owned[index+1]=duplicate; /* capture before closing the original */
 if(!close_once(s,&s->owned[index]))return 0;
 s->owned[index]=duplicate;s->owned[index+1]=-1;return 1;
}
int fxc_source_start(struct fxc_source *s,const struct fxc_policy *p,const unsigned short size[4]){
 if(s->started||!path(p->shell)||!path(p->cwd)||!path(p->home)||!path(p->terminfo)||
    strchr(p->terminfo,':')||strchr(p->terminfo,'\n')||strchr(p->terminfo,'\t')||!size[0]||!size[1])return 0;
 s->started=1; /* actual allocation producer entered; failure never becomes untouched */
 char home[4102],zdot[4105],ti[4106],slave_name[128];
 if(snprintf(home,sizeof(home),"HOME=%s",p->home)>=(int)sizeof(home)||
    snprintf(zdot,sizeof(zdot),"ZDOTDIR=%s",p->home)>=(int)sizeof(zdot)||
    snprintf(ti,sizeof(ti),"TERMINFO=%s",p->terminfo)>=(int)sizeof(ti))return 0;
 s->master=posix_openpt(O_RDWR|O_NOCTTY|O_CLOEXEC|O_NONBLOCK);
 if(s->master<0||grantpt(s->master)||unlockpt(s->master)||ptsname_r(s->master,slave_name,sizeof(slave_name)))return 0;
 if(!own_high(s,0,open(slave_name,O_RDWR|O_NOCTTY|O_CLOEXEC)))return 0;
 int pair[2];if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair))return 0;
 s->control=pair[0];s->owned[2]=pair[1];
 if(!own_high(s,2,s->owned[2]))return 0;
 int yes=1;if(setsockopt(s->control,SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes)))return 0;
 int errors[2];if(pipe2(errors,O_CLOEXEC|O_NONBLOCK))return 0;
 s->exec_error=errors[0];s->owned[4]=errors[1];if(!own_high(s,4,s->owned[4]))return 0;
 struct rlimit limit;if(getrlimit(RLIMIT_NOFILE,&limit))return 0;
 struct winsize ws={size[0],size[1],size[2],size[3]};if(ioctl(s->owned[0],TIOCSWINSZ,&ws))return 0;
 char *args[]={(char *)p->shell,"-d","-f","-i",NULL};
 char *env[]={home,zdot,ti,"TERM=xterm-256color","PATH=/usr/bin:/bin","LANG=C.UTF-8","LC_ALL=C.UTF-8","FX_NATIVE_FD=3",NULL};
 s->child=fork();if(s->child<0)return 0;
 if(s->child==0){
  /* Async-signal-safe only. fd4 is CLOEXEC exec-error signal, gone on success. */
  signal(SIGPIPE,SIG_DFL);signal(SIGHUP,SIG_DFL);
  int failed=0;
  if(dup2(s->owned[4],4)<0||fcntl(4,F_SETFD,FD_CLOEXEC)<0) _exit(126);
  if(chdir(p->cwd)||setsid()<0||ioctl(s->owned[0],TIOCSCTTY,0)<0||
     dup2(s->owned[0],0)<0||dup2(s->owned[0],1)<0||dup2(s->owned[0],2)<0||
     dup2(s->owned[2],3)<0||fcntl(3,F_SETFD,0)<0)failed=1;
#ifdef SYS_close_range
  if(syscall(SYS_close_range,5,UINT_MAX,0)<0)
#endif
   for(rlim_t fd=5;fd<limit.rlim_cur&&fd<INT_MAX;fd++)close((int)fd);
  if(!failed)execve(p->shell,args,env);
  const unsigned char marker=1;(void)write(4,&marker,1);_exit(failed?126:127);
 }
 int known=close_once(s,&s->owned[0]);known=close_once(s,&s->owned[2])&&known;known=close_once(s,&s->owned[4])&&known;
 return known;
}
static void control_lost(struct fxc_source *s){s->control_lost=1;(void)close_once(s,&s->control);}
int fxc_source_native(struct fxc_source *s,unsigned char data[20001]){
 if(s->control<0||s->control_lost)return -1;
 union{struct cmsghdr align;unsigned char bytes[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))];} ancillary;
 struct iovec io={data,20000};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=ancillary.bytes;msg.msg_controllen=sizeof(ancillary);
 ssize_t n=recvmsg(s->control,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);if(n<0&&(errno==EAGAIN||errno==EINTR))return 0;
 int credentials=0,rights=0;
 for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)){
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS){rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);int *fds=(int *)CMSG_DATA(c);for(size_t i=0;i<count;i++){int fd=fds[i];(void)close_once(s,&fd);}}
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_CREDENTIALS&&c->cmsg_len==CMSG_LEN(sizeof(struct ucred))){struct ucred *u=(struct ucred *)CMSG_DATA(c);credentials++;if(u->pid!=s->child||u->uid!=getuid())credentials=-100;}
 }
 if(n<=0||(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC))||rights||credentials!=1||memchr(data,0,(size_t)n)){control_lost(s);return -1;}
 data[n]=0;char *first=strchr((char *)data,'|'),*second=first?strchr(first+1,'|'):NULL,*third=second?strchr(second+1,'|'):NULL;
 if(!third){control_lost(s);return -1;}
 char sid[17],role[16];unsigned long long epoch,sequence,context,generation;int used=0;
 if(sscanf(second+1,"%16[0-9a-f],%llu,%llu,%llu,%llu,%15[A-Z]%n",sid,&epoch,&sequence,&context,&generation,role,&used)!=6||second+1+used!=third||strlen(sid)!=16||sequence!=s->native_sequence+1||sequence>FXC_LIMIT||epoch<s->native_epoch||epoch>FXC_LIMIT||context!=1||generation!=1||strcmp(role,"ACTIVE")){
  control_lost(s);return -1;
 }
 if(!s->native_sequence){if(strncmp((char *)data,"READY|0|",8)||strcmp(third+1,"5.9.2-native7")){control_lost(s);return -1;}memcpy(s->native_session,sid,17);}
 else if(strcmp(s->native_session,sid)){control_lost(s);return -1;}
 s->native_sequence=sequence;s->native_epoch=epoch;return (int)n;
}
void fxc_source_reap(struct fxc_source *s){if(s->child>0&&!s->parent_exited&&waitpid(s->child,&s->parent_status,WNOHANG)==s->child)s->parent_exited=1;}
int fxc_source_input(struct fxc_source *s,const unsigned char *bytes,size_t n){
 if(s->master<0||!n||n>16384)return 0;
 ssize_t written=write(s->master,bytes,n);return written==(ssize_t)n; /* zero/short/error UNKNOWN */
}
int fxc_source_resize(struct fxc_source *s,const unsigned short size[4]){struct winsize ws={size[0],size[1],size[2],size[3]};return s->master>=0&&size[0]&&size[1]&&ioctl(s->master,TIOCSWINSZ,&ws)==0;}
