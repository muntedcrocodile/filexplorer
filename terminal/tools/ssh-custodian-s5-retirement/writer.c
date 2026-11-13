/* SPDX-License-Identifier: Apache-2.0
 * Independent actual metadata child. No source actor wait/lock across filesystem IO.
 * Kernel PID/UID credentials, not reported PID/hash/facts, authenticate both endpoints.
 */
#define _GNU_SOURCE
#include "writer.h"
#include "wire.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <string.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <sys/syscall.h>
#include <unistd.h>
#define WH 20
#define WM (WH+FXW_BODY)
void fxc_writer_init(struct fxc_writer *w){memset(w,0,sizeof(*w));w->fd=w->child_endpoint=-1;w->child=-1;}
static int receive(int fd,unsigned char bytes[WM],pid_t expected){
 union{struct cmsghdr align;unsigned char bytes[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))];} control;
 struct iovec io={bytes,WM};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=control.bytes;msg.msg_controllen=sizeof(control);
 ssize_t n=recvmsg(fd,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);if(n<0&&(errno==EAGAIN||errno==EINTR))return 0;
 int credentials=0,rights=0;
 for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)){
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS){rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);int *fds=(int *)CMSG_DATA(c);for(size_t i=0;i<count;i++)(void)close(fds[i]);}
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_CREDENTIALS&&c->cmsg_len==CMSG_LEN(sizeof(struct ucred))){struct ucred *u=(struct ucred *)CMSG_DATA(c);credentials++;if(u->pid!=expected||u->uid!=getuid())credentials=-100;}
 }
 if(n<WH||rights||credentials!=1||(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC)))return -1;
 if(memcmp(bytes,"FXW2",4)||fxc_u16(bytes+4)!=2||fxc_u32(bytes+8)>FXW_BODY||(size_t)n!=WH+fxc_u32(bytes+8))return -1;
 return (int)n;
}
static void header(unsigned char p[WH],unsigned kind,size_t length,uint64_t id){memcpy(p,"FXW2",4);fxc_p16(p+4,2);fxc_p16(p+6,kind);fxc_p32(p+8,(unsigned)length);fxc_p64(p+12,id);}
static void child_loop(int fd,struct fxc_journal *journal,pid_t parent){
 uint64_t previous=0;unsigned char answer[WH+1];int pending=0,poisoned=0;
 for(;;){
  struct pollfd p={fd,(short)(pending?POLLOUT:POLLIN),0};int ready=poll(&p,1,1000);if(ready<0){if(errno==EINTR)continue;_exit(71);}
  if(!pending&&(p.revents&(POLLIN|POLLHUP|POLLERR))){
   unsigned char request[WM];int n=receive(fd,request,parent);if(n<0)_exit(72);if(!n)continue;
   unsigned kind=fxc_u16(request+6);uint64_t id=fxc_u64(request+12);unsigned length=fxc_u32(request+8);
   if(!id||id!=previous+1||id>FXC_LIMIT||!((kind==1&&length==64)||(kind==2&&length==144)||(kind>=3&&kind<=8&&length>8)||(kind>=9&&kind<=11&&length==256)||(kind==12&&length>8)||(kind==13&&length==256)))_exit(73);
   previous=id;
   int ok=!poisoned&&(kind==1?fxc_journal_start_epoch(journal,request+WH,request+WH+32):kind==2?fxc_journal_reserve_control(journal,request+WH):kind==12?fxc_journal_retire_control(journal,fxc_u64(request+WH),request+WH+8,length-8):kind==13?fxc_journal_retire_attachment(journal,request+WH):kind>=9?fxc_journal_attachment_step(journal,kind,request+WH):fxc_journal_control_step(journal,kind,fxc_u64(request+WH),request+WH+8,length-8));
   if(!ok)poisoned=1;
   header(answer,101,1,id);answer[WH]=(unsigned char)(ok?1:2);pending=1;
  }
  if(pending&&(p.revents&(POLLOUT|POLLHUP|POLLERR))){
   ssize_t n=send(fd,answer,sizeof(answer),MSG_DONTWAIT|MSG_NOSIGNAL);
   if(n==(ssize_t)sizeof(answer))pending=0;
   else if(n>=0||(errno!=EAGAIN&&errno!=EINTR))_exit(74); // no uncertain replay
  }
 }
}
int fxc_writer_open(struct fxc_writer *w,struct fxc_journal *journal){
 if(w->fd>=0||w->child>0||w->held||!journal->initialized||journal->held)return 0;
 int pair[2];if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC|SOCK_NONBLOCK,0,pair)){w->held=1;return 0;}
 w->fd=pair[0];w->child_endpoint=pair[1];int yes=1;
 if(setsockopt(w->fd,SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes))||setsockopt(w->child_endpoint,SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes))){w->held=1;return 0;}
 struct rlimit limit;if(getrlimit(RLIMIT_NOFILE,&limit)){w->held=1;return 0;}
 pid_t parent=getpid();w->child=fork();if(w->child<0){w->held=1;return 0;}
 if(w->child==0){
  /* Standalone single-thread C daemon, not JVM fork. Inherited owner descriptor is
   * NOT duplicated/closed in the PARENT (which would release its POSIX lock). */
  int keep[3]={w->child_endpoint,journal->directory,journal->lock};
  for(unsigned i=0;i<3;i++)for(unsigned k=i+1;k<3;k++)if(keep[k]<keep[i]){int swap=keep[k];keep[k]=keep[i];keep[i]=swap;}
  unsigned first=0;
  for(unsigned i=0;i<4;i++){
   unsigned last=i==3?UINT_MAX:(unsigned)keep[i]-1;
   if(i==3||first<(unsigned)keep[i]){
#ifdef SYS_close_range
    if(syscall(SYS_close_range,first,last,0)<0)
#endif
     for(rlim_t fd=first;fd<=last&&fd<limit.rlim_cur&&fd<INT_MAX;fd++)close((int)fd);
   }
   if(i<3)first=(unsigned)keep[i]+1;
  }
  child_loop(w->child_endpoint,journal,parent);_exit(75);
 }
 int actual=w->child_endpoint;w->child_endpoint=-1;
 if(close(actual)){w->held=1;w->close_unknown=1;return 0;}
 return 1;
}
uint64_t fxc_writer_epoch(struct fxc_writer *w,const unsigned char service[32],const unsigned char source[32]){
 if(w->held||w->next>=FXC_LIMIT)return 0;
 struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(!w->pending[i].id){slot=&w->pending[i];break;}
 if(!slot)return 0;
 slot->id=++w->next;slot->kind=1;slot->size=64;memcpy(slot->body,service,32);memcpy(slot->body+32,source,32);slot->state=1;return slot->id;
}
uint64_t fxc_writer_control(struct fxc_writer *w,const struct fxc_envelope *request,uint64_t native,const char session[16]){
 if(w->held||w->next>=FXC_LIMIT)return 0;
 struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(!w->pending[i].id){slot=&w->pending[i];break;}
 if(!slot)return 0;
 slot->id=++w->next;slot->kind=2;slot->size=144;memcpy(slot->body,request->service,32);memcpy(slot->body+32,request->source,32);memcpy(slot->body+64,request->attachment,32);
 fxc_p64(slot->body+96,request->generation);fxc_p64(slot->body+104,request->correlation);fxc_p64(slot->body+112,native);fxc_p64(slot->body+120,1);memcpy(slot->body+128,session,16);slot->state=1;return slot->id;
}
void fxc_writer_pump(struct fxc_writer *w){
 if(w->child>0&&!w->child_exited&&waitpid(w->child,NULL,WNOHANG)==w->child){w->child_exited=1;w->held=1;}
 if(w->held)return;
 for(unsigned sent=0;sent<FXW_CAP;sent++){
  struct fxw_pending *slot=NULL;
  for(unsigned i=0;i<FXW_CAP;i++)if(w->pending[i].state==1&&(!slot||w->pending[i].id<slot->id))slot=&w->pending[i];
  if(!slot)break;
  unsigned char bytes[WM];header(bytes,slot->kind,slot->size,slot->id);memcpy(bytes+WH,slot->body,slot->size);
  ssize_t n=send(w->fd,bytes,WH+slot->size,MSG_DONTWAIT|MSG_NOSIGNAL);
  if(n==(ssize_t)(WH+slot->size))slot->state=2;
  else if(n<0&&errno==EAGAIN)break; // definite no datagram, still drain ACKs to avoid backpressure deadlock
  else{slot->state=4;w->held=1;return;}
 }
 for(unsigned batch=0;batch<FXW_CAP;batch++){
  unsigned char reply[WM];int n=receive(w->fd,reply,w->child);if(!n)return;if(n<0){w->held=1;return;}
  uint64_t id=fxc_u64(reply+12);struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(w->pending[i].id==id){slot=&w->pending[i];break;}
  if(!slot||slot->state!=2||id!=w->delivered+1||fxc_u16(reply+6)!=101||fxc_u32(reply+8)!=1||(reply[WH]!=1&&reply[WH]!=2)){w->held=1;return;}
  w->delivered=id;slot->state=reply[WH]==1?3:4;if(slot->state==4){w->held=1;return;}
 }
}
int fxc_writer_consume(struct fxc_writer *w,uint64_t id){
 for(unsigned i=0;i<FXW_CAP;i++)if(w->pending[i].id==id){
  struct fxw_pending *p=&w->pending[i];if(p->state!=3)return 0;
  volatile unsigned char *bytes=p->body;for(size_t n=0;n<p->size;n++)bytes[n]=0;
  memset(p,0,sizeof(*p));return 1;
 }
 return 0;
}
unsigned fxc_writer_result(struct fxc_writer *w,uint64_t id){
 for(unsigned i=0;i<FXW_CAP;i++)if(w->pending[i].id==id){unsigned state=w->pending[i].state;if(state==3)return 1;if(state==4||w->held)return 2;return 0;}
 return 2;
}

uint64_t fxc_writer_record(struct fxc_writer *w,unsigned kind,uint64_t native,const unsigned char *body,size_t size){
 if(w->held||w->next>=FXC_LIMIT||kind<3||kind>8||!native||native>FXC_LIMIT||!size||size>FXW_BODY-8)return 0;
 struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(!w->pending[i].id){slot=&w->pending[i];break;}
 if(!slot)return 0;
 slot->id=++w->next;slot->kind=kind;slot->size=size+8;fxc_p64(slot->body,native);memcpy(slot->body+8,body,size);slot->state=1;return slot->id;
}

uint64_t fxc_writer_attachment(struct fxc_writer *w,unsigned kind,const unsigned char body[256]){
 if(w->held||w->next>=FXC_LIMIT||kind<9||kind>11)return 0;
 struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(!w->pending[i].id){slot=&w->pending[i];break;}
 if(!slot)return 0;
 slot->id=++w->next;slot->kind=kind;slot->size=256;memcpy(slot->body,body,256);slot->state=1;return slot->id;
}

/* Actual pending row before send; zero is definite untouched local admission only. */
uint64_t fxc_writer_retire(struct fxc_writer *w,unsigned kind,uint64_t native,const unsigned char *body,size_t size){
 if(w->held||w->next>=FXC_LIMIT||!((kind==12&&native&&native<=FXC_LIMIT&&size&&size<=14000)||(kind==13&&size==256)))return 0;
 struct fxw_pending *slot=NULL;for(unsigned i=0;i<FXW_CAP;i++)if(!w->pending[i].id){slot=&w->pending[i];break;}
 if(!slot)return 0;
 slot->id=++w->next;slot->kind=kind;slot->size=size+(kind==12?8:0);
 if(kind==12)fxc_p64(slot->body,native);
 memcpy(slot->body+(kind==12?8:0),body,size);slot->state=1;return slot->id;
}
