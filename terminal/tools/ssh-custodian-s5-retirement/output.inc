/* SPDX-License-Identifier: Apache-2.0
 * Actor-only output observations/receipts. Raw byte offsets are PTY reads, not
 * decoded/displayed characters, all pending kernel output, SAFE or input authority.
 */
static void output_fields(unsigned char body[92],unsigned status,unsigned flags,uint64_t id,uint64_t start,uint64_t end,const struct fxo_read *actual){
 memset(body,0,92);body[0]=1;body[1]=(unsigned char)status;body[2]=(unsigned char)(flags|(source.pty_eof?1:0)|(output.next==(uint64_t)INT64_MAX?8:0));
 fxc_p64(body+4,id);fxc_p64(body+12,start);fxc_p64(body+20,end);fxc_p64(body+28,output.base);fxc_p64(body+36,output.next);
 if(actual){fxc_p64(body+44,actual->original_generation);fxc_p64(body+52,actual->generation);memcpy(body+60,actual->nonce,32);}
}
static int output_request(unsigned kind,const struct fxc_envelope *expected,const unsigned char *body,size_t size){
 if(!ready||!source.started||memcmp(expected->source,source_id,32)||!expected->correlation){refusal(kind,expected->correlation,15);return 1;}
 if(kind==FXC_OUTPUT_QUERY_STATE){
  if(size!=8)return 0;
  uint64_t id=fxc_u64(body);struct fxo_read *r=&output.read;
  /* A highwater proves only that exact older sequential record is retired.
   * Never attach a newer row's nonce/range/generation to a historical query. */
  int current=r->phase&&(!id||id==r->id);
  unsigned status=id&&id<=output.retired?4:current?r->phase:0;
  unsigned char reply[92];output_fields(reply,status,4,current?r->id:id?id:output.retired,current?r->start:output.base,current?r->end:output.base,current?r:NULL);
  return enqueue(FXC_OUTPUT_STATE,expected->correlation,reply,sizeof(reply),1);
 }
 if(kind==FXC_OUTPUT_QUERY){
  if(size!=12)return 0;
  uint64_t start=fxc_u64(body);unsigned limit=fxc_u32(body+8);if(!start||!limit||limit>FXO_CHUNK||start>output.next)return 0;
  unsigned char reply[92+FXO_CHUNK];unsigned status=start<output.base?4:start==output.next?(source.pty_eof?3:2):1;
  struct fxo_read *r=NULL;size_t n=0;
  if(status==1){
   if(same_source(expected)&&start==output.base){
    unsigned char nonce[32];if(!random_bytes(nonce,32)){refusal(kind,expected->correlation,12);return 1;}
    if(!fxo_read(&output,start,limit,peer_incarnation,controller_generation,nonce)){refusal(kind,expected->correlation,6);return 1;}
    r=&output.read;n=fxo_copy(&output,start,(unsigned)(r->end-r->start),reply+92);
    if(n!=r->end-r->start)abort();
   }else n=fxo_copy(&output,start,limit,reply+92); /* Read-only query never mints a consumption scope. */
  }
  output_fields(reply,status,r?2:4,r?r->id:0,start,start+n,r);
  return enqueue(FXC_OUTPUT_RANGE,expected->correlation,reply,92+n,1);
 }
 /* Membership comes from this actual authenticated peer, not query/frame facts. */
 if(!same_source(expected)){refusal(kind,expected->correlation,15);return 1;}
 if(kind==FXC_OUTPUT_CONSUME){
  if(size!=40)return 0;
  unsigned char receipt[FXO_RECEIPT];
  if(!fxo_consume(&output,peer_incarnation,controller_generation,fxc_u64(body),body+8,receipt)){refusal(kind,expected->correlation,15);return 1;}
  return enqueue(FXC_OUTPUT_CONSUMED,expected->correlation,receipt,sizeof(receipt),1);
 }
 if(kind==FXC_OUTPUT_RETIRE){
  if(size!=FXO_RECEIPT)return 0;
  if(!fxo_retire(&output,peer_incarnation,controller_generation,body)){refusal(kind,expected->correlation,15);return 1;}
  unsigned char reply[8];fxc_p64(reply,output.retired);return enqueue(FXC_OUTPUT_RETIRED,expected->correlation,reply,sizeof(reply),1);
 }
 return 0;
}
static void output_sent(const struct packet *packet){
 if(packet->type!=FXC_OUTPUT_RANGE)return;
 const unsigned char *body=packet->bytes+FXC_HEADER+FXC_ENVELOPE;
 if(body[2]&2){if(!fxo_sent(&output,peer_incarnation,fxc_u64(body+4),body+60))abort();}
}
