/* SPDX-License-Identifier: Apache-2.0
 * S8 FXC3 fixed manually configured SSH subsystem relay. No shell/exec/PTY/env request,
 * daemon startup, installation, command injection, FD transfer or input replay.
 */
#define _GNU_SOURCE
#include "wire.h"
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>
static int nonblock(int fd){int flags=fcntl(fd,F_GETFL);return flags>=0&&fcntl(fd,F_SETFL,flags|O_NONBLOCK)==0;}
static int receive(int fd,unsigned char *bytes,pid_t pid,uid_t uid){
 union{struct cmsghdr align;unsigned char bytes[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))];} ancillary;
 struct iovec io={bytes,FXC_PACKET};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=ancillary.bytes;msg.msg_controllen=sizeof(ancillary);
 ssize_t n=recvmsg(fd,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);if(n<0&&(errno==EAGAIN||errno==EINTR))return 0;
 int credentials=0,rights=0;
 for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)){
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS){rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);int *fds=(int *)CMSG_DATA(c);for(size_t i=0;i<count;i++)(void)close(fds[i]);}
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_CREDENTIALS&&c->cmsg_len==CMSG_LEN(sizeof(struct ucred))){struct ucred *u=(struct ucred *)CMSG_DATA(c);credentials++;if(u->pid!=pid||u->uid!=uid)credentials=-100;}
 }
 if(n<=0||(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC))||rights||credentials!=1)return -1;
 return (int)n;
}
int main(int argc,char **argv){
 if(argc!=2||argv[1][0]!='/'||strnlen(argv[1],108)>=108)return 64;
 struct stat st;if(lstat(argv[1],&st)||!S_ISSOCK(st.st_mode)||st.st_uid!=getuid()||(st.st_mode&077))return 65;
 char parent[108];strcpy(parent,argv[1]);char *slash=strrchr(parent,'/');if(!slash||slash==parent)return 65;*slash=0;
 if(lstat(parent,&st)||!S_ISDIR(st.st_mode)||st.st_uid!=getuid()||(st.st_mode&077))return 65;
 signal(SIGPIPE,SIG_IGN);
 int peer=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC|SOCK_NONBLOCK,0);if(peer<0)return 66;
 struct sockaddr_un address;memset(&address,0,sizeof(address));address.sun_family=AF_UNIX;strcpy(address.sun_path,argv[1]);
 if(connect(peer,(struct sockaddr *)&address,sizeof(address))){close(peer);return 67;}
 struct ucred credentials;socklen_t length=sizeof(credentials);
 if(getsockopt(peer,SOL_SOCKET,SO_PEERCRED,&credentials,&length)||length!=sizeof(credentials)||credentials.pid<=0||credentials.uid!=getuid()){close(peer);return 68;}
 int yes=1;if(setsockopt(peer,SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes))||!nonblock(0)||!nonblock(1)){close(peer);return 69;}
 unsigned char input[FXC_PACKET],output[FXC_PACKET];size_t have=0,need=FXC_HEADER,send_size=0,out_size=0,out_offset=0;
 uint64_t in_serial=0,out_serial=0;int body=0;struct fxc_header parsed;
 for(;;){
  struct pollfd p[3]={{send_size?-1:0,POLLIN,0},{peer,(short)((out_size?0:POLLIN)|(send_size?POLLOUT:0)),0},{out_size?1:-1,POLLOUT,0}};
  int ready=poll(p,3,1000);if(ready<0){if(errno==EINTR)continue;break;}
  if(p[0].revents&(POLLIN|POLLHUP|POLLERR)){
   ssize_t n=read(0,input+have,need-have);if(n<=0){if(n<0&&(errno==EAGAIN||errno==EINTR))continue;break;}have+=(size_t)n;
   if(have==need){
    if(!body){if(!fxc_header(input,FXC_HEADER,1,in_serial,&parsed))break;in_serial=parsed.serial;need=FXC_HEADER+parsed.length;body=1;}
    if(have==need){send_size=have;have=0;need=FXC_HEADER;body=0;}
   }
  }
  if(send_size&&(p[1].revents&POLLOUT)){
   ssize_t n=send(peer,input,send_size,MSG_DONTWAIT|MSG_NOSIGNAL);
   if(n==(ssize_t)send_size)send_size=0;
   else if(n>=0||(errno!=EAGAIN&&errno!=EINTR))break; /* no replay after partial/error */
  }
  if(!out_size&&(p[1].revents&(POLLIN|POLLHUP|POLLERR))){
   int n=receive(peer,output,credentials.pid,credentials.uid);if(n<0)break;
   if(n){if(n<(int)FXC_HEADER||!fxc_header(output,FXC_HEADER,0,out_serial,&parsed)||(size_t)n!=FXC_HEADER+parsed.length)break;out_serial=parsed.serial;out_size=(size_t)n;out_offset=0;}
  }
  if(out_size&&(p[2].revents&(POLLOUT|POLLHUP|POLLERR))){
   ssize_t n=write(1,output+out_offset,out_size-out_offset);
   if(n>0){out_offset+=(size_t)n;if(out_offset==out_size)out_size=out_offset=0;}
   else if(n==0||(errno!=EAGAIN&&errno!=EINTR))break;
  }
 }
 /* Source master/native/store remain owned by independent daemon, never by bridge. */
 (void)close(peer);return 70;
}
