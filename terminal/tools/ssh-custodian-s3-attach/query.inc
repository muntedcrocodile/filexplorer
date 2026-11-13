/* SPDX-License-Identifier: Apache-2.0
 * Included by the original source actor only. All fields are last ordered local
 * observations. No query makes READY/CWD SAFE or creates controller membership.
 * Caller facts/IDs select retained metadata; kernel-authenticated peer admission
 * remains the separate AF_UNIX boundary. No filesystem/native/PTY IO in this path.
 */
static int source_query(const struct fxc_envelope *request,const unsigned char *body,size_t size){
 if(size!=8||!request->correlation)return 0;
 int original=open_write||source.started;
 if((fxc_nonzero(request->source,32)&&memcmp(request->source,source_id,32))||
    (request->generation&&(!original||request->generation!=controller_generation))||
    (fxc_nonzero(request->attachment,32)&&memcmp(request->attachment,attachment_id,32))){
  refusal(FXC_SOURCE_QUERY,request->correlation,15);return 1;
 }
 uint64_t native=fxc_u64(body);
 if(native){
  struct control *actual=native<=64?control_native(native):NULL;
  if(!actual){refusal(FXC_SOURCE_QUERY,request->correlation,17);return 1;}
  unsigned char reply[14064];memset(reply,0,64);
  memcpy(reply,actual->origin_attachment,32);fxc_p64(reply+32,actual->origin_generation);
  fxc_p64(reply+40,actual->native);fxc_p64(reply+48,actual->correlation);
  fxc_p16(reply+56,(actual->final_known?1:0)|(actual->consumed_known?2:0)|(actual->stage==CONTROL_HELD?4:0));
  fxc_p16(reply+58,actual->stage);fxc_p32(reply+60,actual->final_known?(unsigned)actual->final_size:0);
  if(actual->final_known)memcpy(reply+64,actual->final,actual->final_size);
  return enqueue(FXC_CONTROL_STATUS,request->correlation,reply,64+(actual->final_known?actual->final_size:0),original);
 }
 unsigned char reply[100+16*28];memset(reply,0,sizeof(reply));
 unsigned flags=(ready?1:0)|(source.parent_exited?2:0)|(source.pty_eof?4:0)|(source.control_lost?8:0)|
  (peer_close_unknown?16:0)|(writer.held?32:0)|(native_delivery_lost?64:0)|(start_unknown?128:0)|(original?256:0)|(!original&&journal.phase?512:0);
 fxc_p16(reply,2);fxc_p16(reply+2,flags);memcpy(reply+4,source.native_session,16);
 fxc_p64(reply+20,source.native_sequence);fxc_p64(reply+28,source.native_epoch);
 fxc_p64(reply+36,source_input);fxc_p64(reply+44,last_input);fxc_p64(reply+52,native_high);
 fxc_p64(reply+60,data_next);fxc_p32(reply+68,(unsigned)detached_bytes);fxc_p64(reply+72,first_unknown_input);
 fxc_p64(reply+80,original?controller_generation:0);
 unsigned amount=0;
 for(unsigned i=0;i<16;i++){
  const struct control *actual=&controls[i];if(!actual->correlation)continue;
  unsigned char *row=reply+100+28*amount++;
  fxc_p64(row,actual->native);fxc_p64(row+8,actual->correlation);fxc_p16(row+16,actual->stage);
  fxc_p16(row+18,(actual->final_known?1:0)|(actual->consumed_known?2:0)|(actual->stage==CONTROL_HELD?4:0));
  fxc_p64(row+20,actual->barrier);
 }
 fxc_p64(reply+92,source_request_high);fxc_p16(reply+88,amount); /* bytes90..91 reserved zero */
 return enqueue(FXC_SOURCE_STATUS,request->correlation,reply,100+28*amount,original);
}
