/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_RETIREMENT_H
#define FX_CUSTODIAN_RETIREMENT_H
#include <stdint.h>
#define FXR_WINDOW 64U
/* Pure bounded metadata bookkeeping, never source/native/issuer authority.
 * A later known retirement cannot skip an unresolved earlier issued identity. */
struct fxr_ledger { uint64_t issued,through,holes; };
int fxr_issue(struct fxr_ledger *actual,uint64_t id);
/* Construct proposed metadata only. Actual journal/owner must establish the
 * consumed outcome and all original reference settlements before publication. */
int fxr_propose(const struct fxr_ledger *actual,uint64_t id,struct fxr_ledger *proposed);
int fxr_retired(const struct fxr_ledger *actual,uint64_t id);
/* Fixed bounded checksum envelope, facts only; decoding cannot create a source,
 * native outcome, SAFE state, controller, current membership or retirement ACK. */
#define FXR_RECORD 136U
int fxr_encode(unsigned char bytes[FXR_RECORD],unsigned kind,const unsigned char anchor[32],const unsigned char service[32],const unsigned char source[32],const struct fxr_ledger *actual);
int fxr_decode(const unsigned char bytes[FXR_RECORD],unsigned kind,const unsigned char anchor[32],const unsigned char service[32],const unsigned char source[32],struct fxr_ledger *facts);
#endif
