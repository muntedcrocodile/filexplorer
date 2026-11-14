/* SPDX-License-Identifier: Apache-2.0
 * S8 distinct explicitly selected protocol; actual original-native snapshot and bounded observation custody. Manual service only.
 * Queries cannot acquire a controller, send input/CD, or mint mapping authority.
 */
#define _GNU_SOURCE
#include "wire.h"
#include "../ssh-custodian-s5-retirement/source.h"
#include "../ssh-custodian-s5-retirement/journal.h"
#include "../ssh-custodian-s5-retirement/writer.h"
#include "../ssh-custodian-s5-retirement/output.h"
#include "../ssh-custodian-s5-retirement/retirement.h"
#include <limits.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/random.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#define QUEUE 128
#define INPUTS 64
#define OUTPUT_BYTES (1024U*1024U)
struct packet {size_t n;unsigned type,control_refs,attachment_refs;unsigned char bytes[FXC_PACKET];};
struct input {uint64_t id,intent,generation;unsigned origin,state,report;size_t size;unsigned char origin_attachment[32];uint64_t origin_generation;unsigned char bytes[16384];};
static struct fxc_source source;
static struct fxc_journal journal;
static struct fxc_writer writer;
static uint64_t open_write,native_high;
enum {RESERVING=1,ID_READY,CONTROL_HELD,ADMITTING,WAIT_INPUT,SENT,FINAL_PENDING,FINAL_READY,ACK_PENDING,ACK_SENT,CONSUMED_PENDING,CONSUMED_READY,LOCAL_PENDING,LOCAL_READY};
struct retirement_call {unsigned phase;uint64_t correlation,peer,write;};
struct control {struct retirement_call retirement;uint64_t correlation,native,write,barrier;unsigned stage,reported,cancel,local,final_known,consumed_known;
 size_t request_size,final_size;unsigned char origin_attachment[32];uint64_t origin_generation;
 unsigned char request[14001],final[14001];};
static struct control controls[16];
struct attachment {struct retirement_call retirement;unsigned stage,reported;uint64_t correlation,peer,notify_peer,write;unsigned char bytes[256];};
static struct attachment attachments[16];
static struct fxr_ledger retired_controls,retired_attachments;
static uint64_t control_request_high;
struct native_snapshot {
 unsigned phase,send_unknown;uint64_t id,correlation,peer,generation,before_native,input,at_cursor,native_sequence,sent_peer,sent_generation,ack_correlation,ack_peer;
 size_t size;unsigned char nonce[32],bytes[20001];
};
static struct native_snapshot snapshots[16],*pending_native_snapshot;
static uint64_t snapshot_high;static int native_anchored=1;


struct native_event {size_t size;uint64_t write;struct control *operation;unsigned action;unsigned char bytes[20001];struct native_snapshot *snapshot;};
static struct native_event native_events[64];static unsigned native_head,native_count;static int native_delivery_lost;
static uint64_t first_unknown_input;
static struct packet outgoing[QUEUE];static unsigned head,count;static size_t output_bytes;
static struct input inputs[INPUTS];static size_t input_bytes;
static struct fxc_output output;
static uint64_t source_input,last_input,cursor,in_serial,out_serial,open_correlation;
static uint64_t data_next=1,controller_generation=1,peer_incarnation,source_request_high;
static unsigned char service_id[32],source_id[32],attachment_id[32],policy_id[16],open_payload[24];
static int failed_peer[4],failed_peers,peer_close_unknown;
static int peer=-1,greeted,owns_source,ready,open_reported,start_unknown,parent_reported,pty_reported,control_reported;
static pid_t peer_pid;static uid_t peer_uid;static uint64_t start_time;
static int random_bytes(unsigned char *p,size_t n){size_t at=0;while(at<n){ssize_t k=getrandom(p+at,n-at,0);if(k<=0)return 0;at+=(size_t)k;}return fxc_nonzero(p,n);}
static uint64_t monotonic_ms(void){struct timespec t;if(clock_gettime(CLOCK_MONOTONIC,&t))return 0;return (uint64_t)t.tv_sec*1000+(unsigned)t.tv_nsec/1000000;}
static int enqueue(unsigned type,uint64_t id,const unsigned char *body,size_t size,int assigned){
 if(peer<0||count==QUEUE||out_serial==FXC_LIMIT||cursor==FXC_LIMIT||size>FXC_MAX_BODY-FXC_ENVELOPE)return 0;
 struct packet *p=&outgoing[(head+count)%QUEUE];p->control_refs=p->attachment_refs=0;p->n=FXC_HEADER+FXC_ENVELOPE+size;p->type=type;
 if(!fxc_make_header(p->bytes,type,FXC_ENVELOPE+size,++out_serial))return 0;
 struct fxc_envelope e;memset(&e,0,sizeof(e));memcpy(e.service,service_id,32);e.correlation=id;e.cursor=assigned?++cursor:0;
 if(assigned){memcpy(e.source,source_id,32);memcpy(e.attachment,attachment_id,32);e.generation=controller_generation;}
 fxc_envelope_write(p->bytes+FXC_HEADER,&e);if(size)memcpy(p->bytes+FXC_HEADER+FXC_ENVELOPE,body,size);count++;
 for(unsigned i=0;i<16;i++){
  if(controls[i].correlation&&(id==controls[i].correlation||type==FXC_SOURCE_STATUS||(type==FXC_CONTROL_STATUS&&size>=48&&fxc_u64(body+40)==controls[i].native)))p->control_refs|=1U<<i;
  if(attachments[i].correlation&&(id==attachments[i].correlation||((type==FXC_ATTACH_RESULT||type==FXC_ATTACH_STATUS||type==FXC_ATTACH_CONSUMED)&&size==257&&fxc_u64(body+177)==attachments[i].correlation)))p->attachment_refs|=1U<<i;
 }
 if(type==FXC_DATA)output_bytes+=size-8;
 return 1;
}
static void close_peer_once(int actual){
 if(close(actual)){
  peer_close_unknown=1;
  if(failed_peers<4)failed_peer[failed_peers++]=actual;else abort();
  /* Logical actual descriptor custody only, NEVER retry or infer kernel openness. */
 }
}
static void detach(void){
 native_anchored=0; /* Never clear the actual pending native-query pointer on transport loss. */
 if(peer>=0){int actual=peer;peer=-1;close_peer_once(actual);}
 /* All actual PTY-read bytes already belong to the bounded output ledger.
  * Dropping transport copies neither consumes nor silently loses retention. */
 head=count=0;output_bytes=0;
 for(unsigned i=0;i<INPUTS;i++)if(inputs[i].state>=2)inputs[i].report=1;
 greeted=owns_source=0;
 /* Delivered-to-bridge is NOT delivered-to-SSH-client. Re-delivery requires an
  * explicit output query; it is never an instruction to replay terminal display. */
}
static void refusal(unsigned kind,uint64_t id,unsigned reason){unsigned char body[4];fxc_p16(body,kind);fxc_p16(body+2,reason);if(!enqueue(FXC_REFUSED_NO_SEND,id,body,4,owns_source))detach();}
static int same_source(const struct fxc_envelope *e){return owns_source&&e->generation==controller_generation&&!memcmp(e->service,service_id,32)&&!memcmp(e->source,source_id,32)&&!memcmp(e->attachment,attachment_id,32)&&e->correlation>0&&e->cursor<=cursor;}
static struct input *input_id(uint64_t id){for(unsigned i=0;i<INPUTS;i++)if(inputs[i].id==id)return &inputs[i];return NULL;}
static void result_input(struct input *p){
 if(!p->report||p->state<2||count>=QUEUE-4||peer<0||!owns_source)return;
 unsigned char b[13];b[0]=(unsigned char)(p->state==2?1:2);fxc_p32(b+1,(unsigned)p->size);fxc_p64(b+5,p->generation);
 if(p->origin_generation!=controller_generation||memcmp(p->origin_attachment,attachment_id,32)){
  unsigned char old[61];memcpy(old,p->origin_attachment,32);fxc_p64(old+32,p->origin_generation);fxc_p64(old+40,p->id);memcpy(old+48,b,13);
  if(enqueue(FXC_OLD_INPUT,p->id,old,sizeof(old),1))p->report=0;
 }else if(enqueue(FXC_INPUT_RESULT,p->id,b,sizeof(b),1))p->report=0;
}
static int open_result(void){
 if(!ready||!owns_source||open_reported)return 1;
 unsigned char b[17];b[0]=1;memcpy(b+1,source.native_session,16);
 if(!enqueue(FXC_OPEN_RESULT,open_correlation,b,sizeof(b),1))return 0;
 open_reported=1;return 1;
}
#include "../ssh-custodian-s7-snapshot/snapshot.inc"
#include "../ssh-custodian-s7-snapshot/control.inc"
#include "../ssh-custodian-s5-retirement/query.inc"
#include "../ssh-custodian-s7-snapshot/attach.inc"
#include "../ssh-custodian-s5-retirement/output.inc"
#include "../ssh-custodian-s5-retirement/retire.inc"
static int handle(unsigned type,const unsigned char *p,size_t size){
 if(type==FXC_HELLO){
  if(greeted||!fxc_hello_request_valid(p,size))return 0;
  greeted=1;
  unsigned char reply[FXC_HELLO_REPLY_BYTES];fxc_hello_reply(reply,p,policy_id,1); /* Fixed S8 namespace; no witness/reference-release capability. */
  return enqueue(FXC_HELLO_REPLY,0,reply,sizeof(reply),0);
 }
 struct fxc_envelope e;if(!greeted||!fxc_envelope_read(p,size,&e)||memcmp(e.service,service_id,32))return 0;
 const unsigned char *body=p+FXC_ENVELOPE;size_t n=size-FXC_ENVELOPE;
 if(type>=FXC_SOURCE_SNAPSHOT&&type<=FXC_SNAPSHOT_QUERY)return snapshot_request(type,&e,body,n);
 if(type>=FXC_CONTROL_RETIRE&&type<=FXC_RETIRE_QUERY)return retirement_request(type,&e,body,n);
 if(type==FXC_SOURCE_QUERY)return source_query(&e,body,n);
 if(type>=FXC_OUTPUT_QUERY&&type<=FXC_OUTPUT_QUERY_STATE)return output_request(type,&e,body,n);
 if(type==FXC_ATTACH||type==FXC_ATTACH_CONSUME||type==FXC_ATTACH_QUERY)return attachment_request(type,&e,body,n);
 if(type==FXC_OPEN_NEW){
  if(e.generation||fxc_nonzero(e.source,32)||fxc_nonzero(e.attachment,32)||!e.correlation)return 0;
  if(open_write||source.started){
   if(owns_source&&open_correlation==e.correlation&&!memcmp(open_payload,body,24))return open_result();
   refusal(type,e.correlation,6);return 1;
  }
  if(journal.phase||journal.held){refusal(type,e.correlation,12);return 1;}
  unsigned short dimensions[4];for(unsigned i=0;i<4;i++)dimensions[i]=(unsigned short)fxc_u16(body+2*i);
  if(!dimensions[0]||!dimensions[1]||!fxc_nonzero(body+8,16))return 0;
  source_request_high=e.correlation;open_correlation=e.correlation;memcpy(open_payload,body,24);
  if(!random_bytes(source_id,32)||!random_bytes(attachment_id,32)){refusal(type,e.correlation,12);return 1;}
  owns_source=1;native_anchored=1; /* Only the original new source has a genuine initial READY stream. */
  open_write=fxc_writer_epoch(&writer,service_id,source_id);
  if(!open_write){start_unknown=1;refusal(type,e.correlation,11);}
  return 1;
 }
 if(!same_source(&e)||!ready)return 0;
 if(e.correlation>source_request_high)source_request_high=e.correlation;
 if(type==FXC_RESERVE_CONTROL){
  if(body[0]!=1||!native_anchored||writer.held||source.control_lost){refusal(type,e.correlation,12);return 1;}
  struct control *slot=NULL;
  for(unsigned i=0;i<16;i++){
   if(controls[i].correlation==e.correlation){
    if(controls[i].retirement.phase){refusal(type,e.correlation,12);return 1;}
    if(!controls[i].retirement.phase&&controls[i].stage!=RESERVING&&controls[i].stage!=CONTROL_HELD){unsigned char b[8];fxc_p64(b,controls[i].native);return enqueue(FXC_CONTROL_ID,e.correlation,b,8,1);}
    return 1;
   }
   if(!controls[i].correlation&&!slot)slot=&controls[i];
  }
  if(e.correlation<=control_request_high){refusal(type,e.correlation,15);return 1;}
  control_request_high=e.correlation;
  struct fxr_ledger proposal=retired_controls;
  if(!slot||!fxr_issue(&proposal,native_high+1)){refusal(type,e.correlation,6);return 1;}
  slot->correlation=e.correlation;slot->native=native_high+1;slot->stage=1;
  memcpy(slot->origin_attachment,e.attachment,32);slot->origin_generation=e.generation;
  slot->write=fxc_writer_control(&writer,&e,slot->native,source.native_session);
  if(!slot->write){memset(slot,0,sizeof(*slot));refusal(type,e.correlation,6);}
  else{native_high++;retired_controls=proposal;}
  return 1;
 }
 if(type==FXC_CONTROL||type==FXC_CONTROL_CONSUME)return control_request(type,&e,body,n);
 if(type==FXC_INPUT){
  unsigned origin=body[0];uint64_t intent=fxc_u64(body+1);size_t bytes=n-9;
  if(origin>5||!intent||intent>FXC_LIMIT)return 0;
  struct input *existing=input_id(e.correlation);
  if(existing){if(existing->intent!=intent||existing->origin!=origin||existing->size!=bytes||memcmp(existing->bytes,body+9,bytes)){refusal(type,e.correlation,15);return 1;}existing->report=1;result_input(existing);return 1;}
  if(e.correlation<=last_input||source_input==FXC_LIMIT){refusal(type,e.correlation,15);return 1;}
  struct input *slot=NULL;for(unsigned i=0;i<INPUTS;i++)if(!inputs[i].id){slot=&inputs[i];break;}
  if(!slot||bytes>OUTPUT_BYTES-input_bytes){refusal(type,e.correlation,6);return 1;}
  last_input=e.correlation;memcpy(slot->origin_attachment,attachment_id,32);slot->origin_generation=controller_generation;slot->id=e.correlation;slot->intent=intent;slot->origin=origin;slot->size=bytes;slot->generation=++source_input;slot->state=1;slot->report=1;
  memcpy(slot->bytes,body+9,bytes);input_bytes+=bytes;return 1;
 }
 if(type==FXC_INPUT_ACK){
  struct input *slot=input_id(e.correlation);
  if(!slot||slot->state!=2||body[0]!=1||fxc_u32(body+1)!=slot->size||fxc_u64(body+5)!=slot->generation){refusal(type,e.correlation,15);return 1;}
  unsigned char b[12];fxc_p32(b,(unsigned)slot->size);fxc_p64(b+4,slot->generation);
  if(!enqueue(FXC_INPUT_CONSUMED,e.correlation,b,sizeof(b),1))return 0;
  volatile unsigned char *wipe=slot->bytes;for(size_t i=0;i<slot->size;i++)wipe[i]=0;input_bytes-=slot->size;memset(slot,0,sizeof(*slot));return 1;
 }
 if(type==FXC_RESIZE){unsigned short dimensions[4];for(unsigned i=0;i<4;i++)dimensions[i]=(unsigned short)fxc_u16(body+2*i);unsigned char b=(unsigned char)fxc_source_resize(&source,dimensions);return enqueue(FXC_RESIZE_RESULT,e.correlation,&b,1,1);}
 refusal(type,e.correlation,16);return 1; /* no invented native CD/handoff/namespace authority */
}
static int receive_peer(unsigned char bytes[FXC_PACKET]){
 union{struct cmsghdr align;unsigned char bytes[CMSG_SPACE(sizeof(struct ucred))+CMSG_SPACE(16*sizeof(int))];} ancillary;
 struct iovec io={bytes,FXC_PACKET};struct msghdr msg;memset(&msg,0,sizeof(msg));msg.msg_iov=&io;msg.msg_iovlen=1;msg.msg_control=ancillary.bytes;msg.msg_controllen=sizeof(ancillary);
 ssize_t n=recvmsg(peer,&msg,MSG_DONTWAIT|MSG_CMSG_CLOEXEC);if(n<0&&(errno==EAGAIN||errno==EINTR))return 0;
 int credentials=0,rights=0;
 for(struct cmsghdr *c=CMSG_FIRSTHDR(&msg);c;c=CMSG_NXTHDR(&msg,c)){
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_RIGHTS){rights=1;size_t count=(c->cmsg_len-CMSG_LEN(0))/sizeof(int);int *fds=(int *)CMSG_DATA(c);for(size_t i=0;i<count;i++)(void)close(fds[i]);}
  if(c->cmsg_level==SOL_SOCKET&&c->cmsg_type==SCM_CREDENTIALS&&c->cmsg_len==CMSG_LEN(sizeof(struct ucred))){struct ucred *u=(struct ucred *)CMSG_DATA(c);credentials++;if(u->pid!=peer_pid||u->uid!=peer_uid)credentials=-100;}
 }
 if(n<=0||(msg.msg_flags&(MSG_TRUNC|MSG_CTRUNC))||rights||credentials!=1)return -1;
 return (int)n;
}
int main(int argc,char **argv){
 fxc_source_init(&source);fxc_journal_init(&journal);fxc_writer_init(&writer);fxo_init(&output);
 if(argc==3&&!strcmp(argv[1],"--initialize"))return fxc_journal_initialize(&journal,argv[2])?0:65;
 if(argc!=8||strlen(argv[2])>=sizeof(((struct sockaddr_un *)0)->sun_path)||strlen(argv[7])!=32)return 64;
 for(unsigned i=0;i<16;i++){char pair[3]={argv[7][2*i],argv[7][2*i+1],0};if(strspn(pair,"0123456789abcdef")!=2)return 64;policy_id[i]=(unsigned char)strtoul(pair,NULL,16);}
 if(!fxc_nonzero(policy_id,16)||!random_bytes(service_id,32)||!fxc_journal_open(&journal,argv[1]))return 65;
 if(!fxc_writer_open(&writer,&journal))return 69;
 struct stat info;char parent[108];strcpy(parent,argv[2]);char *slash=strrchr(parent,'/');if(!slash||slash==parent)return 66;*slash=0;
 if(lstat(parent,&info)||!S_ISDIR(info.st_mode)||info.st_uid!=getuid()||(info.st_mode&077))return 66;
 int listener=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC|SOCK_NONBLOCK,0);if(listener<0)return 67;
 struct sockaddr_un address;memset(&address,0,sizeof(address));address.sun_family=AF_UNIX;strcpy(address.sun_path,argv[2]);
 if(bind(listener,(struct sockaddr *)&address,sizeof(address))||chmod(argv[2],0600)||listen(listener,2))return 68;
 signal(SIGPIPE,SIG_IGN);struct fxc_policy policy={argv[3],argv[4],argv[5],argv[6]};
 for(;;){
  fxc_writer_pump(&writer);
  if(open_write&&!source.started&&!start_unknown){
   unsigned result=fxc_writer_result(&writer,open_write);
   if(result==1){
    journal.phase=1;memcpy(journal.service,service_id,32);memcpy(journal.source,source_id,32);journal.input_high=FXC_LIMIT;
    if(!fxc_writer_consume(&writer,open_write))abort();
    unsigned short dimensions[4];for(unsigned i=0;i<4;i++)dimensions[i]=(unsigned short)fxc_u16(open_payload+2*i);
    start_time=monotonic_ms();
    if(!fxc_source_start(&source,&policy,dimensions))start_unknown=1;
   }else if(result==2)start_unknown=1;
   if(start_unknown&&peer>=0&&owns_source){unsigned char b[4];fxc_p16(b,FXC_OPEN_NEW);fxc_p16(b+2,2);if(!enqueue(FXC_UNKNOWN,open_correlation,b,4,1))detach();}
  }
  attachment_tick();control_tick();native_deliver();retirement_tick();snapshot_tick();
  struct input *next=NULL;for(unsigned i=0;i<INPUTS;i++){if(inputs[i].id&&inputs[i].state==1&&(!next||inputs[i].generation<next->generation))next=&inputs[i];result_input(&inputs[i]);}
  struct pollfd fds[4]={{peer_close_unknown?-1:listener,POLLIN,0},{peer,(short)(POLLIN|(count?POLLOUT:0)),0},
   {source.pty_eof&&!next?-1:source.master,(short)((!source.pty_eof&&count<QUEUE-4&&fxo_room(&output)>0?POLLIN:0)|(next?POLLOUT:0)),0},
   {count<QUEUE-4&&native_count<64&&!native_delivery_lost?source.control:-1,POLLIN,0}};
  int status=poll(fds,4,20);if(status<0&&errno!=EINTR)detach();
  if(fds[0].revents&POLLIN){
   int actual=accept4(listener,NULL,NULL,SOCK_CLOEXEC|SOCK_NONBLOCK);
   if(actual>=0){
    if(peer>=0)close_peer_once(actual);
    else{struct ucred u;socklen_t size=sizeof(u);int yes=1;
     if(getsockopt(actual,SOL_SOCKET,SO_PEERCRED,&u,&size)||size!=sizeof(u)||u.uid!=getuid()||u.pid<=0||setsockopt(actual,SOL_SOCKET,SO_PASSCRED,&yes,sizeof(yes)))close_peer_once(actual);
     else{if(peer_incarnation==FXC_LIMIT)abort();peer_incarnation++;peer=actual;peer_pid=u.pid;peer_uid=u.uid;greeted=owns_source=0;in_serial=out_serial=0;head=count=0;output_bytes=0;}
    }
   }
  }
  if(peer>=0&&(fds[1].revents&(POLLIN|POLLHUP|POLLERR))){
   for(unsigned batch=0;batch<32&&peer>=0;batch++){
    unsigned char bytes[FXC_PACKET];int n=receive_peer(bytes);if(n<0){detach();break;}if(!n)break;
    struct fxc_header h;if(n<(int)FXC_HEADER||!fxc_header(bytes,FXC_HEADER,1,in_serial,&h)||(size_t)n!=FXC_HEADER+h.length){detach();break;}
    in_serial=h.serial;if(!handle(h.type,bytes+FXC_HEADER,h.length)){detach();break;}
   }
  }
  if(next&&(fds[2].revents&(POLLOUT|POLLHUP|POLLERR))){next->state=fxc_source_input(&source,next->bytes,next->size)?2:3;if(next->state==3&&!first_unknown_input)first_unknown_input=next->generation;result_input(next);}
  if(source.control>=0&&(fds[3].revents&(POLLIN|POLLHUP|POLLERR))){
   unsigned char native[20001];int n=fxc_source_native(&source,native);
   if(n>0){if(!ready){ready=1;if(!open_result())detach();}if(!native_ingress(native,(size_t)n))native_delivery_lost=1;}
  }
  if(source.master>=0&&!source.pty_eof&&(fds[2].revents&(POLLIN|POLLHUP|POLLERR))&&count<QUEUE-4&&fxo_room(&output)>0){
   unsigned char bytes[16392];size_t wanted=fxo_room(&output);if(wanted>16384)wanted=16384;
   ssize_t n=read(source.master,bytes+8,wanted);
   if(n>0){
    fxc_p64(bytes,output.next);if(!fxo_append(&output,bytes+8,(size_t)n))abort();data_next=output.next;
    if(peer>=0&&owns_source){if(!enqueue(FXC_DATA,0,bytes,(size_t)n+8,1))detach();}
   }
   else if(n==0||(n<0&&errno==EIO))source.pty_eof=1;
  }
  if(peer>=0&&count&&(fds[1].revents&POLLOUT)){
   struct packet *p=&outgoing[head];ssize_t n=send(peer,p->bytes,p->n,MSG_DONTWAIT|MSG_NOSIGNAL);
   if(n==(ssize_t)p->n){snapshot_sent(p);output_sent(p);if(p->type==FXC_DATA)output_bytes-=p->n-FXC_HEADER-FXC_ENVELOPE-8;memset(p,0,sizeof(*p));head=(head+1)%QUEUE;count--;}
   else if(n>=0||(errno!=EAGAIN&&errno!=EINTR))detach();
  }
  fxc_source_reap(&source);
  if(source.control_lost&&!control_reported&&peer>=0&&owns_source){unsigned char b[5]={(unsigned char)(source.parent_exited?2:1),(unsigned char)(source.pty_eof?2:1),2,0,13};if(enqueue(FXC_SOURCE_STATE,0,b,5,1))control_reported=1;}
  if(source.parent_exited&&!parent_reported&&peer>=0&&owns_source){unsigned char b[5]={2,(unsigned char)(source.pty_eof?2:1),(unsigned char)(source.control_lost?2:1),0,0};if(enqueue(FXC_SOURCE_STATE,0,b,5,1))parent_reported=1;}
  if(source.pty_eof&&!pty_reported&&peer>=0&&owns_source){unsigned char b[5]={(unsigned char)(source.parent_exited?2:1),2,(unsigned char)(source.control_lost?2:1),0,0};if(enqueue(FXC_SOURCE_STATE,0,b,5,1))pty_reported=1;}
  if(source.started&&!ready&&!start_unknown&&monotonic_ms()-start_time>=10000){unsigned char b[4];fxc_p16(b,FXC_OPEN_NEW);fxc_p16(b+2,2);if(enqueue(FXC_UNKNOWN,open_correlation,b,4,1))start_unknown=1;}
 }
}
