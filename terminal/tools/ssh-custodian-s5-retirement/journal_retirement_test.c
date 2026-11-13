/* SPDX-License-Identifier: Apache-2.0
 * Actual private filesystem, scripted trusted journal transitions. This is NOT
 * evidence that the not-yet-wired source actor has fenced its external references. */
#define _GNU_SOURCE
#include "journal.h"
#include "../ssh-custodian-s4-output/wire.h"
#include <assert.h>
#include <dirent.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
static unsigned char service[32]={1},source[32]={2},attachment[32]={3};
static const unsigned char final[]="LOCAL_NO_SEND,CANCELLED_BEFORE_NATIVE_CONTROL";
static void reserve(struct fxc_journal *j,uint64_t id){
 unsigned char body[144]={0};memcpy(body,service,32);memcpy(body+32,source,32);memcpy(body+64,attachment,32);
 fxc_p64(body+96,1);fxc_p64(body+104,id);fxc_p64(body+112,id);fxc_p64(body+120,1);memset(body+128,'a',16);
 assert(fxc_journal_reserve_control(j,body));
}
static void consume(struct fxc_journal *j,uint64_t id){
 assert(fxc_journal_control_step(j,8,id,final,sizeof(final)-1));
 assert(!fxc_journal_retire_control(j,id,final,sizeof(final)-1)); /* Final is NOT consumed. */
 assert(fxc_journal_control_step(j,5,id,final,sizeof(final)-1));
 assert(!fxc_journal_retire_control(j,id,final,sizeof(final)-1)); /* Durable intent is NOT actual consume. */
 assert(fxc_journal_control_step(j,6,id,final,sizeof(final)-1));
}
static void checkpoint(struct fxc_journal *j,unsigned kind,const struct fxr_ledger *expected){
 int fd=openat(j->directory,kind==1?"retired-control":"retired-attachment",O_RDONLY|O_NOFOLLOW|O_CLOEXEC);assert(fd>=0);
 unsigned char bytes[FXR_RECORD],extra;assert(read(fd,bytes,sizeof(bytes))==sizeof(bytes)&&read(fd,&extra,1)==0&&close(fd)==0);
 struct fxr_ledger facts;assert(fxr_decode(bytes,kind,j->anchor,j->service,j->source,&facts));
 assert(facts.issued==expected->issued&&facts.through==expected->through&&facts.holes==expected->holes);
}
static unsigned files(const char *root){
 DIR *d=opendir(root);assert(d);unsigned n=0;struct dirent *e;
 while((e=readdir(d)))if(strcmp(e->d_name,".")&&strcmp(e->d_name,".."))n++;
 assert(closedir(d)==0);return n;
}
int main(void){
 char root[]="/tmp/fx-custodian-retire-XXXXXX";assert(mkdtemp(root));
 struct fxc_journal init,j;fxc_journal_init(&init);assert(fxc_journal_initialize(&init,root));fxc_journal_init(&j);assert(fxc_journal_open(&j,root)&&fxc_journal_start_epoch(&j,service,source));
 struct fxc_journal copy=j;assert(!fxc_journal_retire_control(&copy,1,final,sizeof(final)-1));
 reserve(&j,1);consume(&j,1);
 for(uint64_t id=2;id<=64;id++){reserve(&j,id);consume(&j,id);assert(fxc_journal_retire_control(&j,id,final,sizeof(final)-1));assert(j.control_retired.through==0);}
 assert(j.control_retired.holes==UINT64_MAX-1);checkpoint(&j,1,&j.control_retired);
 unsigned before=files(root);assert(before==8); /* 3 base + checkpoint + unresolved control's4 records */
 unsigned char body[144]={0};memcpy(body,service,32);memcpy(body+32,source,32);memcpy(body+64,attachment,32);fxc_p64(body+96,1);fxc_p64(body+104,65);fxc_p64(body+112,65);fxc_p64(body+120,1);memset(body+128,'a',16);
 assert(!fxc_journal_reserve_control(&j,body)&&!j.held&&files(root)==before); /* Window refusal before allocation. */
 unsigned char wrong[sizeof(final)-1];memcpy(wrong,final,sizeof(wrong));wrong[0]^=1;
 assert(!fxc_journal_retire_control(&j,1,wrong,sizeof(wrong))&&!j.held);
 assert(!fxc_journal_retire_control(&j,1,final,sizeof(final)-2)&&!j.held);
 assert(fxc_journal_retire_control(&j,1,final,sizeof(final)-1));assert(j.control_retired.through==64&&!j.control_retired.holes);checkpoint(&j,1,&j.control_retired);
 assert(files(root)==4);
 for(uint64_t id=65;id<=2000;id++){
  reserve(&j,id);consume(&j,id);assert(fxc_journal_retire_control(&j,id,final,sizeof(final)-1));assert(j.control_retired.through==id&&!j.control_retired.holes&&files(root)==4);
 }
 assert(!fxc_journal_retire_control(&j,2000,final,sizeof(final)-1)); /* no missing-row/no-op promotion */
 unsigned char receipt[256]={0};memcpy(receipt,service,32);memcpy(receipt+32,source,32);memset(receipt+64,3,32);memset(receipt+96,4,32);memset(receipt+144,5,32);
 for(uint64_t id=1;id<=1000;id++){
  fxc_p64(receipt+128,id);fxc_p64(receipt+136,id+1);fxc_p64(receipt+176,id);
  assert(fxc_journal_attachment_step(&j,9,receipt));assert(!fxc_journal_retire_attachment(&j,receipt));
  assert(fxc_journal_attachment_step(&j,10,receipt));assert(!fxc_journal_retire_attachment(&j,receipt));
  assert(fxc_journal_attachment_step(&j,11,receipt));
  unsigned char wrong_receipt[256];memcpy(wrong_receipt,receipt,256);wrong_receipt[240]^=1;
  assert(!fxc_journal_retire_attachment(&j,wrong_receipt)&&!j.held);
  assert(fxc_journal_retire_attachment(&j,receipt)&&j.attachment_retired.through==id&&files(root)==5);
 }
 checkpoint(&j,2,&j.attachment_retired);assert(fxc_journal_close(&j));
 // Actual reopen is still historical/UNKNOWN source, never reconstruction/replay.
 struct fxc_journal old;fxc_journal_init(&old);assert(fxc_journal_open(&old,root));assert(old.phase==1&&!fxc_journal_start_epoch(&old,service,source));
 assert(!fxc_journal_retire_control(&old,2000,final,sizeof(final)-1));
 fxc_p64(body+104,1);fxc_p64(body+112,1);assert(!fxc_journal_reserve_control(&old,body));assert(fxc_journal_close(&old));
 const char *names[]={"owner.lock","anchor","state","retired-control","retired-attachment"};
 for(unsigned i=0;i<5;i++){char path[256];assert(snprintf(path,sizeof(path),"%s/%s",root,names[i])>0);assert(unlink(path)==0);}assert(rmdir(root)==0);
 puts("PASS actual privateFS consumed-before-retire/exactbytes/close+force/deletionACK, unresolvedhole bounds beforeallocation,2000control+1000attachment cycles fixedfilecount, historicalreopen refuses source replay");return 0;
}
