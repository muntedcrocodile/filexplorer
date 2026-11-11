/* SPDX-License-Identifier: Apache-2.0 — H2 HOST PROOF, NOT a file server.
 * Only the exact private EXTENDED request is consumed. Every other input byte
 * is forwarded to the SAME unchanged pinned sftp-server, including unknown ops.
 * No file handler, output-packet size cap, resynchronisation, or automatic replay.
 */
#define _GNU_SOURCE
#include "namespace.h"
#include "relay.h"
#include <stdlib.h>
#include <sys/wait.h>
static struct fx_queue tochild,toclient;
static unsigned char prefix[512],saved_request[FX_REQUEST+4],saved_report[FX_REPORT+9],pending[FX_REPORT+9];
static size_t have,want=5,remaining,pending_size;
static int ordinary,version,slot;static uint64_t produced,delivered,version_end;
static unsigned char out_header[5];static size_t out_have,out_remaining;
static int witness(struct fx_sample *s){
 if(pending_size)return -1;
 fx_p32(pending,FX_REPORT+5);pending[4]=201;memcpy(pending+5,prefix+5,4);
 if(slot&&!memcmp(saved_request,prefix,sizeof(saved_request))){memcpy(pending,saved_report,sizeof(pending));}
 else {
  fx_report(s,prefix+45,pending+9);
  if(slot||ordinary||!version){fx_p32(pending+13,FX_REFUSED);fx_p32(pending+29,slot?FX_REASON_SLOT:FX_REASON_TRAFFIC);}
  else{memcpy(saved_request,prefix,sizeof(saved_request));memcpy(saved_report,pending,sizeof(pending));slot=1;}
 }
 pending_size=sizeof(pending);have=0;want=5;remaining=0;return 0;
}
static int forward_prefix(void){
 unsigned type=prefix[4];if(type!=1)ordinary=1;
 if(fx_append(&tochild,prefix,have))return -1;
 remaining=(size_t)fx_u32(prefix)+4-have;have=0;want=5;return 0;
}
static int input_byte(struct fx_sample *s,unsigned char b){
 if(remaining){tochild.b[tochild.n++]=b;remaining--;return 0;}
 prefix[have++]=b;if(have!=want)return 0;
 if(want==5){unsigned len=fx_u32(prefix);if(!len||len>256*1024)return -1;
  if(prefix[4]!=200||len<9)return forward_prefix();
  want=13;
 }else if(want==13){if(fx_u32(prefix+9)!=32||fx_u32(prefix)<41)return forward_prefix();want=45;}
 else if(want==45){if(memcmp(prefix+13,FX_NAME,32))return forward_prefix();if(fx_u32(prefix)!=FX_REQUEST)return -1;want=FX_REQUEST+4;}
 else return witness(s);
 return 0;
}
static int child_byte(unsigned char b){
 toclient.b[toclient.n++]=b;produced++;
 if(out_remaining){out_remaining--;if(!out_remaining&&out_header[4]==2)version_end=produced;return 0;}
 out_header[out_have++]=b;if(out_have==5){uint32_t len=fx_u32(out_header);if(!len)return -1;out_remaining=(size_t)len-1;out_have=0;if(!out_remaining&&out_header[4]==2)version_end=produced;}
 return 0;
}
int main(void){
 struct fx_sample sample;int in=-1,out=-1,rc=1,input_eof=0,output_eof=0;signal(SIGPIPE,SIG_IGN);
 if(fx_prepare(&sample,0)||fx_spawn(&sample,&in,&out,0))return 2;
 if(fx_nb(0)||fx_nb(1)||fx_nb(in)||fx_nb(out))goto done;
 for(;;){
  if(pending_size&&!out_have&&!out_remaining&&FX_CAP-toclient.n>=pending_size){fx_append(&toclient,pending,pending_size);produced+=pending_size;pending_size=0;}
  if(input_eof&&!tochild.n&&in>=0){close(in);in=-1;}
  if(output_eof&&!toclient.n){rc=0;break;}
  struct pollfd p[4]={{(!input_eof&&!pending_size&&FX_CAP-tochild.n>=16384+512)?0:-1,POLLIN,0},
   {(!output_eof&&FX_CAP-toclient.n>=16384)?out:-1,POLLIN,0},{tochild.n?in:-1,POLLOUT,0},{1,toclient.n?POLLOUT:0,0}};
  if(poll(p,4,-1)<0){if(errno==EINTR)continue;break;}
  if(p[3].revents&(POLLERR|POLLHUP|POLLNVAL))break;
  if(p[3].revents&(POLLOUT|POLLERR|POLLHUP)){size_t before=toclient.n;if(fx_flush(&toclient,1))break;delivered+=before-toclient.n;if(version_end&&delivered>=version_end)version=1;}
  if((p[2].revents&(POLLOUT|POLLERR|POLLHUP))&&fx_flush(&tochild,in))break;
  unsigned char b[16384];ssize_t n;
  if(p[1].revents&(POLLIN|POLLHUP)){n=read(out,b,sizeof(b));if(n==0){output_eof=1;close(out);out=-1;if(out_have||out_remaining)break;}else if(n>0){for(ssize_t i=0;i<n;i++)if(child_byte(b[i]))goto done;}else if(errno!=EAGAIN&&errno!=EINTR)break;}
  if(p[0].revents&(POLLIN|POLLHUP)){/* One bounded read; pending witness stops further reads. */
   size_t count=remaining?(remaining<sizeof(b)?remaining:sizeof(b)):want-have;
   n=read(0,b,count);if(n==0){input_eof=1;if(have||remaining)break;}else if(n>0){for(ssize_t i=0;i<n;i++)if(input_byte(&sample,b[i]))goto done;}else if(errno!=EAGAIN&&errno!=EINTR)break;
  }
 }
done:
 if(in>=0)close(in);
 if(out>=0)close(out);
 fx_release(&sample);
 /* No kill, no claim that EOF means process death. Owned test teardown is external. */
 (void)waitpid(sample.child,NULL,WNOHANG);return rc;
}
