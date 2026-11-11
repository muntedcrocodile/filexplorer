/* SPDX-License-Identifier: Apache-2.0
 * Copyright 2026 FileXplorer contributors
 * Production packaged-shell boundary. Bounded handles; no implicit kill/fixture disposer.
 */
#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

static pthread_mutex_t lock=PTHREAD_MUTEX_INITIALIZER;
#define CONTEXT_CAPACITY 8
struct context { int master, control, reaped, exit_code; pid_t child; jlong identity; };
static struct context contexts[CONTEXT_CAPACITY];
static jlong serial;
static void error(JNIEnv *e,const char *message) { (*e)->ThrowNew(e,(*e)->FindClass(e,"java/io/IOException"),message); }
static struct context *valid(JNIEnv *e,jlong h) {
 for(int i=0;i<CONTEXT_CAPACITY;++i)if(h>0 && contexts[i].identity==h)return &contexts[i];
 error(e,"retired candidate handle");return NULL;
}
static void retire_control(struct context *s) { if(s->control>=0)close(s->control);s->control=-1; }
#define METHOD(name) Java_dev_muntedcrocodile_filexplorer_terminal_NativeShell_##name
/* Standard UTF8 validation/copy, all in parent. No JNI string/MUTF8 path use. */
static int path_bytes(JNIEnv *e,jbyteArray source,char out[PATH_MAX]) {
 if(!source)return 0;
 jsize n=(*e)->GetArrayLength(e,source);if(n<1 || n>=PATH_MAX)return 0;
 (*e)->GetByteArrayRegion(e,source,0,n,(jbyte *)out);if((*e)->ExceptionCheck(e))return 0;
 if(out[0]!='/' || memchr(out,0,(size_t)n))return 0;
 for(int i=0;i<n;) {
  unsigned c=(unsigned char)out[i++],cp,count,min;
  if(c<128)continue;
  if(c>=0xc2 && c<=0xdf){cp=c&31;count=1;min=0x80;}
  else if(c>=0xe0 && c<=0xef){cp=c&15;count=2;min=0x800;}
  else if(c>=0xf0 && c<=0xf4){cp=c&7;count=3;min=0x10000;}else return 0;
  if(count>(unsigned)(n-i))return 0;
  while(count--){c=(unsigned char)out[i++];if(c<0x80 || c>0xbf)return 0;cp=(cp<<6)|(c&63);}
  if(cp<min || cp>0x10ffff || (cp>=0xd800 && cp<=0xdfff))return 0;
 }
 out[n]=0;return 1;
}
JNIEXPORT jlong JNICALL METHOD(open)(JNIEnv *e,jclass cls,jbyteArray path,jbyteArray home,jbyteArray cwd,jbyteArray terminfo,jint rows,jint columns) {
 (void)cls;pthread_mutex_lock(&lock);
 struct context *s=NULL;
 for(int i=0;i<CONTEXT_CAPACITY;++i)if(!contexts[i].identity){s=&contexts[i];break;}
 if(!s || serial==INT64_MAX) {error(e,"candidate handle capacity/identity exhausted");pthread_mutex_unlock(&lock);return 0;}
 s->master=s->control=-1;s->child=-1;s->reaped=0;
 char p[PATH_MAX],h[PATH_MAX],directory[PATH_MAX],ti[PATH_MAX];
 char hp[PATH_MAX+8],zp[PATH_MAX+10],tip[PATH_MAX+16],slave_path[PATH_MAX];int pair[2]={-1,-1},slave=-1;struct rlimit limit;
 if(!path_bytes(e,path,p) || !path_bytes(e,home,h) || !path_bytes(e,cwd,directory) || !path_bytes(e,terminfo,ti) || rows<1 || rows>65535 || columns<1 || columns>65535 || fcntl(0,F_GETFD)<0 || fcntl(1,F_GETFD)<0 || fcntl(2,F_GETFD)<0)goto fail;
 strcpy(hp,"HOME=");strcat(hp,h);strcpy(zp,"ZDOTDIR=");strcat(zp,h);strcpy(tip,"TERMINFO=");strcat(tip,ti);
 s->master=posix_openpt(O_RDWR|O_NOCTTY|O_CLOEXEC|O_NONBLOCK);
 if(s->master<0 || grantpt(s->master) || unlockpt(s->master) || ptsname_r(s->master,slave_path,sizeof(slave_path)))goto fail;
 slave=open(slave_path,O_RDWR|O_NOCTTY|O_CLOEXEC);if(slave<0)goto fail;
 if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair))goto fail;
 int yes=1;if(setsockopt(pair[0],SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes)) || getrlimit(RLIMIT_NOFILE,&limit))goto fail;
 struct winsize ws={(unsigned short)rows,(unsigned short)columns,0,0};if(ioctl(slave,TIOCSWINSZ,&ws))goto fail;
 char *argv[]={(char *)p,"-d","-f","-i",NULL};
#ifdef CANDIDATE_HOST_TEST
 char *env[]={hp,zp,"PATH=/usr/bin:/bin","TERM=xterm-256color",tip,"LANG=C.UTF-8","LC_ALL=C.UTF-8","FX_NATIVE_FD=3",NULL};
#else
 char *env[]={hp,zp,"PATH=/system/bin","TERM=xterm-256color",tip,"LANG=C.UTF-8","LC_ALL=C.UTF-8","FX_NATIVE_FD=3",NULL};
#endif
 s->child=fork();if(s->child<0)goto fail;
 if(s->child==0) {
  /* Only async-signal-safe operations after fork. Exact allowlist is 0..3. */
  if(chdir(directory)<0 || setsid()<0 || ioctl(slave,TIOCSCTTY,0)<0 || dup2(slave,0)<0 || dup2(slave,1)<0 || dup2(slave,2)<0 || dup2(pair[1],3)<0 || fcntl(3,F_SETFD,0)<0) _exit(126);
#ifdef __NR_close_range
  if(syscall(__NR_close_range,4,UINT_MAX,0)<0)
#endif
   for(rlim_t fd=4;fd<limit.rlim_cur && fd<INT_MAX;++fd)close((int)fd);
  execve(p,argv,env);_exit(127);
 }
 close(slave);close(pair[1]);s->control=pair[0];s->reaped=0;s->identity=++serial;
 jlong result=s->identity;pthread_mutex_unlock(&lock);return result;
fail:
 if(slave>=0)close(slave);
 if(pair[0]>=0)close(pair[0]);
 if(pair[1]>=0)close(pair[1]);
 if(s->master>=0)close(s->master);
 s->master=-1;
 error(e,"candidate PTY/control launch failed");pthread_mutex_unlock(&lock);return 0;
}
JNIEXPORT jint JNICALL METHOD(pid)(JNIEnv *e,jclass cls,jlong h) {(void)cls;pthread_mutex_lock(&lock);struct context *s=valid(e,h);int p=s?s->child:-1;pthread_mutex_unlock(&lock);return p;}
JNIEXPORT jint JNICALL METHOD(write)(JNIEnv *e,jclass cls,jlong h,jbyteArray data,jboolean protocol) {
 (void)cls;pthread_mutex_lock(&lock);int result=-1;
 struct context *s=valid(e,h);if(!s)goto out;
 if(!data){error(e,"input bytes required");goto out;}
 jsize n=(*e)->GetArrayLength(e,data);if(n<=0 || n>16384){error(e,"bounded candidate write rejected");goto out;}
 jbyte bytes[16384];(*e)->GetByteArrayRegion(e,data,0,n,bytes);if((*e)->ExceptionCheck(e))goto out;
 if(protocol && s->control<0){error(e,"closed integration channel; no retry/reattach");goto out;}
 ssize_t written=protocol?send(s->control,bytes,n,MSG_DONTWAIT|MSG_NOSIGNAL):write(s->master,bytes,n);
 if(written!=n) { if(protocol)retire_control(s);error(e,"write outcome unknown; never replay");goto out; }
 result=(int)written;
out:pthread_mutex_unlock(&lock);return result;
}
JNIEXPORT jbyteArray JNICALL METHOD(read)(JNIEnv *e,jclass cls,jlong h,jboolean protocol,jint timeout) {
 (void)cls;pthread_mutex_lock(&lock);jbyteArray result=NULL;
 struct context *s=valid(e,h);if(!s)goto out;
 int original=protocol?s->control:s->master;int fd=original<0?-1:fcntl(original,F_DUPFD_CLOEXEC,4);pid_t report_pid=s->child;if(fd<0){error(e,"integration unavailable");goto out;}
 if(timeout<0 || timeout>100){close(fd);error(e,"bounded poll required");goto out;}
 pthread_mutex_unlock(&lock);
 struct pollfd p={fd,POLLIN,0};int ready=poll(&p,1,timeout);
 pthread_mutex_lock(&lock);
 if(s->identity!=h){close(fd);error(e,"retired concurrent read handle");goto out;}
 if(ready==0){close(fd);goto out;}
 if(ready<0){close(fd);error(e,"poll failed");goto out;}
 char bytes[20000];ssize_t n;
 if(protocol) {
  union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))]; } ancillary;
  struct iovec io={bytes,sizeof(bytes)};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=ancillary.bytes;msg.msg_controllen=sizeof(ancillary);
  n=recvmsg(fd,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);int credentials=0,rights=0;
  if(n>0) for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)) {
   if(c->cmsg_level==SOL_SOCKET && c->cmsg_type==SCM_RIGHTS) {rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);for(size_t i=0;i<count;++i)close(((int *)CMSG_DATA(c))[i]);}
   if(c->cmsg_level==SOL_SOCKET && c->cmsg_type==SCM_CREDENTIALS && c->cmsg_len==CMSG_LEN(sizeof(struct ucred))) {struct ucred cr;memcpy(&cr,CMSG_DATA(c),sizeof(cr));if(cr.pid==report_pid && cr.uid==getuid())++credentials;}
  }
  if(n<=0 || credentials!=1 || rights || (msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC))) {close(fd);retire_control(s);error(e,"native report unavailable/untrusted; pending outcome UNKNOWN");goto out;}
 } else {n=read(fd,bytes,sizeof(bytes));if(n<0 && errno==EIO)n=0;if(n<0){close(fd);error(e,"PTY read failed");goto out;}}
 close(fd);result=(*e)->NewByteArray(e,(jsize)n);if(result && n)(*e)->SetByteArrayRegion(e,result,0,(jsize)n,(jbyte *)bytes);
out:pthread_mutex_unlock(&lock);return result;
}

/* Observe parent exit without terminating or inferring descendant/session death. */
JNIEXPORT jint JNICALL METHOD(waitNoHang)(JNIEnv *e,jclass cls,jlong h) {
 (void)cls;pthread_mutex_lock(&lock);struct context *s=valid(e,h);int result=INT_MIN;
 if(s) {
  if(!s->reaped) {int status;pid_t pid=waitpid(s->child,&status,WNOHANG);
   if(pid==s->child){s->reaped=1;s->exit_code=WIFEXITED(status)?WEXITSTATUS(status):128+WTERMSIG(status);}
   else if(pid<0 && errno!=EINTR)error(e,"parent exit observation unavailable");
  }
  if(s->reaped)result=s->exit_code;
 }
 pthread_mutex_unlock(&lock);return result;
}
JNIEXPORT void JNICALL METHOD(resize)(JNIEnv *e,jclass cls,jlong h,jint rows,jint columns,jint width,jint height) {
 (void)cls;pthread_mutex_lock(&lock);struct context *s=valid(e,h);
 if(s) {if(rows<1 || rows>65535 || columns<1 || columns>65535 || width<0 || width>65535 || height<0 || height>65535)error(e,"invalid PTY size");
  else {struct winsize ws={(unsigned short)rows,(unsigned short)columns,(unsigned short)width,(unsigned short)height};if(ioctl(s->master,TIOCSWINSZ,&ws)<0)error(e,"PTY resize failed");}}
 pthread_mutex_unlock(&lock);
}
JNIEXPORT void JNICALL METHOD(disconnectControl)(JNIEnv *e,jclass cls,jlong h) {
 (void)cls;pthread_mutex_lock(&lock);struct context *s=valid(e,h);if(s)retire_control(s);pthread_mutex_unlock(&lock);
}
/* INSTRUMENTATION FIXTURE ONLY: bounded known commands, not production close authority.
 * Parent exit/HUP cannot establish absence of escaped work; owner never calls this. */
JNIEXPORT void JNICALL Java_dev_muntedcrocodile_filexplorer_terminal_BoundedPtyFixture_closeExitedIo(JNIEnv *e,jclass cls,jlong h) {
 (void)cls;pthread_mutex_lock(&lock);struct context *s=valid(e,h);
 if(s) {
  struct pollfd p={s->master,POLLIN,0};
  if(!s->reaped || poll(&p,1,0)<0 || !(p.revents&POLLHUP))error(e,"parent/PTY still live or uncertain; IO held");
  else {close(s->master);s->master=-1;retire_control(s);s->identity=0;}
 }
 pthread_mutex_unlock(&lock);
}
