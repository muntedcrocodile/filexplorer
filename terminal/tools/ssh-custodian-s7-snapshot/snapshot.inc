/* SPDX-License-Identifier: Apache-2.0
 * Actual stateless native7 SNAPSHOT. One pending native query, distinct from
 * bounded known/historical delivery rows. Transport loss never clears pending.
 * CWD_QUERY is an observation, NEVER READY/SAFE/Namespace or navigation effect.
 */
static struct native_snapshot *snapshot_id(uint64_t id){for(unsigned i=0;i<16;i++)if(snapshots[i].id==id)return &snapshots[i];return NULL;}
static int snapshot_emit(struct native_snapshot *r,unsigned kind,uint64_t correlation){
 unsigned char b[96+20000];memset(b,0,96);b[0]=1;b[1]=(unsigned char)r->phase;b[2]=(unsigned char)((kind==FXC_HISTORICAL_SNAPSHOT?2:0)|(r->send_unknown?16:0));
 fxc_p64(b+4,r->id);fxc_p64(b+12,1);fxc_p64(b+20,r->before_native);fxc_p64(b+28,r->native_sequence);fxc_p64(b+36,r->input);fxc_p64(b+44,r->generation);
 memcpy(b+52,r->nonce,32);fxc_p32(b+84,(unsigned)r->size);fxc_p64(b+88,r->at_cursor);if(r->size)memcpy(b+96,r->bytes,r->size);
 return enqueue(kind,correlation,b,96+r->size,1);
}
static int snapshot_request(unsigned type,const struct fxc_envelope *e,const unsigned char *body,size_t size){
 if(!ready||!source.started||memcmp(e->source,source_id,32)||!e->correlation){refusal(type,e->correlation,15);return 1;}
 if(type==FXC_SNAPSHOT_QUERY){
  if(size!=8)return 0;
  struct native_snapshot *r=snapshot_id(fxc_u64(body));if(!r){refusal(type,e->correlation,17);return 1;}
  return snapshot_emit(r,FXC_HISTORICAL_SNAPSHOT,e->correlation); /* History never anchors a new owner. */
 }
 if(!same_source(e)){refusal(type,e->correlation,15);return 1;}
 if(type==FXC_SNAPSHOT_ACK){
  if(size!=40)return 0;
  struct native_snapshot *r=snapshot_id(fxc_u64(body));
  if(!r||r->phase!=2||!r->size||memcmp(body+8,r->nonce,32)||r->sent_peer!=peer_incarnation||r->sent_generation!=controller_generation){refusal(type,e->correlation,15);return 1;}
  r->ack_correlation=e->correlation;r->ack_peer=peer_incarnation;r->phase=3;return 1;
 }
 if(size)return 0;
 for(unsigned i=0;i<16;i++)if(snapshots[i].id&&snapshots[i].peer==peer_incarnation&&snapshots[i].correlation==e->correlation){
  struct native_snapshot *r=&snapshots[i];return snapshot_emit(r,FXC_HISTORICAL_SNAPSHOT,e->correlation); /* Cached duplicate is never a fresh native observation, even on the same controller. */
 }
 if(pending_native_snapshot||source.control_lost||source.control<0||native_delivery_lost||snapshot_high==FXC_LIMIT){refusal(type,e->correlation,6);return 1;}
 struct native_snapshot *r=NULL;for(unsigned i=0;i<16;i++)if(!snapshots[i].id){r=&snapshots[i];break;}
 if(!r){refusal(type,e->correlation,6);return 1;}
 r->id=++snapshot_high;r->correlation=e->correlation;r->peer=peer_incarnation;r->generation=controller_generation;r->before_native=source.native_sequence;r->input=source_input;r->phase=1;
 if(!random_bytes(r->nonce,32)){memset(r,0,sizeof(*r));refusal(type,e->correlation,12);return 1;} /* Actual no-native-send stage only. */
 pending_native_snapshot=r; /* Actual record/pointer BEFORE the ONE native syscall. */
 static const unsigned char request[]="SNAPSHOT|1|";
 ssize_t sent=send(source.control,request,sizeof(request)-1,MSG_DONTWAIT|MSG_NOSIGNAL);
 if(sent!=(ssize_t)(sizeof(request)-1)){r->send_unknown=1;r->phase=4;unsigned char b[4];fxc_p16(b,FXC_SOURCE_SNAPSHOT);fxc_p16(b+2,11);if(!enqueue(FXC_UNKNOWN,e->correlation,b,4,1))detach();}
 return 1; /* Unknown send stays pending; no retry/no new query until genuine response. */
}
static void snapshot_ingress(struct native_event *event){
 struct native_snapshot *r=pending_native_snapshot;
 if(!r||source.native_sequence<=r->before_native||event->size>20000)abort();
 /* source.c already validated actual original child PID/UID/session/contiguous
  * sequence. One actual pending pointer (not a floor alone) binds this response. */
 memcpy(r->bytes,event->bytes,event->size);r->bytes[event->size]=0;r->size=event->size;r->native_sequence=source.native_sequence;r->at_cursor=cursor;r->phase=2;
 event->action=20;event->snapshot=r;pending_native_snapshot=NULL;
}
static int snapshot_deliver(struct native_event *event){
 struct native_snapshot *r=event->snapshot;if(!r||!r->id||r->phase<2||r->size!=event->size||memcmp(r->bytes,event->bytes,event->size))abort();
 if(peer>=0&&owns_source&&r->peer==peer_incarnation&&r->generation==controller_generation){
  if(!snapshot_emit(r,FXC_CURRENT_SNAPSHOT,r->correlation)){detach();return 0;}
  native_anchored=1; /* Actual raw observation enqueued BEFORE following live Native frames. Not SAFE/Live admission. */
 }
 return 1; /* Changed peer receives no fake-fresh result; original known row remains queryable as history. */
}
static void snapshot_sent(const struct packet *p){
 if(p->type!=FXC_CURRENT_SNAPSHOT&&p->type!=FXC_HISTORICAL_SNAPSHOT)return;
 const unsigned char *b=p->bytes+FXC_HEADER+FXC_ENVELOPE;struct native_snapshot *r=snapshot_id(fxc_u64(b+4));
 if(!r||r->phase<2||!r->size)return;
 if(owns_source){r->sent_peer=peer_incarnation;r->sent_generation=controller_generation;}
}
static void snapshot_tick(void){
 if(pending_native_snapshot&&source.control_lost)pending_native_snapshot->phase=4; /* Never drop unknown native custody. */
 for(unsigned i=0;i<16;i++){
  struct native_snapshot *r=&snapshots[i];if(!r->id||r->phase!=3)continue;
  int held=0;
  for(unsigned k=0;k<native_count;k++)if(native_events[(native_head+k)%64].snapshot==r)held=1;
  for(unsigned k=0;k<count;k++){
   const struct packet *p=&outgoing[(head+k)%QUEUE];
   if((p->type==FXC_CURRENT_SNAPSHOT||p->type==FXC_HISTORICAL_SNAPSHOT)&&fxc_u64(p->bytes+FXC_HEADER+FXC_ENVELOPE+4)==r->id)held=1;
  }
  if(held)continue;
  unsigned char b[24];fxc_p64(b,r->id);fxc_p64(b+8,r->native_sequence);fxc_p64(b+16,r->generation);uint64_t correlation=r->ack_correlation,notify=r->ack_peer;
  memset(r,0,sizeof(*r));if(peer>=0&&peer_incarnation==notify&&!enqueue(FXC_SNAPSHOT_ACKNOWLEDGED,correlation,b,sizeof(b),1))detach();
 }
}
