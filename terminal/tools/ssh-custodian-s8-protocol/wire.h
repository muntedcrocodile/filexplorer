/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_WIRE_H
#define FX_CUSTODIAN_WIRE_H
#include <stddef.h>
#include <stdint.h>
#define FXC_MAGIC "FXC3"
#define FXC_WIRE_VERSION 3U
#define FXC_SELECTION "FXC3-S8-20261114"
#define FXC_SELECTION_BYTES 16U
/* Namespace-local capabilities, never interpreted using the old proposed FXC2 map. */
#define FXC_CAP_NEW_SOURCE (UINT64_C(1)<<0)
#define FXC_CAP_INPUT_RESULT (UINT64_C(1)<<1)
#define FXC_CAP_NATIVE_CD (UINT64_C(1)<<2)
#define FXC_CAP_CONTROLLER_TRANSFER (UINT64_C(1)<<3)
#define FXC_CAP_SOURCE_QUERY (UINT64_C(1)<<4)
#define FXC_CAP_BOUNDED_OUTPUT (UINT64_C(1)<<5)
#define FXC_CAP_METADATA_RETIREMENT (UINT64_C(1)<<6)
#define FXC_CAP_NATIVE_QUERY (UINT64_C(1)<<7)
#define FXC_RESERVED_ROOT_WITNESS (UINT64_C(1)<<8)
#define FXC_RESERVED_SOURCE_REFERENCE_RELEASE (UINT64_C(1)<<9)
#define FXC_CAPABILITIES (FXC_CAP_NEW_SOURCE|FXC_CAP_INPUT_RESULT|FXC_CAP_NATIVE_CD|FXC_CAP_CONTROLLER_TRANSFER|FXC_CAP_SOURCE_QUERY|FXC_CAP_BOUNDED_OUTPUT|FXC_CAP_METADATA_RETIREMENT|FXC_CAP_NATIVE_QUERY)
#define FXC_HELLO_BYTES 56U
#define FXC_HELLO_REPLY_BYTES 80U
#define FXC_HEADER 20U
#define FXC_ENVELOPE 120U
#define FXC_MAX_BODY 32768U
#define FXC_LIMIT UINT64_C(999999999)
#define FXC_PACKET (FXC_HEADER+FXC_MAX_BODY)
enum fxc_type {
 FXC_HELLO=1,FXC_OPEN_NEW=2,FXC_INPUT=3,FXC_INPUT_ACK=4,FXC_RESIZE=5,
 FXC_RESERVE_CONTROL=6,FXC_CONTROL=7,FXC_CONTROL_CONSUME=8,FXC_SOURCE_QUERY=9,FXC_ATTACH=10,FXC_ATTACH_CONSUME=11,FXC_ATTACH_QUERY=12,FXC_OUTPUT_QUERY=13,FXC_OUTPUT_CONSUME=14,FXC_OUTPUT_RETIRE=15,FXC_OUTPUT_QUERY_STATE=16,FXC_CONTROL_RETIRE=17,FXC_ATTACHMENT_RETIRE=18,FXC_RETIRE_QUERY=19,FXC_SOURCE_SNAPSHOT=20,FXC_SNAPSHOT_ACK=21,FXC_SNAPSHOT_QUERY=22,
 FXC_HELLO_REPLY=101,FXC_OPEN_RESULT=102,FXC_INPUT_RESULT=103,
 FXC_INPUT_CONSUMED=104,FXC_RESIZE_RESULT=105,FXC_CONTROL_ID=106,
 FXC_NATIVE=107,FXC_CONTROL_CONSUMED=108,FXC_DATA=109,FXC_RESERVED_OLD_SNAPSHOT=110,
 FXC_SOURCE_STATE=111,FXC_REFUSED_NO_SEND=112,FXC_UNKNOWN=113,FXC_HISTORICAL=116,FXC_CONTROL_SUBMITTED=118,FXC_SOURCE_STATUS=119,FXC_CONTROL_STATUS=120,FXC_ATTACH_RESULT=121,FXC_ATTACH_STATUS=122,FXC_ATTACH_CONSUMED=123,FXC_OLD_NATIVE=124,FXC_OLD_INPUT=125,FXC_OUTPUT_RANGE=126,FXC_OUTPUT_CONSUMED=127,FXC_OUTPUT_RETIRED=128,FXC_OUTPUT_STATE=129,FXC_METADATA_RETIRED=130,FXC_METADATA_RETIRE_STATUS=131,FXC_CURRENT_SNAPSHOT=133,FXC_HISTORICAL_SNAPSHOT=134,FXC_PRE_ANCHOR_NATIVE=135,FXC_SNAPSHOT_ACKNOWLEDGED=136
};
struct fxc_header { unsigned type;size_t length;uint64_t serial; };
struct fxc_envelope {
 unsigned char service[32],source[32],attachment[32];
 uint64_t generation,correlation,cursor;
};
uint64_t fxc_u64(const unsigned char *p);
unsigned fxc_u32(const unsigned char *p);
unsigned fxc_u16(const unsigned char *p);
void fxc_p64(unsigned char *p,uint64_t v);
void fxc_p32(unsigned char *p,unsigned v);
void fxc_p16(unsigned char *p,unsigned v);
/* No allocation. Type/direction/length/serial validated before reading a body. */
int fxc_header(const unsigned char *bytes,size_t n,int from_client,uint64_t previous,struct fxc_header *out);
int fxc_make_header(unsigned char bytes[FXC_HEADER],unsigned type,size_t length,uint64_t serial);
int fxc_envelope_read(const unsigned char *p,size_t n,struct fxc_envelope *out);
void fxc_envelope_write(unsigned char *p,const struct fxc_envelope *value);
int fxc_equal_identity(const struct fxc_envelope *a,const struct fxc_envelope *b);
int fxc_nonzero(const unsigned char *p,size_t n);
/* Pure exact selection/value matching, NOT authenticated source/deployment authority. */
int fxc_hello_request_valid(const unsigned char *p,size_t n);
void fxc_hello_reply(unsigned char p[FXC_HELLO_REPLY_BYTES],const unsigned char challenge[32],const unsigned char policy[16],uint64_t generation);
int fxc_hello_reply_valid(const unsigned char *p,size_t n,const unsigned char challenge[32],const unsigned char policy[16],uint64_t generation);
#endif
