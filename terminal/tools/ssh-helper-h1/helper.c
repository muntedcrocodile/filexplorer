/* SPDX-License-Identifier: Apache-2.0
 * H1 HOST PROOF ONLY: explicit fixture teardown; NOT a production remote custodian.
 * Native7 and child stdin are unchanged. This relay never creates shell commands.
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
#include <sys/ioctl.h>
#include <sys/random.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define MAX_PAYLOAD 32768
#define HEADER 20
#define OUT_CAP 32
#define INPUT_CAP 128
#define INPUT_BYTES (1024*1024)
#define CONTROL_CAP 14000
#define LIMIT 999999999U
/* Client: HELLO START INPUT CONTROL RESIZE INPUT_ACK TEST_CONTROL_LOSS.
 * Server: HELLO_REPLY DATA NATIVE INPUT_RESULT ERROR EXIT RESIZE_RESULT
 * CONTROL_RESULT START_RESULT INPUT_CONSUMED CONTROL_LOST. */
enum { HELLO=1,START=2,INPUT=3,CONTROL=4,RESIZE=5,INPUT_ACK=6,TEST_CONTROL_LOSS=7,
 HELLO_REPLY=101,DATA=102,NATIVE=103,INPUT_RESULT=104,ERROR_FRAME=105,EXIT_FRAME=106,
 RESIZE_RESULT=107,CONTROL_RESULT=108,START_RESULT=109,INPUT_CONSUMED=110,CONTROL_LOST=111 };
struct packet {size_t size,offset;unsigned char bytes[HEADER+MAX_PAYLOAD];};
static struct packet outgoing[OUT_CAP];static unsigned out_head,out_count;
static uint64_t out_serial,in_serial,last_input,native_seq,native_epoch;
static unsigned char client_nonce[32],incarnation[32],start_body[40];
static char native_session[17];static int greeted,started,ready,control=-1,master=-1,parent_done,pty_eof,peer_gone;
static pid_t child=-1,forger=-1;static uint64_t helper_start,child_start;static unsigned test_flags;static int exit_status,peer_retired;
struct input {uint64_t id;size_t size;unsigned char *bytes;int state,report;};
static struct input inputs[INPUT_CAP];static size_t input_bytes; /* 0 unused,1 queued,2 full,3 unknown */
static unsigned char pending[CONTROL_CAP];static size_t pending_size;static uint64_t pending_barrier,pending_id;
static uint64_t u64(const unsigned char *p){uint64_t n=0;for(int i=0;i<8;i++)n=(n<<8)|p[i];return n;}
static unsigned u32(const unsigned char *p){return (unsigned)p[0]<<24|(unsigned)p[1]<<16|(unsigned)p[2]<<8|p[3];}
static unsigned u16(const unsigned char *p){return (unsigned)p[0]<<8|p[1];}
static void p64(unsigned char *p,uint64_t n){for(int i=7;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
static void p32(unsigned char *p,unsigned n){for(int i=3;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
static int nonblock(int fd){int f=fcntl(fd,F_GETFL);return f<0?-1:fcntl(fd,F_SETFL,f|O_NONBLOCK);}
static int enqueue(unsigned type,const void *body,size_t n){
 if(peer_gone || out_count==OUT_CAP || n>MAX_PAYLOAD || out_serial==UINT64_MAX)return 0;
 struct packet *p=&outgoing[(out_head+out_count)%OUT_CAP];memcpy(p->bytes,"FXH1",4);p->bytes[4]=0;p->bytes[5]=1;p->bytes[6]=(unsigned char)(type>>8);p->bytes[7]=(unsigned char)type;
 p32(p->bytes+8,(unsigned)n);p64(p->bytes+12,++out_serial);if(n)memcpy(p->bytes+HEADER,body,n);p->size=HEADER+n;p->offset=0;out_count++;return 1;
}
static void error_frame(const char *reason){if(!enqueue(ERROR_FRAME,reason,strlen(reason)))peer_gone=1;}
static void close_control(const char *reason){if(control>=0)close(control);control=-1;ready=0;pending_size=0;if(!peer_gone&&!enqueue(CONTROL_LOST,reason,strlen(reason)))peer_gone=1;}
static int capability(const unsigned char *p,size_t n){return n>=32&&!memcmp(p,incarnation,32);}
static struct input *find_input(uint64_t id){for(int i=0;i<INPUT_CAP;i++)if(inputs[i].id==id)return &inputs[i];return NULL;}
static void report_input(struct input *p){
 if(!p->report || p->state<2 || out_count==OUT_CAP)return;
 if(test_flags&1){test_flags&=~1U;p->report=0;return;} /* TEST ONLY: lost delivery, original PTY write still happened */
 unsigned char b[41];memcpy(b,incarnation,32);p64(b+32,p->id);b[40]=(unsigned char)(p->state==2?1:2);
 if(enqueue(INPUT_RESULT,b,sizeof(b)))p->report=0;
}
static void control_result(uint64_t id,const char *reason){unsigned char b[120];size_t n=strlen(reason);if(n>79)abort();memcpy(b,incarnation,32);p64(b+32,id);memcpy(b+40,reason,n);if(!enqueue(CONTROL_RESULT,b,n+40))peer_gone=1;}
static int input_barrier(uint64_t barrier){
 for(int i=0;i<INPUT_CAP;i++)if(inputs[i].id && inputs[i].id<=barrier){if(inputs[i].state==3)return -1;if(inputs[i].state==1)return 0;}
 return 1;
}
static int native_id(const char *p,size_t n,uint64_t *id,const char **body){
 const char *a=memchr(p,'|',n);if(!a)return 0;const char *b=memchr(a+1,'|',n-(size_t)(a+1-p));if(!b || b-a<2 || b-a>10)return 0;
 uint64_t value=0;for(const char *q=a+1;q<b;q++){if(*q<'0'||*q>'9')return 0;value=value*10+(unsigned)(*q-'0');}if(!value||value>LIMIT)return 0;*id=value;*body=b+1;return 1;
}
static int kind_is(const char *p,const char *kind){size_t n=strlen(kind);return !strncmp(p,kind,n)&&p[n]=='|';}
static int request_allowed(const char *p){return kind_is(p,"CD_REQUEST")||kind_is(p,"CD_CANCEL")||kind_is(p,"CD_QUERY")||kind_is(p,"CD_ACK")||kind_is(p,"SNAPSHOT");}
static void flush_control(void){
 if(!pending_size)return;
 int barrier=input_barrier(pending_barrier);
 if(barrier<0){control_result(pending_id,"LOCAL_PRIOR_INPUT_UNKNOWN_NO_SEND");pending_size=0;return;}
 if(!barrier)return;
 if(control<0||!ready){control_result(pending_id,"LOCAL_CONTROL_UNAVAILABLE_NO_SEND");pending_size=0;return;}
 ssize_t n=send(control,pending,pending_size,MSG_DONTWAIT|MSG_NOSIGNAL);
 if(n!=(ssize_t)pending_size){close_control("CONTROL_SEND_UNKNOWN");return;}pending_size=0;
}
static uint64_t process_start(pid_t pid){
 char name[64],data[2048];snprintf(name,sizeof(name),"/proc/%ld/stat",(long)pid);
 int fd=open(name,O_RDONLY|O_CLOEXEC);if(fd<0)return 0;ssize_t n=read(fd,data,sizeof(data)-1);close(fd);if(n<=0)return 0;data[n]=0;
 char *p=strrchr(data,')');if(!p||p[1]!=' ')return 0;p+=2;
 for(int field=3;field<22;field++){p=strchr(p,' ');if(!p)return 0;p++;}
 char *end;unsigned long long value=strtoull(p,&end,10);return end!=p&&(*end==' '||*end==0)?value:0;
}
static int start_result(void){unsigned char b[56];memcpy(b,incarnation,32);p32(b+32,(unsigned)getpid());p32(b+36,(unsigned)child);p64(b+40,helper_start);p64(b+48,child_start);return enqueue(START_RESULT,b,sizeof(b));}
static int launch(char **argv,const unsigned char *body){
 int pair[2]={-1,-1},slave=-1;char slave_name[PATH_MAX],home[PATH_MAX+8],zdot[PATH_MAX+12],ti[PATH_MAX+16];struct rlimit lim;
 if(strlen(argv[1])>=PATH_MAX||strlen(argv[2])>=PATH_MAX||strlen(argv[3])>=PATH_MAX||strlen(argv[4])>=PATH_MAX)return 0;
 if(argv[1][0]!='/'||argv[2][0]!='/'||argv[3][0]!='/'||argv[4][0]!='/')return 0;
 unsigned rows=u16(body+32),cols=u16(body+34),px=u16(body+36),py=u16(body+38);if(!rows||!cols)return 0;
 snprintf(home,sizeof(home),"HOME=%s",argv[2]);snprintf(zdot,sizeof(zdot),"ZDOTDIR=%s",argv[2]);snprintf(ti,sizeof(ti),"TERMINFO=%s",argv[4]);
 master=posix_openpt(O_RDWR|O_NOCTTY|O_CLOEXEC|O_NONBLOCK);if(master<0||grantpt(master)||unlockpt(master)||ptsname_r(master,slave_name,sizeof(slave_name)))goto fail;
 slave=open(slave_name,O_RDWR|O_NOCTTY|O_CLOEXEC);if(slave<0||socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair))goto fail;
 int yes=1;if(setsockopt(pair[0],SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes))||getrlimit(RLIMIT_NOFILE,&lim))goto fail;
 struct winsize ws={(unsigned short)rows,(unsigned short)cols,(unsigned short)px,(unsigned short)py};if(ioctl(slave,TIOCSWINSZ,&ws))goto fail;
 if(test_flags&4){int size=2048;if(setsockopt(pair[1],SOL_SOCKET,SO_SNDBUF,&size,sizeof(size)))goto fail;}
 char *args[]={argv[1],"-d","-f","-i",NULL};
 char *env[]={home,zdot,ti,"TERM=xterm-256color","PATH=/usr/bin:/bin","LANG=C.UTF-8","LC_ALL=C.UTF-8","FX_NATIVE_FD=3",NULL,NULL};
 if(test_flags&8)env[8]="FX_TEST_TTY_UNKNOWN=1";
 if(test_flags&16)env[8]="FX_TEST_FAIL_REPORT=CD_RESULT";
 child=fork();if(child<0)goto fail;
 if(child==0){
  /* Only async-signal-safe calls after fork. Exact allowlist: 0..3. */
  signal(SIGPIPE,SIG_DFL);signal(SIGHUP,SIG_DFL);
  if(chdir(argv[3])||setsid()<0||ioctl(slave,TIOCSCTTY,0)<0||dup2(slave,0)<0||dup2(slave,1)<0||dup2(slave,2)<0||dup2(pair[1],3)<0||fcntl(3,F_SETFD,0)<0)_exit(126);
#ifdef SYS_close_range
  if(syscall(SYS_close_range,4,UINT_MAX,0)<0)
#endif
   for(rlim_t fd=4;fd<lim.rlim_cur&&fd<INT_MAX;fd++)close((int)fd);
  execve(argv[1],args,env);_exit(127);
 }
 if(test_flags&32){ /* TEST ONLY malicious holder: real wrong PID on actual private socket */
  forger=fork();if(forger==0){const char forged[]="READY|0|0000000000000001,1,1,1,1,ACTIVE|5.9.2-native7";send(pair[1],forged,sizeof(forged)-1,MSG_NOSIGNAL);_exit(0);}
  if(forger<0)error_frame("TEST_FORGER_UNKNOWN");
 }
 close(slave);close(pair[1]);control=pair[0];helper_start=process_start(getpid());child_start=process_start(child);return 1;
fail:
 if(slave>=0)close(slave);
 if(pair[0]>=0)close(pair[0]);
 if(pair[1]>=0)close(pair[1]);
 if(master>=0)close(master);
 master=-1;return 0;
}
static int handle(unsigned type,const unsigned char *p,size_t n,char **argv){
 if(type==HELLO){
  if(greeted||n!=36)return 0;
  memcpy(client_nonce,p,32);test_flags=u32(p+32);if(test_flags>255)return 0;
  if(getrandom(incarnation,32,0)!=32)return 0;
  greeted=1;unsigned char b[64];memcpy(b,client_nonce,32);memcpy(b+32,incarnation,32);return enqueue(HELLO_REPLY,b,sizeof(b));
 }
 if(!greeted||!capability(p,n))return 0;
 if(type==START){
  if(n!=40)return 0;
  if(started){if(memcmp(start_body,p,40))return 0;return start_result();}
  memcpy(start_body,p,40);started=1;if(!launch(argv,p)){error_frame("START_UNKNOWN");return 0;}return start_result();
 }
 if(!started)return 0;
 if(type==INPUT){
  if(n<=40||n>40+16384)return 0;
  uint64_t id=u64(p+32);if(!id||id>LIMIT)return 0;
  struct input *s=find_input(id);
  if(s){if(s->size!=n-40||memcmp(s->bytes,p+40,n-40)){error_frame("INPUT_ID_CONFLICT");return 1;}s->report=1;report_input(s);return 1;}
  if(id<=last_input){error_frame("INPUT_STALE");return 1;}
  last_input=id;size_t size=n-40;s=NULL;for(int i=0;i<INPUT_CAP;i++)if(!inputs[i].id){s=&inputs[i];break;}
  if(!s||input_bytes+size>INPUT_BYTES){error_frame("INPUT_CAPACITY_NO_WRITE");return 1;}
  s->bytes=malloc(size);if(!s->bytes){error_frame("INPUT_MEMORY_NO_WRITE");return 1;}memcpy(s->bytes,p+40,size);s->size=size;s->id=id;s->state=1;s->report=1;input_bytes+=size;return 1;
 }
 if(type==INPUT_ACK){
  if(n!=40)return 0;
  struct input *s=find_input(u64(p+32));
  if(!s||s->state!=2){error_frame("INPUT_NOT_FINAL_KNOWN");return 1;}
  if(test_flags&128)test_flags&=~128U;
  else if(!enqueue(INPUT_CONSUMED,p,40))return 0;
  volatile unsigned char *v=s->bytes;for(size_t i=0;i<s->size;i++)v[i]=0;input_bytes-=s->size;free(s->bytes);memset(s,0,sizeof(*s));return 1;
 }
 if(type==CONTROL){
  if(n<=40||n>40+CONTROL_CAP)return 0;
  uint64_t barrier=u64(p+32),id;const char *text=(const char *)p+40,*body;size_t length=n-40;
  if(barrier>LIMIT||memchr(text,0,length)||memchr(text,'\n',length)||memchr(text,'\r',length))return 0;
  char copy[CONTROL_CAP+1];memcpy(copy,text,length);copy[length]=0;
  if(!request_allowed(copy)||!native_id(copy,length,&id,&body))return 0;
  if(kind_is(copy,"CD_REQUEST") && (strlen(body)<17||memcmp(body,native_session,16)||body[16]!=',')){control_result(id,"LOCAL_WRONG_NATIVE_CONTEXT_NO_SEND");return 1;}
  if(kind_is(copy,"CD_CANCEL")&&pending_size&&id==pending_id){pending_size=0;control_result(id,"LOCAL_CANCELLED_BEFORE_SEND");return 1;}
  if(control<0||!ready){control_result(id,"LOCAL_CONTROL_UNAVAILABLE_NO_SEND");return 1;}
  if(!kind_is(copy,"CD_REQUEST")){
   if(send(control,text,length,MSG_DONTWAIT|MSG_NOSIGNAL)!=(ssize_t)length)close_control("CONTROL_SEND_UNKNOWN");
   return 1;
  }
  if(pending_size){if(pending_barrier!=barrier||pending_size!=length||memcmp(pending,text,length))control_result(id,"LOCAL_CONTROL_CAPACITY_NO_SEND");return 1;}
  memcpy(pending,text,length);pending_size=length;pending_barrier=barrier;pending_id=id;return 1;
 }
 if(type==RESIZE){
  if(n!=40||!u16(p+32)||!u16(p+34))return 0;
  struct winsize ws={(unsigned short)u16(p+32),(unsigned short)u16(p+34),(unsigned short)u16(p+36),(unsigned short)u16(p+38)};
  unsigned char b[33];memcpy(b,incarnation,32);b[32]=(unsigned char)(ioctl(master,TIOCSWINSZ,&ws)==0);return enqueue(RESIZE_RESULT,b,sizeof(b));
 }
 if(type==TEST_CONTROL_LOSS){if(n!=32)return 0;close_control("TEST_CONTROL_LOST");return 1;}
 return 0;
}
static void receive_native(void){
 unsigned char data[20001];union{struct cmsghdr align;unsigned char b[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))];} ancillary;
 struct iovec io={data,20000};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=ancillary.b;msg.msg_controllen=sizeof(ancillary);
 ssize_t n=recvmsg(control,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);if(n<0&&(errno==EAGAIN||errno==EINTR))return;
 int credentials=0,rights=0;
 for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)){
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS){rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);int *fds=(int *)CMSG_DATA(c);for(size_t i=0;i<count;i++)close(fds[i]);}
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_CREDENTIALS&&c->cmsg_len==CMSG_LEN(sizeof(struct ucred))){struct ucred *u=(struct ucred *)CMSG_DATA(c);credentials++;if(u->pid!=child||u->uid!=getuid())credentials=-100;}
 }
 if(n<=0||(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC))||rights||credentials!=1||memchr(data,0,(size_t)n)){close_control("NATIVE_PEER_OR_FRAME_LOST");return;}
 data[n]=0;char *first=strchr((char *)data,'|'),*second=first?strchr(first+1,'|'):NULL,*third=second?strchr(second+1,'|'):NULL;
 if(!third){close_control("NATIVE_FORMAT_LOST");return;}
 char sid[17],role[16];unsigned long long epoch,sequence,context,generation;int used=0;
 if(sscanf(second+1,"%16[0-9a-f],%llu,%llu,%llu,%llu,%15[A-Z]%n",sid,&epoch,&sequence,&context,&generation,role,&used)!=6||second+1+used!=third||strlen(sid)!=16||sequence!=native_seq+1||sequence>LIMIT||epoch<native_epoch||epoch>LIMIT||context!=1||generation!=1||strcmp(role,"ACTIVE")){
  close_control("NATIVE_POSITION_LOST");return;
 }
 if(!native_seq){if(strncmp((char *)data,"READY|0|",8)||strcmp(third+1,"5.9.2-native7")){close_control("NATIVE_READY_LOST");return;}memcpy(native_session,sid,17);ready=1;}
 else if(strcmp(native_session,sid)){close_control("NATIVE_SESSION_LOST");return;}
 native_seq=sequence;native_epoch=epoch;
 if((test_flags&2)&&!strncmp((char *)data,"CD_RESULT|",10)){test_flags&=~2U;return;} /* TEST ONLY relay loss => later sequence gap */
 if((test_flags&64)&&!strncmp((char *)data,"CD_CONSUMED|",12)){test_flags&=~64U;return;}
 if(!enqueue(NATIVE,data,(size_t)n))close_control("NATIVE_DELIVERY_LOST");
}
int main(int argc,char **argv){
 if(argc!=5)return 64;
 signal(SIGPIPE,SIG_IGN);signal(SIGHUP,SIG_IGN);
 if(nonblock(0)||nonblock(1))return 65;
 unsigned char frame[HEADER+MAX_PAYLOAD];size_t have=0,need=HEADER;int header_ok=0;unsigned type=0;size_t length=0;
 for(;;){
  struct input *next=NULL;for(int i=0;i<INPUT_CAP;i++){if(inputs[i].id&&inputs[i].state==1&&(!next||inputs[i].id<next->id))next=&inputs[i];report_input(&inputs[i]);}
  struct pollfd fds[4]={{peer_gone?-1:0,POLLIN,0},{peer_gone?-1:1,out_count?POLLOUT:0,0},{(!pty_eof&&(!peer_gone||next))?master:-1,(short)((master>=0&&!pty_eof&&out_count<OUT_CAP-4&&!peer_gone?POLLIN:0)|(master>=0&&next?POLLOUT:0)),0},{control,control>=0&&out_count<OUT_CAP?POLLIN:0,0}};
  int result=poll(fds,4,20);if(result<0&&errno!=EINTR)peer_gone=1;
  /* Drain ordered ingress/cancels before forwarding pending native CD. */
  if(!peer_gone&&(fds[0].revents&(POLLIN|POLLHUP|POLLERR))){
   for(int batch=0;batch<32;batch++){
    ssize_t n=read(0,frame+have,need-have);
    if(n<0&&(errno==EAGAIN||errno==EINTR))break;
    if(n<=0){peer_gone=1;break;}have+=(size_t)n;
    if(have!=need)continue;
    if(!header_ok){
     type=u16(frame+6);length=u32(frame+8);uint64_t serial=u64(frame+12);
     if(memcmp(frame,"FXH1",4)||u16(frame+4)!=1||type<HELLO||type>TEST_CONTROL_LOSS||length>MAX_PAYLOAD||serial!=in_serial+1||serial>LIMIT){peer_gone=1;break;}
     in_serial=serial;header_ok=1;need=HEADER+length;if(length)continue;
    }
    if(!handle(type,frame+HEADER,length,argv)){peer_gone=1;break;}have=0;need=HEADER;header_ok=0;
   }
  }
  if(next&&(fds[2].revents&POLLOUT)){
   ssize_t n=write(master,next->bytes,next->size);next->state=n==(ssize_t)next->size?2:3;report_input(next); /* NEVER replay a short/error write */
  }
  if(peer_gone&&!peer_retired){close(0);close(1);close(2);peer_retired=1;}
  if(peer_gone&&control>=0)close_control("OUTER_CHANNEL_LOST");
  flush_control();
  if(control>=0&&(fds[3].revents&(POLLIN|POLLHUP|POLLERR)))receive_native();
  if(master>=0&&!pty_eof&&out_count<OUT_CAP-4&&(fds[2].revents&(POLLIN|POLLHUP|POLLERR))&&!peer_gone){
   unsigned char data[16384];ssize_t n=read(master,data,sizeof(data));
   if(n>0){if(!enqueue(DATA,data,(size_t)n))peer_gone=1;}
   else if(n==0||(n<0&&errno==EIO))pty_eof=1;
   else if(errno!=EAGAIN&&errno!=EINTR)pty_eof=1;
  }
  if(!peer_gone&&out_count&&(fds[1].revents&(POLLOUT|POLLERR|POLLHUP))){
   struct packet *p=&outgoing[out_head];ssize_t n=write(1,p->bytes+p->offset,p->size-p->offset);
   if(n>0){p->offset+=(size_t)n;if(p->offset==p->size){memset(p,0,sizeof(*p));out_head=(out_head+1)%OUT_CAP;out_count--;}}
   else if(n==0||(errno!=EAGAIN&&errno!=EINTR))peer_gone=1;
  }
  if(forger>0&&waitpid(forger,NULL,WNOHANG)==forger)forger=-1;
  if(child>0&&!parent_done&&waitpid(child,&exit_status,WNOHANG)==child){parent_done=1;unsigned char b[37];memcpy(b,incarnation,32);b[32]=(unsigned char)(WIFEXITED(exit_status)?1:2);p32(b+33,(unsigned)(WIFEXITED(exit_status)?WEXITSTATUS(exit_status):WTERMSIG(exit_status)));if(!peer_gone&&!enqueue(EXIT_FRAME,b,sizeof(b)))peer_gone=1;}
  if(!started&&peer_gone)return 66;
  /* No kill on lost channel. H1 fixture owner must explicitly terminate retained work.
   * Parent exit/PTY EOF are observations, never whole-process-tree retirement proof. */
  if(parent_done&&(pty_eof||peer_gone)&&(!out_count||peer_gone))return 0;
 }
}
