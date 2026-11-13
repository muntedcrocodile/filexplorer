/* SPDX-License-Identifier: Apache-2.0 */
#ifndef FX_CUSTODIAN_JOURNAL_H
#define FX_CUSTODIAN_JOURNAL_H
#include <stdint.h>
#include "retirement.h"
#include <stddef.h>
struct fxc_journal {
 int directory,lock,auxiliary;
 int initialized,held,lock_attempted,aux_attempted,epoch_started_here,directory_attempted;
 unsigned phase;
 unsigned char anchor[32],service[32],source[32];
 uint64_t input_high,native_high;
 unsigned char control_phase[64],attachment_phase[64];uint64_t attachment_high;
 uint64_t control_ids[64],attachment_ids[64];uint16_t control_steps[64];uint16_t control_final_sizes[64];
 struct fxr_ledger control_retired,attachment_retired;
};
/* Trusted actual source actor calls ONLY after its consumed receipt and every
 * original writer/native-event/queued-response reference have settled. The journal
 * independently requires its actual consumed row and exact original final bytes.
 * These functions alone do not establish actor-reference settlement or admission. */
int fxc_journal_retire_control(struct fxc_journal *j,uint64_t native,const unsigned char *final,size_t size);
int fxc_journal_retire_attachment(struct fxc_journal *j,const unsigned char receipt[256]);
int fxc_journal_attachment_step(struct fxc_journal *j,unsigned kind,const unsigned char body[256]);
void fxc_journal_init(struct fxc_journal *j);
/* Existing admin-initialized private root ONLY. No missing/corrupt-state reset. */
int fxc_journal_open(struct fxc_journal *j,const char *root);
/* S1a only: first source is absent, so no existing input actor can be frozen by fsync.
 * Must complete before source fork, native control or earliest user/CPR input. */
int fxc_journal_start_epoch(struct fxc_journal *j,const unsigned char service[32],const unsigned char source[32]);
int fxc_journal_reserve_control(struct fxc_journal *j,const unsigned char record[144]);
int fxc_journal_control_step(struct fxc_journal *j,unsigned kind,uint64_t native,const unsigned char *body,size_t size);
/* Explicit manual initialization; refuses every pre-existing control file. */
int fxc_journal_initialize(struct fxc_journal *j,const char *root);
/* Once-only native close; uncertain auxiliaries hold exclusion logically. */
int fxc_journal_close(struct fxc_journal *j);
#endif
