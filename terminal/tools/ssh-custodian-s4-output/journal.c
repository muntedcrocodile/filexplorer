/* SPDX-License-Identifier: Apache-2.0
 * Authored bounded metadata only. CRC detects corruption, NOT malicious-write attestation.
 * No raw input/transcript stored. Actual descriptor close failure never becomes success.
 */
#define _GNU_SOURCE
#include "journal.h"
#include "wire.h"
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <unistd.h>
#define RECORD 128
/* One configured store per daemon process, reserved BEFORE any descriptor. */
static struct fxc_journal *process_owner;
static uint32_t crc(const unsigned char *p,size_t n){uint32_t v=~0U;for(size_t i=0;i<n;i++){v^=p[i];for(unsigned k=0;k<8;k++)v=(v>>1)^((0U-(v&1U))&0xedb88320U);}return ~v;}
void fxc_journal_init(struct fxc_journal *j){memset(j,0,sizeof(*j));j->directory=j->lock=j->auxiliary=-1;}
static int close_aux(struct fxc_journal *j){
 if(j->auxiliary<0)return !j->held;
 if(j->aux_attempted){j->held=1;return 0;}
 j->aux_attempted=1;int fd=j->auxiliary;
 if(close(fd)){j->held=1;return 0;}
 j->auxiliary=-1;j->aux_attempted=0;return 1;
}
static int actual_private(int fd,int directory){
 struct stat s;
 if(fstat(fd,&s)||s.st_uid!=getuid()||(s.st_mode&077)||
    (directory?!S_ISDIR(s.st_mode):(!S_ISREG(s.st_mode)||s.st_nlink!=1)))return 0;
 return 1;
}
static int open_aux(struct fxc_journal *j,const char *name,int flags){
 if(j->held||j->auxiliary>=0)return 0;
 j->auxiliary=openat(j->directory,name,flags|O_NOFOLLOW|O_CLOEXEC,0600);
 if(j->auxiliary<0){j->held=1;return 0;}
 if(!actual_private(j->auxiliary,0)){j->held=1;return 0;}return 1;
}
static int read_exact(int fd,unsigned char *p,size_t n){size_t done=0;while(done<n){ssize_t r=read(fd,p+done,n-done);if(r<=0)return 0;done+=(size_t)r;}unsigned char extra;return read(fd,&extra,1)==0;}
static int write_exact(int fd,const unsigned char *p,size_t n){size_t done=0;while(done<n){ssize_t r=write(fd,p+done,n-done);if(r<=0)return 0;done+=(size_t)r;}return 1;}
static void record(unsigned char p[RECORD],const struct fxc_journal *j){
 memset(p,0,RECORD);memcpy(p,"FXC2META",8);fxc_p32(p+8,2);fxc_p32(p+12,j->phase);memcpy(p+16,j->anchor,32);memcpy(p+48,j->service,32);memcpy(p+80,j->source,32);fxc_p64(p+112,j->input_high);fxc_p32(p+120,crc(p,120));
}
int fxc_journal_open(struct fxc_journal *j,const char *root){
 if(process_owner||j->directory>=0||j->initialized||j->held||!root||root[0]!='/')return 0;
 process_owner=j;
 j->directory=open(root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);if(j->directory<0||!actual_private(j->directory,1)){j->held=1;return 0;}
 j->lock=openat(j->directory,"owner.lock",O_RDWR|O_NOFOLLOW|O_CLOEXEC);if(j->lock<0||!actual_private(j->lock,0)){j->held=1;return 0;}
 struct flock lock;memset(&lock,0,sizeof(lock));lock.l_type=F_WRLCK;lock.l_whence=SEEK_SET;
 if(fcntl(j->lock,F_SETLK,&lock)){j->held=1;return 0;}
 struct stat present;if(!fstatat(j->directory,"state.pending",&present,AT_SYMLINK_NOFOLLOW)||errno!=ENOENT){j->held=1;return 0;}
 unsigned char a[48],r[RECORD];
 if(!open_aux(j,"anchor",O_RDONLY)||!read_exact(j->auxiliary,a,sizeof(a))){j->held=1;return 0;}
 if(!close_aux(j)||memcmp(a,"FXC2ANCH",8)||fxc_u32(a+40)!=crc(a,40)||fxc_u32(a+44)!=0||!fxc_nonzero(a+8,32)){j->held=1;return 0;}
 memcpy(j->anchor,a+8,32);
 if(!open_aux(j,"state",O_RDONLY)||!read_exact(j->auxiliary,r,sizeof(r))){j->held=1;return 0;}
 if(!close_aux(j)||memcmp(r,"FXC2META",8)||fxc_u32(r+8)!=2||fxc_u32(r+120)!=crc(r,120)||fxc_u32(r+124)||memcmp(j->anchor,r+16,32)||fxc_u32(r+12)>1){j->held=1;return 0;}
 j->phase=fxc_u32(r+12);memcpy(j->service,r+48,32);memcpy(j->source,r+80,32);j->input_high=fxc_u64(r+112);
 if((!j->phase&&(fxc_nonzero(j->service,32)||fxc_nonzero(j->source,32)||j->input_high))||
    (j->phase&&(!fxc_nonzero(j->service,32)||!fxc_nonzero(j->source,32)||j->input_high!=FXC_LIMIT))){j->held=1;return 0;}
 j->initialized=1;return 1;
}
int fxc_journal_start_epoch(struct fxc_journal *j,const unsigned char service[32],const unsigned char source[32]){
 if(!j->initialized||j->directory<0||j->lock<0||j->lock_attempted||j->held||j->phase||!fxc_nonzero(service,32)||!fxc_nonzero(source,32))return 0;
 j->phase=1;memcpy(j->service,service,32);memcpy(j->source,source,32);j->input_high=FXC_LIMIT;
 unsigned char bytes[RECORD];record(bytes,j);
 if(!open_aux(j,"state.pending",O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,bytes,sizeof(bytes))||fsync(j->auxiliary)){j->held=1;return 0;}
 if(!close_aux(j)||renameat(j->directory,"state.pending",j->directory,"state")||fsync(j->directory)){j->held=1;return 0;}
 return 1;
}
int fxc_journal_reserve_control(struct fxc_journal *j,const unsigned char body[144]){
 uint64_t generation=fxc_u64(body+96),correlation=fxc_u64(body+104),id=fxc_u64(body+112),kind=fxc_u64(body+120);
 if(!j->initialized||j->directory<0||j->lock<0||j->lock_attempted||j->held||j->phase!=1||
    memcmp(j->service,body,32)||memcmp(j->source,body+32,32)||!fxc_nonzero(body+64,32)||
    !generation||generation>FXC_LIMIT||!correlation||correlation>FXC_LIMIT||!id||id!=j->native_high+1||id>64||kind!=1)return 0;
 for(unsigned i=128;i<144;i++)if(!((body[i]>='0'&&body[i]<='9')||(body[i]>='a'&&body[i]<='f')))return 0;
 unsigned char bytes[256];memset(bytes,0,sizeof(bytes));memcpy(bytes,"FXC2CTRL",8);fxc_p32(bytes+8,2);memcpy(bytes+16,body,144);memcpy(bytes+160,j->anchor,32);fxc_p32(bytes+252,crc(bytes,252));
 char name[40];int length=snprintf(name,sizeof(name),"control-%09llu",(unsigned long long)id);if(length<=0||length>=(int)sizeof(name))return 0;
 if(!open_aux(j,name,O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,bytes,sizeof(bytes))||fsync(j->auxiliary)||!close_aux(j)||fsync(j->directory)){j->held=1;return 0;}
 j->native_high=id;j->control_phase[id-1]=1;return 1;
}
int fxc_journal_close(struct fxc_journal *j){
 if(j->held||!close_aux(j))return 0;
 if(j->directory>=0){int fd=j->directory;j->directory=-1;if(close(fd)){j->held=1;return 0;}}
 if(j->lock>=0){if(j->lock_attempted){j->held=1;return 0;}j->lock_attempted=1;if(close(j->lock)){j->held=1;return 0;}j->lock=-1;}
 if(process_owner==j)process_owner=NULL;
 return 1;
}
int fxc_journal_initialize(struct fxc_journal *owner,const char *root){
 if(process_owner||owner->directory>=0||owner->lock>=0||owner->held||owner->initialized)return 0;
 process_owner=owner;
 struct fxc_journal *j=owner;
 j->directory=open(root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);if(j->directory<0||!actual_private(j->directory,1)){j->held=1;return 0;}
 if(!open_aux(j,"owner.lock",O_WRONLY|O_CREAT|O_EXCL)||!close_aux(j))return 0;
 unsigned char anchor[48];memset(anchor,0,sizeof(anchor));memcpy(anchor,"FXC2ANCH",8);
 size_t done=0;while(done<32){ssize_t n=getrandom(anchor+8+done,32-done,0);if(n<=0)return 0;done+=(size_t)n;}
 memcpy(j->anchor,anchor+8,32);fxc_p32(anchor+40,crc(anchor,40));
 if(!open_aux(j,"anchor",O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,anchor,sizeof(anchor))||fsync(j->auxiliary)||!close_aux(j))return 0;
 unsigned char bytes[RECORD];record(bytes,j);
 if(!open_aux(j,"state",O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,bytes,sizeof(bytes))||fsync(j->auxiliary)||!close_aux(j)||fsync(j->directory))return 0;
 return fxc_journal_close(j);
}

/* Immutable bounded metadata records only; never tty bytes. Every transition is forced
 * and directory-synced by the independent actual metadata child before acknowledgement. */
int fxc_journal_control_step(struct fxc_journal *j,unsigned kind,uint64_t native,const unsigned char *body,size_t size){
 if(!j->initialized||j->held||j->phase!=1||!native||native>j->native_high||native>64||kind<3||kind>8||!size||size>16376)return 0;
 unsigned phase=j->control_phase[native-1];
 if(!((kind==3&&phase==1)||(kind==4&&phase==2)||(kind==5&&phase==3)||(kind==6&&phase==4)||(kind==7&&phase==5)||(kind==8&&(phase==1||phase==2))))return 0;
 unsigned char bytes[16448];memset(bytes,0,64);memcpy(bytes,"FXC2STEP",8);fxc_p32(bytes+8,kind);fxc_p64(bytes+12,native);fxc_p32(bytes+20,(unsigned)size);memcpy(bytes+24,j->anchor,32);memcpy(bytes+64,body,size);fxc_p32(bytes+64+size,crc(bytes,64+size));
 char name[48];int n=snprintf(name,sizeof(name),"control-%09llu-%u",(unsigned long long)native,kind);if(n<=0||n>=(int)sizeof(name))return 0;
 if(!open_aux(j,name,O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,bytes,68+size)||fsync(j->auxiliary)||!close_aux(j)||fsync(j->directory)){j->held=1;return 0;}
 j->control_phase[native-1]=(unsigned char)(kind==8?3:kind-1);return 1;
}

/* Separate original-controller lifecycle records; no stdin/transcript or source close. */
int fxc_journal_attachment_step(struct fxc_journal *j,unsigned kind,const unsigned char body[256]){
 uint64_t before=fxc_u64(body+128),after=fxc_u64(body+136),correlation=fxc_u64(body+176);
 if(!j->initialized||j->held||j->phase!=1||kind<9||kind>11||memcmp(body,j->service,32)||memcmp(body+32,j->source,32)||
    !fxc_nonzero(body+64,32)||!fxc_nonzero(body+96,32)||!memcmp(body+64,body+96,32)||
    !fxc_nonzero(body+144,32)||before<1||after!=before+1||after>17||!correlation||correlation>FXC_LIMIT)return 0;
 unsigned index=(unsigned)after-2,phase=j->attachment_phase[index];
 if(!((kind==9&&phase==0&&after==(uint64_t)j->attachment_high+2)||(kind==10&&phase==1)||(kind==11&&phase==2)))return 0;
 unsigned char bytes[324];memset(bytes,0,sizeof(bytes));memcpy(bytes,"FXC3ATTA",8);fxc_p32(bytes+8,kind);
 memcpy(bytes+16,j->anchor,32);memcpy(bytes+64,body,256);fxc_p32(bytes+320,crc(bytes,320));
 char name[48];int n=snprintf(name,sizeof(name),"attachment-%09llu-%u",(unsigned long long)after,kind);
 if(n<=0||n>=(int)sizeof(name))return 0;
 if(!open_aux(j,name,O_WRONLY|O_CREAT|O_EXCL)||!write_exact(j->auxiliary,bytes,sizeof(bytes))||fsync(j->auxiliary)||!close_aux(j)||fsync(j->directory)){j->held=1;return 0;}
 j->attachment_phase[index]=(unsigned char)(kind-8);if(kind==9)j->attachment_high=(unsigned)after-1;return 1;
}
