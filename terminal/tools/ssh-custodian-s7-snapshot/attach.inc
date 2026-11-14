/* SPDX-License-Identifier: Apache-2.0
 * Actual controller membership, separate from native shell context/generation.
 * No SAFE reservation/PTY replacement or ordinary-input wait across metadata IO.
 */
enum {ATT_INTENT=1,ATT_RECEIPT,ATT_COMMITTED,ATT_CONSUMING,ATT_CONSUMED,ATT_UNKNOWN};
static struct attachment *attachment_id_record(uint64_t id){
 for(unsigned i=0;i<16;i++){if(attachments[i].correlation==id)return &attachments[i];}
 return NULL;
}
static int attachment_reply(struct attachment *actual,unsigned kind,uint64_t correlation){
 unsigned char body[257];body[0]=(unsigned char)actual->stage;memcpy(body+1,actual->bytes,256);
 return enqueue(kind,correlation,body,sizeof(body),1);
}
static int attachment_request(unsigned kind,const struct fxc_envelope *expected,const unsigned char *body,size_t size){
 if(!ready||!source.started||memcmp(expected->source,source_id,32)||!expected->correlation){refusal(kind,expected->correlation,15);return 1;}
 if(kind==FXC_ATTACH_QUERY){
  if(size!=8)return 0;
  struct attachment *actual=attachment_id_record(fxc_u64(body));
  if(!actual){refusal(kind,expected->correlation,17);return 1;}
  return attachment_reply(actual,FXC_ATTACH_STATUS,expected->correlation);
 }
 if(kind==FXC_ATTACH_CONSUME){
  if(size!=256)return 0;
  struct attachment *actual=attachment_id_record(fxc_u64(body+176));
  if(!actual||actual->retirement.phase||memcmp(body,actual->bytes,256)){refusal(kind,expected->correlation,15);return 1;}
  if(actual->stage==ATT_CONSUMED)return attachment_reply(actual,FXC_ATTACH_CONSUMED,expected->correlation);
  if(actual->stage==ATT_CONSUMING)return 1;
  if(actual->stage!=ATT_COMMITTED||writer.held){refusal(kind,expected->correlation,12);return 1;}
  actual->write=fxc_writer_attachment(&writer,11,actual->bytes);actual->stage=actual->write?ATT_CONSUMING:ATT_UNKNOWN;actual->reported=0;actual->notify_peer=peer_incarnation;
  return 1;
 }
 if(size!=32||!fxc_nonzero(body,32))return 0;
 struct attachment *existing=attachment_id_record(expected->correlation);
 if(existing){
  if(memcmp(existing->bytes+64,expected->attachment,32)||fxc_u64(existing->bytes+128)!=expected->generation||memcmp(existing->bytes+144,body,32)){
   refusal(kind,expected->correlation,15);return 1;
  }
  // Retained historical outcome, never membership transfer to this later socket.
  return attachment_reply(existing,FXC_ATTACH_STATUS,expected->correlation);
 }
 if(owns_source||expected->correlation<=source_request_high||expected->generation!=controller_generation||memcmp(expected->attachment,attachment_id,32)||controller_generation>=FXC_LIMIT||
    writer.held||peer_close_unknown){refusal(kind,expected->correlation,12);return 1;}
 struct attachment *actual=NULL;
 for(unsigned i=0;i<16;i++){
  if(attachments[i].correlation&&attachments[i].stage!=ATT_CONSUMED){refusal(kind,expected->correlation,6);return 1;}
  if(!attachments[i].correlation&&!actual)actual=&attachments[i];
 }
 struct fxr_ledger proposed=retired_attachments;
 if(!actual||!fxr_issue(&proposed,controller_generation)){refusal(kind,expected->correlation,6);return 1;}
 source_request_high=expected->correlation;
 actual->correlation=expected->correlation;actual->peer=peer_incarnation;actual->notify_peer=peer_incarnation;
 memcpy(actual->bytes,service_id,32);memcpy(actual->bytes+32,source_id,32);memcpy(actual->bytes+64,attachment_id,32);
 if(!random_bytes(actual->bytes+96,32)||!memcmp(actual->bytes+96,attachment_id,32)){actual->stage=ATT_UNKNOWN;return 1;}
 fxc_p64(actual->bytes+128,controller_generation);fxc_p64(actual->bytes+136,controller_generation+1);memcpy(actual->bytes+144,body,32);
 fxc_p64(actual->bytes+176,expected->correlation);fxc_p64(actual->bytes+184,source_input);fxc_p64(actual->bytes+192,data_next);fxc_p64(actual->bytes+200,last_input);
 actual->write=fxc_writer_attachment(&writer,9,actual->bytes);actual->stage=actual->write?ATT_INTENT:ATT_UNKNOWN;
 retired_attachments=proposed;
 return 1;
}
static void attachment_tick(void){
 for(unsigned i=0;i<16;i++){
  struct attachment *actual=&attachments[i];if(!actual->correlation)continue;
  if(actual->stage==ATT_INTENT||actual->stage==ATT_RECEIPT||actual->stage==ATT_CONSUMING){
   unsigned result=fxc_writer_result(&writer,actual->write);
   if(result==2){actual->stage=ATT_UNKNOWN;actual->reported=0;}
   else if(result==1){
    if(!fxc_writer_consume(&writer,actual->write))abort();
    if(actual->stage==ATT_INTENT){
     if(controller_generation!=fxc_u64(actual->bytes+128)||memcmp(attachment_id,actual->bytes+64,32)){actual->stage=ATT_UNKNOWN;continue;}
     // Linearization: SAME live master/native/source, original queued writes remain.
     native_anchored=0; /* Fresh actual native observation is required for this controller. */
     controller_generation=fxc_u64(actual->bytes+136);memcpy(attachment_id,actual->bytes+96,32);
     fxc_p64(actual->bytes+208,source_input);fxc_p64(actual->bytes+216,data_next);fxc_p64(actual->bytes+224,source.native_sequence);fxc_p64(actual->bytes+232,cursor);
     actual->write=fxc_writer_attachment(&writer,10,actual->bytes);actual->stage=actual->write?ATT_RECEIPT:ATT_UNKNOWN;
    }else if(actual->stage==ATT_RECEIPT){
     actual->stage=ATT_COMMITTED;
     if(peer>=0&&peer_incarnation==actual->peer){owns_source=1;open_reported=1;}
    }else actual->stage=ATT_CONSUMED;
   }
  }
  if(!actual->reported&&peer>=0&&peer_incarnation==actual->notify_peer&&
     (actual->stage==ATT_COMMITTED||actual->stage==ATT_CONSUMED||actual->stage==ATT_UNKNOWN)){
   if(attachment_reply(actual,actual->stage==ATT_CONSUMED?FXC_ATTACH_CONSUMED:FXC_ATTACH_RESULT,actual->correlation))actual->reported=1;else detach();
  }
 }
}
