/* SPDX-License-Identifier: Apache-2.0
 * Authored FXC2 codec, network-byte helpers adapted from authored H1 helper.c.
 * Correlation values are not authentication; the actual connected peer is separate.
 */
#include "wire.h"
#include <string.h>
uint64_t fxc_u64(const unsigned char *p){uint64_t n=0;for(unsigned i=0;i<8;i++)n=(n<<8)|p[i];return n;}
unsigned fxc_u32(const unsigned char *p){return (unsigned)p[0]<<24|(unsigned)p[1]<<16|(unsigned)p[2]<<8|p[3];}
unsigned fxc_u16(const unsigned char *p){return (unsigned)p[0]<<8|p[1];}
void fxc_p64(unsigned char *p,uint64_t n){for(int i=7;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
void fxc_p32(unsigned char *p,unsigned n){for(int i=3;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
void fxc_p16(unsigned char *p,unsigned n){p[0]=(unsigned char)(n>>8);p[1]=(unsigned char)n;}
static int length_ok(unsigned type,size_t n){
 switch(type){
 case FXC_HELLO:return n==FXC_HELLO_BYTES;
 case FXC_OPEN_NEW:return n==FXC_ENVELOPE+24;
 case FXC_INPUT:return n>=FXC_ENVELOPE+10&&n<=FXC_ENVELOPE+9+16384;
 case FXC_INPUT_ACK:return n==FXC_ENVELOPE+13;
 case FXC_RESIZE:return n==FXC_ENVELOPE+8;
 case FXC_RESERVE_CONTROL:return n==FXC_ENVELOPE+1;
 case FXC_CONTROL:return n>=FXC_ENVELOPE+9&&n<=FXC_ENVELOPE+8+14000;
 /* Exact final metadata is bounded typed native7 ASCII, validated by the source actor. */
 case FXC_CONTROL_CONSUME:return n>=FXC_ENVELOPE+1&&n<=FXC_ENVELOPE+14000;
 case FXC_ATTACH:return n==FXC_ENVELOPE+32;
 case FXC_ATTACH_CONSUME:return n==FXC_ENVELOPE+256;
 case FXC_ATTACH_QUERY:return n==FXC_ENVELOPE+8;
 case FXC_SOURCE_SNAPSHOT:return n==FXC_ENVELOPE;
 case FXC_SNAPSHOT_ACK:return n==FXC_ENVELOPE+40;
 case FXC_SNAPSHOT_QUERY:return n==FXC_ENVELOPE+8;
 case FXC_CURRENT_SNAPSHOT:case FXC_HISTORICAL_SNAPSHOT:return n>=FXC_ENVELOPE+96&&n<=FXC_ENVELOPE+96+20000;
 case FXC_PRE_ANCHOR_NATIVE:return n>=FXC_ENVELOPE+1&&n<=FXC_ENVELOPE+20000;
 case FXC_SNAPSHOT_ACKNOWLEDGED:return n==FXC_ENVELOPE+24;
 case FXC_CONTROL_RETIRE:return n>=FXC_ENVELOPE+9&&n<=FXC_ENVELOPE+8+14000;
 case FXC_ATTACHMENT_RETIRE:return n==FXC_ENVELOPE+256;
 case FXC_RETIRE_QUERY:return n==FXC_ENVELOPE+9;
 case FXC_METADATA_RETIRED:case FXC_METADATA_RETIRE_STATUS:return n==FXC_ENVELOPE+36;
 case FXC_OUTPUT_QUERY:return n==FXC_ENVELOPE+12;
 case FXC_OUTPUT_QUERY_STATE:return n==FXC_ENVELOPE+8;
 case FXC_OUTPUT_CONSUME:return n==FXC_ENVELOPE+40;
 case FXC_OUTPUT_RETIRE:return n==FXC_ENVELOPE+64;
 case FXC_OUTPUT_RANGE:return n>=FXC_ENVELOPE+92&&n<=FXC_ENVELOPE+92+16384;
 case FXC_OUTPUT_CONSUMED:return n==FXC_ENVELOPE+64;
 case FXC_OUTPUT_RETIRED:return n==FXC_ENVELOPE+8;
 case FXC_OUTPUT_STATE:return n==FXC_ENVELOPE+92;
 case FXC_ATTACH_RESULT:case FXC_ATTACH_STATUS:case FXC_ATTACH_CONSUMED:return n==FXC_ENVELOPE+257;
 case FXC_OLD_NATIVE:return n>=FXC_ENVELOPE+49&&n<=FXC_ENVELOPE+48+20000;
 case FXC_OLD_INPUT:return n==FXC_ENVELOPE+61;
 case FXC_SOURCE_QUERY:return n==FXC_ENVELOPE+8;
 case FXC_SOURCE_STATUS:return n>=FXC_ENVELOPE+100&&n<=FXC_ENVELOPE+100+16*28;
 case FXC_CONTROL_STATUS:return n>=FXC_ENVELOPE+64&&n<=FXC_ENVELOPE+64+14000;
 case FXC_HELLO_REPLY:return n==FXC_ENVELOPE+FXC_HELLO_REPLY_BYTES;
 case FXC_OPEN_RESULT:return n==FXC_ENVELOPE+17;
 case FXC_INPUT_RESULT:return n==FXC_ENVELOPE+13;
 case FXC_INPUT_CONSUMED:return n==FXC_ENVELOPE+12;
 case FXC_RESIZE_RESULT:return n==FXC_ENVELOPE+1;
 case FXC_CONTROL_ID:return n==FXC_ENVELOPE+8;
 case FXC_CONTROL_SUBMITTED:return n==FXC_ENVELOPE+16;
 case FXC_HISTORICAL:return n>=FXC_ENVELOPE+51&&n<=FXC_ENVELOPE+50+14000;
 case FXC_NATIVE:return n>=FXC_ENVELOPE+1&&n<=FXC_ENVELOPE+20000;
 case FXC_CONTROL_CONSUMED:return n>=FXC_ENVELOPE+9&&n<=FXC_ENVELOPE+8+14000;
 case FXC_DATA:return n>=FXC_ENVELOPE+9&&n<=FXC_ENVELOPE+8+16384;

 case FXC_SOURCE_STATE:return n==FXC_ENVELOPE+5;
 case FXC_REFUSED_NO_SEND:case FXC_UNKNOWN:return n==FXC_ENVELOPE+4;
 default:return 0; /* Handoff/query not invented before exact actor implementation. */
 }
}
int fxc_header(const unsigned char *p,size_t n,int client,uint64_t previous,struct fxc_header *out){
 if(n!=FXC_HEADER||memcmp(p,FXC_MAGIC,4)||fxc_u16(p+4)!=FXC_WIRE_VERSION)return 0;
 unsigned type=fxc_u16(p+6);size_t length=fxc_u32(p+8);uint64_t serial=fxc_u64(p+12);
 if(length>FXC_MAX_BODY||previous>=FXC_LIMIT||serial!=previous+1||!length_ok(type,length))return 0;
 if(client?(type<1||type>22):(type<101||(type>113&&type!=116&&type!=118&&type!=119&&type!=120&&type!=121&&type!=122&&type!=123&&type!=124&&type!=125&&type!=126&&type!=127&&type!=128&&type!=129&&type!=130&&type!=131&&type!=133&&type!=134&&type!=135&&type!=136)))return 0;
 *out=(struct fxc_header){type,length,serial};return 1;
}
int fxc_make_header(unsigned char p[FXC_HEADER],unsigned type,size_t length,uint64_t serial){
 if(!serial||serial>FXC_LIMIT||length>FXC_MAX_BODY||!length_ok(type,length))return 0;
 memcpy(p,FXC_MAGIC,4);fxc_p16(p+4,FXC_WIRE_VERSION);fxc_p16(p+6,type);fxc_p32(p+8,(unsigned)length);fxc_p64(p+12,serial);return 1;
}
int fxc_envelope_read(const unsigned char *p,size_t n,struct fxc_envelope *out){
 if(n<FXC_ENVELOPE)return 0;
 memcpy(out->service,p,32);memcpy(out->source,p+32,32);memcpy(out->attachment,p+64,32);
 out->generation=fxc_u64(p+96);out->correlation=fxc_u64(p+104);out->cursor=fxc_u64(p+112);
 return out->generation<=FXC_LIMIT&&out->correlation<=FXC_LIMIT&&out->cursor<=FXC_LIMIT;
}
void fxc_envelope_write(unsigned char *p,const struct fxc_envelope *v){
 memcpy(p,v->service,32);memcpy(p+32,v->source,32);memcpy(p+64,v->attachment,32);
 fxc_p64(p+96,v->generation);fxc_p64(p+104,v->correlation);fxc_p64(p+112,v->cursor);
}
int fxc_equal_identity(const struct fxc_envelope *a,const struct fxc_envelope *b){
 return !memcmp(a->service,b->service,32)&&!memcmp(a->source,b->source,32)&&!memcmp(a->attachment,b->attachment,32)&&a->generation==b->generation;
}
int fxc_nonzero(const unsigned char *p,size_t n){unsigned value=0;for(size_t i=0;i<n;i++)value|=p[i];return value!=0;}

int fxc_hello_request_valid(const unsigned char *p,size_t n){
 return n==FXC_HELLO_BYTES&&!memcmp(p+32,FXC_SELECTION,FXC_SELECTION_BYTES)&&fxc_u64(p+48)==FXC_CAPABILITIES;
}
void fxc_hello_reply(unsigned char p[FXC_HELLO_REPLY_BYTES],const unsigned char challenge[32],const unsigned char policy[16],uint64_t generation){
 memcpy(p,challenge,32);memcpy(p+32,policy,16);memcpy(p+48,FXC_SELECTION,FXC_SELECTION_BYTES);fxc_p64(p+64,generation);fxc_p64(p+72,FXC_CAPABILITIES);
}
int fxc_hello_reply_valid(const unsigned char *p,size_t n,const unsigned char challenge[32],const unsigned char policy[16],uint64_t generation){
 return generation>0&&generation<=FXC_LIMIT&&n==FXC_HELLO_REPLY_BYTES&&!memcmp(p,challenge,32)&&!memcmp(p+32,policy,16)&&!memcmp(p+48,FXC_SELECTION,FXC_SELECTION_BYTES)&&fxc_u64(p+64)==generation&&fxc_u64(p+72)==FXC_CAPABILITIES;
}
