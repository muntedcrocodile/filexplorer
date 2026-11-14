/* SPDX-License-Identifier: Apache-2.0
 * Included only by the single actual source actor. No parser/stdin navigation.
 * Metadata child acknowledgements gate control effect/final/consume; raw input runs.
 */
static struct control *control_id(uint64_t correlation){for(unsigned i=0;i<16;i++)if(controls[i].correlation==correlation)return &controls[i];return NULL;}
static struct control *control_native(uint64_t id){for(unsigned i=0;i<16;i++)if(controls[i].native==id)return &controls[i];return NULL;}
static void control_unknown_reason(struct control *c,unsigned kind,unsigned reason){
 if(c->stage==CONTROL_HELD)return;
 c->stage=CONTROL_HELD;
 if(peer>=0&&owns_source){unsigned char b[4];fxc_p16(b,kind);fxc_p16(b+2,reason);if(!enqueue(FXC_UNKNOWN,c->correlation,b,4,1))detach();}
}
static void control_unknown(struct control *c,unsigned kind){control_unknown_reason(c,kind,11);}
static int native_send(struct control *c,const unsigned char *bytes,size_t n){
 if(writer.held||native_delivery_lost||source.control_lost||source.control<0)return 0;
 ssize_t result=send(source.control,bytes,n,MSG_DONTWAIT|MSG_NOSIGNAL);
 if(result==(ssize_t)n)return 1;
 control_unknown(c,FXC_CONTROL);return 0; /* partial/error/EINTR/EAGAIN no replay */
}
static int historical(struct control *c){
 unsigned char bytes[14050];memcpy(bytes,c->origin_attachment,32);fxc_p16(bytes+32,FXC_CONTROL);fxc_p64(bytes+34,c->correlation);fxc_p64(bytes+42,c->native);memcpy(bytes+50,c->final,c->final_size);
 return enqueue(FXC_HISTORICAL,c->correlation,bytes,50+c->final_size,1);
}
static const unsigned char *native_body(const unsigned char *text){
 const unsigned char *p=text;for(unsigned i=0;i<3;i++){p=(const unsigned char *)strchr((const char *)p,'|');if(!p)return NULL;p++;}return p;
}
static int control_request(unsigned type,const struct fxc_envelope *e,const unsigned char *body,size_t size){
 struct control *c=control_id(e->correlation);
 if(!c||c->retirement.phase||c->stage==RESERVING||(c->stage==CONTROL_HELD&&!c->final_known)){refusal(type,e->correlation,12);return 1;}
 if(type==FXC_CONTROL_CONSUME){
  if(c->consumed_known){unsigned char reply[14008];fxc_p64(reply,c->native);memcpy(reply+8,c->final,c->final_size);return enqueue(FXC_CONTROL_CONSUMED,c->correlation,reply,c->final_size+8,1);}
  if(writer.held||native_delivery_lost||source.control_lost){refusal(type,e->correlation,12);return 1;}
  if((c->stage!=FINAL_READY&&c->stage!=LOCAL_READY)||size!=c->final_size||memcmp(body,c->final,size)){refusal(type,e->correlation,15);return 1;}
  c->write=fxc_writer_record(&writer,5,c->native,body,size);c->stage=ACK_PENDING;if(!c->write)control_unknown(c,type);return 1;
 }
 if(size<9||size>14008||memchr(body+8,0,size-8))return 0;
 for(size_t i=8;i<size;i++)if(body[i]<32||body[i]>126)return 0;
 char request[14001];size_t n=size-8;memcpy(request,body+8,n);request[n]=0;
 char prefix[64];int k=snprintf(prefix,sizeof(prefix),"CD_REQUEST|%llu|",(unsigned long long)c->native);
 if(k<=0||k>=(int)sizeof(prefix))return 0;
 if(n>(size_t)k&&!memcmp(request,prefix,(size_t)k)){
  if(c->request_size){
   if(c->request_size!=n||memcmp(c->request,request,n)||c->barrier!=fxc_u64(body)){refusal(type,e->correlation,15);return 1;}
   if(c->final_known)return historical(c);
   return 1; /* actual pending/sent duplicate, no second send */
  }
  if(!native_anchored||writer.held||native_delivery_lost||source.control_lost){refusal(type,e->correlation,12);return 1;}
  if(c->stage!=ID_READY||fxc_u64(body)!=source_input){refusal(type,e->correlation,14);return 1;}
  // Native7 alone validates mapping/epoch/owner/safe phase; admission snapshot may
  // age under normal input while waiting. No process/prompt/OSC SAFE inference.
  c->barrier=fxc_u64(body);c->request_size=n;memcpy(c->request,request,n+1);
  c->write=fxc_writer_record(&writer,3,c->native,body,size);c->stage=ADMITTING;if(!c->write)control_unknown(c,type);return 1;
 }
 k=snprintf(prefix,sizeof(prefix),"CD_CANCEL|%llu|",(unsigned long long)c->native);
 if((size_t)k==n&&!memcmp(request,prefix,n)){
  if(c->stage==ADMITTING||c->stage==WAIT_INPUT||c->stage==ID_READY){c->cancel=1;return 1;}
  if(c->stage==SENT){if(!c->cancel){c->cancel=1;(void)native_send(c,(unsigned char *)request,n);}return 1;}
  if(c->final_known)return historical(c);
  return 1;
 }
 k=snprintf(prefix,sizeof(prefix),"CD_QUERY|%llu|",(unsigned long long)c->native);
 if((size_t)k==n&&!memcmp(request,prefix,n)){
  if(c->final_known)return historical(c);
  if(c->stage==SENT)(void)native_send(c,(unsigned char *)request,n);
  else refusal(type,e->correlation,16);
  return 1;
 }
 refusal(type,e->correlation,16);return 1;
}
static void local_cancel(struct control *c){
 static const unsigned char receipt[]="LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL";
 c->local=1;c->final_size=sizeof(receipt)-1;memcpy(c->final,receipt,sizeof(receipt));
 c->write=fxc_writer_record(&writer,8,c->native,c->final,c->final_size);c->stage=LOCAL_PENDING;if(!c->write)control_unknown(c,FXC_CONTROL);
}
static void control_tick(void){
 for(unsigned i=0;i<16;i++){
  struct control *c=&controls[i];if(!c->correlation||c->stage==CONTROL_HELD)continue;
  if((writer.held||source.control_lost||native_delivery_lost)&&(c->stage==SENT||c->stage==ACK_SENT)){
   control_unknown_reason(c,c->stage==ACK_SENT?FXC_CONTROL_CONSUME:FXC_CONTROL,source.control_lost?13:11);continue;
  }
  if(c->stage==RESERVING||c->stage==ADMITTING||c->stage==ACK_PENDING||c->stage==LOCAL_PENDING){
   unsigned result=fxc_writer_result(&writer,c->write);if(result==2){control_unknown(c,c->stage==RESERVING?FXC_RESERVE_CONTROL:c->stage==ACK_PENDING?FXC_CONTROL_CONSUME:FXC_CONTROL);continue;}if(!result)continue;
   if(!fxc_writer_consume(&writer,c->write))abort();
   if(c->stage==RESERVING){c->stage=ID_READY;if(peer>=0&&owns_source){unsigned char b[8];fxc_p64(b,c->native);if(!enqueue(FXC_CONTROL_ID,c->correlation,b,8,1))detach();}}
   else if(c->stage==ADMITTING)c->stage=WAIT_INPUT;
   else if(c->stage==LOCAL_PENDING){c->stage=LOCAL_READY;c->final_known=1;if(peer>=0&&owns_source)refusal(FXC_CONTROL,c->correlation,18);}
   else{
    if(c->local){c->write=fxc_writer_record(&writer,6,c->native,c->final,c->final_size);c->stage=CONSUMED_PENDING;if(!c->write)control_unknown(c,FXC_CONTROL_CONSUME);}
    else{
     const unsigned char *body=native_body(c->final);if(!body){control_unknown(c,FXC_CONTROL_CONSUME);continue;}
     unsigned char command[14050];int n=snprintf((char *)command,sizeof(command),"CD_ACK|%llu|%s",(unsigned long long)c->native,body);
     if(n<=0||n>=(int)sizeof(command)||!native_send(c,command,(size_t)n)){control_unknown(c,FXC_CONTROL_CONSUME);continue;}c->stage=ACK_SENT;
    }
   }
  }
  if(c->stage==ID_READY&&c->cancel)local_cancel(c);
  if(c->stage==WAIT_INPUT){
   if(c->cancel){local_cancel(c);continue;}
   if(first_unknown_input&&first_unknown_input<=c->barrier){control_unknown_reason(c,FXC_CONTROL,14);continue;}
   int pending=0;for(unsigned j=0;j<INPUTS;j++)if(inputs[j].state==1&&inputs[j].generation<=c->barrier)pending=1;
   if(!pending){if(native_send(c,c->request,c->request_size)){
     c->stage=SENT;
     if(peer>=0&&owns_source){unsigned char b[16];fxc_p64(b,c->native);fxc_p64(b+8,c->barrier);if(!enqueue(FXC_CONTROL_SUBMITTED,c->correlation,b,16,1))detach();}
    }else control_unknown(c,FXC_CONTROL);}
  }
  if(c->stage==CONSUMED_PENDING&&c->local){
   unsigned result=fxc_writer_result(&writer,c->write);if(!result)continue;if(result==2){control_unknown(c,FXC_CONTROL_CONSUME);continue;}
   if(!fxc_writer_consume(&writer,c->write))abort();
   c->stage=CONSUMED_READY;c->consumed_known=1;
   if(peer>=0&&owns_source){unsigned char reply[14008];fxc_p64(reply,c->native);memcpy(reply+8,c->final,c->final_size);if(!enqueue(FXC_CONTROL_CONSUMED,c->correlation,reply,c->final_size+8,1))detach();}
  }
 }
}
static int native_ingress(const unsigned char *bytes,size_t size){
 if(native_delivery_lost||native_count==64||size>20000)return 0;
 struct native_event *event=&native_events[(native_head+native_count)%64];memset(event,0,sizeof(*event));memcpy(event->bytes,bytes,size);event->bytes[size]=0;event->size=size;native_count++;
 unsigned long long id=0;int used=0;char kind[32];
 if(sscanf((const char *)event->bytes,"%31[A-Z_]|%llu|%n",kind,&id,&used)!=2||used<=0)return 0;
 if(!strcmp(kind,"CWD_QUERY")&&id==1&&pending_native_snapshot){snapshot_ingress(event);return 1;}
 struct control *c=control_native((uint64_t)id);if(!c||strncmp(kind,"CD_",3)){if(!strncmp(kind,"CD_",3)&&fxr_retired(&retired_controls,(uint64_t)id))return 0;return 1;}
 if(!strcmp(kind,"CD_RESULT")){
  if(c->stage==FINAL_READY||c->stage==CONSUMED_READY){ // explicit historical query, never newer location authority
   const unsigned char *a=native_body(c->final),*b=native_body(event->bytes);return a&&b&&!strcmp((const char *)a,(const char *)b);
  }
  if(c->stage!=SENT||size>14000)return 0;
  c->final_size=size;memcpy(c->final,event->bytes,size+1);c->stage=FINAL_PENDING;event->operation=c;event->action=4;
  event->write=fxc_writer_record(&writer,4,c->native,event->bytes,size);if(!event->write){control_unknown(c,event->action==6?FXC_CONTROL_CONSUME:FXC_CONTROL);return 0;}
 }else if(!strcmp(kind,"CD_CONSUMED")){
  if(c->stage!=ACK_SENT||size>14000)return 0;
  const unsigned char *a=native_body(c->final),*b=native_body(event->bytes);if(!a||!b||strcmp((const char *)a,(const char *)b))return 0;
  c->stage=CONSUMED_PENDING;event->operation=c;event->action=6;event->write=fxc_writer_record(&writer,6,c->native,event->bytes,size);if(!event->write){control_unknown(c,event->action==6?FXC_CONTROL_CONSUME:FXC_CONTROL);return 0;}
 }else if(!strcmp(kind,"CD_INVALID")||!strcmp(kind,"CD_STALE")||!strcmp(kind,"CD_SLOT_BUSY")||!strcmp(kind,"CD_BUSY")||!strcmp(kind,"CD_STALE_ADMISSION")||!strcmp(kind,"CD_MAPPING_CHANGED")){
  if(c->stage!=SENT||size>14000)return 0;
  c->local=2;c->final_size=size;memcpy(c->final,event->bytes,size+1);c->stage=FINAL_PENDING;event->operation=c;event->action=4;event->write=fxc_writer_record(&writer,4,c->native,event->bytes,size);if(!event->write){control_unknown(c,event->action==6?FXC_CONTROL_CONSUME:FXC_CONTROL);return 0;}
 }
 return 1;
}
static void native_deliver(void){
 while(native_count&&!native_delivery_lost){
  struct native_event *event=&native_events[native_head];
  if(event->write){
   unsigned result=fxc_writer_result(&writer,event->write);if(!result)return;
   if(result==2){native_delivery_lost=1;control_unknown(event->operation,event->action==6?FXC_CONTROL_CONSUME:FXC_CONTROL);return;}
   if(!fxc_writer_consume(&writer,event->write))abort();
   event->write=0;
   event->operation->stage=event->action==4?FINAL_READY:CONSUMED_READY;
   if(event->action==4)event->operation->final_known=1;else event->operation->consumed_known=1;
  }
  if(event->action==20){
   if(!snapshot_deliver(event))return;
  }else if(peer>=0&&owns_source){
   struct control *original=event->operation;
   if(original&&(original->origin_generation!=controller_generation||memcmp(original->origin_attachment,attachment_id,32))){
    unsigned char old[20048];memcpy(old,original->origin_attachment,32);fxc_p64(old+32,original->origin_generation);fxc_p64(old+40,original->correlation);memcpy(old+48,event->bytes,event->size);
    if(!enqueue(FXC_OLD_NATIVE,original->correlation,old,48+event->size,1)){detach();return;}
   }else if(!enqueue(native_anchored?FXC_NATIVE:FXC_PRE_ANCHOR_NATIVE,event->operation?event->operation->correlation:0,event->bytes,event->size,1)){detach();return;}
   if(event->action==6&&original&&original->origin_generation==controller_generation&&!memcmp(original->origin_attachment,attachment_id,32)){struct control *c=event->operation;unsigned char reply[14008];fxc_p64(reply,c->native);memcpy(reply+8,c->final,c->final_size);if(!enqueue(FXC_CONTROL_CONSUMED,c->correlation,reply,c->final_size+8,1)){detach();return;}}
  }
  memset(event,0,sizeof(*event));native_head=(native_head+1)%64;native_count--;
 }
}
