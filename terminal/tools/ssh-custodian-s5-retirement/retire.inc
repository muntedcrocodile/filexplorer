/* SPDX-License-Identifier: Apache-2.0
 * Included by the single original source actor. A pending row fences future
 * producers; actual events/packets/writer rows, not counts alone, retain custody.
 * The independent writer does all filesystem work; no actor wait/lock across IO.
 */
static int retirement_reply(unsigned type,uint64_t correlation,unsigned kind,uint64_t id,unsigned status){
 const struct fxr_ledger *ledger=kind==1?&retired_controls:&retired_attachments;
 unsigned char b[36]={1,(unsigned char)kind,(unsigned char)status,0};
 fxc_p64(b+4,id);fxc_p64(b+12,ledger->through);fxc_p64(b+20,ledger->holes);fxc_p64(b+28,ledger->issued);
 return enqueue(type,correlation,b,sizeof(b),1);
}
static int control_references(const struct control *actual,unsigned index){
 for(unsigned i=0;i<native_count;i++)if(native_events[(native_head+i)%64].operation==actual)return 1;
 for(unsigned i=0;i<count;i++)if(outgoing[(head+i)%QUEUE].control_refs&(1U<<index))return 1;
 for(unsigned i=0;i<FXW_CAP;i++){
  const struct fxw_pending *p=&writer.pending[i];if(!p->id||p->id==actual->retirement.write)continue;
  if((p->kind==2&&p->size==144&&fxc_u64(p->body+112)==actual->native)||
     (p->kind>=3&&p->kind<=8&&p->size>8&&fxc_u64(p->body)==actual->native))return 1;
 }
 return 0;
}
static int attachment_references(const struct attachment *actual,unsigned index){
 for(unsigned i=0;i<count;i++)if(outgoing[(head+i)%QUEUE].attachment_refs&(1U<<index))return 1;
 for(unsigned i=0;i<FXW_CAP;i++){
  const struct fxw_pending *p=&writer.pending[i];if(!p->id||p->id==actual->retirement.write)continue;
  if(p->kind>=9&&p->kind<=11&&p->size==256&&fxc_u64(p->body+176)==actual->correlation)return 1;
 }
 return 0;
}
static int retirement_request(unsigned kind,const struct fxc_envelope *e,const unsigned char *body,size_t size){
 if(!ready||!source.started||memcmp(e->source,source_id,32)||!e->correlation){refusal(kind,e->correlation,15);return 1;}
 if(kind==FXC_RETIRE_QUERY){
  if(size!=9||(body[0]!=1&&body[0]!=2))return 0;
  unsigned which=body[0];uint64_t id=fxc_u64(body+1);if(!id||id>FXC_LIMIT)return 0;
  const struct fxr_ledger *ledger=which==1?&retired_controls:&retired_attachments;unsigned status=fxr_retired(ledger,id)?2:0;
  if(!status&&which==1){struct control *c=control_native(id);if(c&&c->retirement.phase)status=c->retirement.phase==4?3:1;}
  if(!status&&which==2)for(unsigned i=0;i<16;i++)if(attachments[i].correlation&&fxc_u64(attachments[i].bytes+136)==id+1&&attachments[i].retirement.phase)status=attachments[i].retirement.phase==4?3:1;
  return retirement_reply(FXC_METADATA_RETIRE_STATUS,e->correlation,which,id,status);
 }
 if(!same_source(e)){refusal(kind,e->correlation,15);return 1;}
 struct retirement_call *call=NULL;
 if(kind==FXC_CONTROL_RETIRE){
  if(size<9||size>14008)return 0;
  struct control *c=control_native(fxc_u64(body));
  if(!c||!c->final_known||!c->consumed_known||c->stage!=CONSUMED_READY||size-8!=c->final_size||memcmp(body+8,c->final,c->final_size)){refusal(kind,e->correlation,15);return 1;}
  call=&c->retirement;
 }else{
  if(size!=256)return 0;
  struct attachment *a=attachment_id_record(fxc_u64(body+176));
  if(!a||a->stage!=ATT_CONSUMED||memcmp(body,a->bytes,256)){refusal(kind,e->correlation,15);return 1;}
  call=&a->retirement;
 }
 if(call->phase){return retirement_reply(FXC_METADATA_RETIRE_STATUS,e->correlation,kind==FXC_CONTROL_RETIRE?1:2,kind==FXC_CONTROL_RETIRE?fxc_u64(body):fxc_u64(body+136)-1,call->phase==4?3:1);}
 if(writer.held){refusal(kind,e->correlation,12);return 1;}
 call->correlation=e->correlation;call->peer=peer_incarnation;call->phase=1;return 1;
}
static void retirement_tick(void){
 for(unsigned i=0;i<16;i++){
  struct control *c=&controls[i];struct retirement_call *call=&c->retirement;
  if(c->correlation&&call->phase&&call->phase!=4){
   if(writer.held){call->phase=4;continue;}
   if(call->phase==1&&!control_references(c,i)){
    call->write=fxc_writer_retire(&writer,12,c->native,c->final,c->final_size);
    if(call->write)call->phase=2; /* zero is typed untouched fixed-slot refusal */
   }
   if(call->phase==2){
    unsigned result=fxc_writer_result(&writer,call->write);
    if(result==2)call->phase=4;
    else if(result==1){if(!fxc_writer_consume(&writer,call->write))abort();call->phase=3;}
   }
   if(call->phase==3&&!control_references(c,i)){
    struct fxr_ledger proposed;uint64_t correlation=call->correlation,id=c->native,notify=call->peer;
    if(!fxr_propose(&retired_controls,id,&proposed))abort();
    retired_controls=proposed;memset(c,0,sizeof(*c));
    if(peer>=0&&peer_incarnation==notify&&!retirement_reply(FXC_METADATA_RETIRED,correlation,1,id,2))detach();
   }
  }
  struct attachment *a=&attachments[i];call=&a->retirement;
  if(a->correlation&&call->phase&&call->phase!=4){
   if(writer.held){call->phase=4;continue;}
   if(call->phase==1&&!attachment_references(a,i)){
    call->write=fxc_writer_retire(&writer,13,0,a->bytes,256);if(call->write)call->phase=2;
   }
   if(call->phase==2){
    unsigned result=fxc_writer_result(&writer,call->write);
    if(result==2)call->phase=4;
    else if(result==1){if(!fxc_writer_consume(&writer,call->write))abort();call->phase=3;}
   }
   if(call->phase==3&&!attachment_references(a,i)){
    struct fxr_ledger proposed;uint64_t correlation=call->correlation,id=fxc_u64(a->bytes+136)-1,notify=call->peer;
    if(!fxr_propose(&retired_attachments,id,&proposed))abort();
    retired_attachments=proposed;memset(a,0,sizeof(*a));
    if(peer>=0&&peer_incarnation==notify&&!retirement_reply(FXC_METADATA_RETIRED,correlation,2,id,2))detach();
   }
  }
 }
}
