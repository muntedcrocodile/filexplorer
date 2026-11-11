/* SPDX-License-Identifier: Apache-2.0 — H2 HOST PROOF ONLY.
 * Prefix owns the actual fork of unchanged H1; later bytes remain opaque H1.
 */
#define _GNU_SOURCE
#include "namespace.h"
#include "relay.h"
#include <sys/wait.h>
static struct fx_queue a,b;
int main(void){
 signal(SIGPIPE,SIG_IGN);struct fx_sample s;unsigned char req[104],reply[FX_REPORT+8];int in=-1,out=-1,rc=1;
 if(fx_prepare(&s,1))return 2;
 if(fx_read_exact(0,req,sizeof(req))||memcmp(req,"FXW2",4)||fx_u32(req+4)!=96)return 3;
 if(fx_spawn(&s,&in,&out,1))return 4;
 memcpy(reply,"FXW2",4);fx_p32(reply+4,FX_REPORT);fx_report(&s,req+8,reply+8);
 if(fx_write_exact(1,reply,sizeof(reply)))goto done;
 if(fx_nb(0)||fx_nb(1)||fx_nb(in)||fx_nb(out))goto done;
 int eof=0,ended=0;
 for(;;){
  if(eof&&!a.n&&in>=0){close(in);in=-1;}if(ended&&!b.n){rc=0;break;}
  struct pollfd p[4]={{(!eof&&a.n<FX_CAP)?0:-1,POLLIN,0},{(!ended&&b.n<FX_CAP)?out:-1,POLLIN,0},{a.n?in:-1,POLLOUT,0},{1,b.n?POLLOUT:0,0}};
  if(poll(p,4,-1)<0){if(errno==EINTR)continue;break;}
  if(p[3].revents&(POLLERR|POLLHUP|POLLNVAL))break;
  if((p[3].revents&(POLLOUT|POLLERR|POLLHUP))&&fx_flush(&b,1))break;
  if((p[2].revents&(POLLOUT|POLLERR|POLLHUP))&&fx_flush(&a,in))break;
  if(p[0].revents&(POLLIN|POLLHUP)){ssize_t n=read(0,a.b+a.n,FX_CAP-a.n);if(n==0)eof=1;else if(n>0)a.n+=(size_t)n;else if(errno!=EAGAIN&&errno!=EINTR)break;}
  if(p[1].revents&(POLLIN|POLLHUP)){ssize_t n=read(out,b.b+b.n,FX_CAP-b.n);if(n==0){ended=1;close(out);out=-1;}else if(n>0)b.n+=(size_t)n;else if(errno!=EAGAIN&&errno!=EINTR)break;}
 }
done:
 if(in>=0)close(in);
 if(out>=0)close(out);
 fx_release(&s);(void)waitpid(s.child,NULL,WNOHANG);return rc;
}
