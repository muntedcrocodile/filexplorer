/* SPDX-License-Identifier: Apache-2.0
 * Method 1: PINNED_EXEC_FORK_INHERITANCE, NOT postexec inspection/attestation.
 * Build audit pins unchanged ELF, interpreter/libc, fixed argv, and cleared env.
 */
#define _GNU_SOURCE
#include "namespace.h"
#include <errno.h>
#include <fcntl.h>
#include <linux/nsfs.h>
#include <sched.h>
#include <signal.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
uint32_t fx_u32(const unsigned char *p){return (uint32_t)p[0]<<24|(uint32_t)p[1]<<16|(uint32_t)p[2]<<8|p[3];}
uint64_t fx_u64(const unsigned char *p){uint64_t n=0;for(int i=0;i<8;i++)n=n<<8|p[i];return n;}
void fx_p32(unsigned char *p,uint32_t n){for(int i=3;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
void fx_p64(unsigned char *p,uint64_t n){for(int i=7;i>=0;i--){p[i]=(unsigned char)n;n>>=8;}}
int fx_read_exact(int fd,void *buf,size_t n){unsigned char *p=buf;while(n){ssize_t k=read(fd,p,n);if(k<0&&errno==EINTR)continue;if(k<=0)return -1;p+=k;n-=(size_t)k;}return 0;}
int fx_write_exact(int fd,const void *buf,size_t n){const unsigned char *p=buf;while(n){ssize_t k=write(fd,p,n);if(k<0&&errno==EINTR)continue;if(k<=0)return -1;p+=k;n-=(size_t)k;}return 0;}
static int trusted(const char *path,int dir){struct stat st;return !lstat(path,&st)&&st.st_uid==0&&!(st.st_mode&0022)&&(dir?S_ISDIR(st.st_mode):S_ISREG(st.st_mode));}
int fx_prepare(struct fx_sample *s,int helper){
 memset(s,0,sizeof(*s));s->root=s->ns=s->pidfd=-1;s->child=-1;
 if(getrandom(s->incarnation,32,0)!=32)return -1;
 int fd=open(FX_POLICY,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);struct stat st;
 if(fd<0)return -1;
 int good=trusted("/opt/filexplorer-h2",1)&&!fstat(fd,&st)&&S_ISREG(st.st_mode)&&st.st_uid==0&&!(st.st_mode&0022)&&st.st_size==40&&!fx_read_exact(fd,s->policy,40);close(fd);
 if(!good||memcmp(s->policy,"FXP2",4)||fx_u64(s->policy+20)==0||fx_u32(s->policy+28)!=(uint32_t)getuid()||fx_u32(s->policy+32)!=1||(helper&&!(fx_u32(s->policy+36)&1)))return -1;
 s->mask|=1;
 unsigned char uuid[36];fd=open("/proc/sys/kernel/random/boot_id",O_RDONLY|O_CLOEXEC);
 if(fd>=0){if(!fx_read_exact(fd,uuid,36)){
  int at=0,high=-1,ok=1;for(int i=0;i<36;i++){if(i==8||i==13||i==18||i==23){if(uuid[i]!='-')ok=0;continue;}
   int v=uuid[i]>='0'&&uuid[i]<='9'?uuid[i]-'0':uuid[i]>='a'&&uuid[i]<='f'?uuid[i]-'a'+10:-1;
   if(v<0){ok=0;break;}if(high<0)high=v;else{s->boot[at++]=(unsigned char)(high*16+v);high=-1;}}
  if(ok&&at==16)s->mask|=2;
 }close(fd);}
 s->ns=open("/proc/self/ns/mnt",O_RDONLY|O_CLOEXEC);
 if(s->ns>=0&&!fstat(s->ns,&st)&&ioctl(s->ns,NS_GET_NSTYPE)==CLONE_NEWNS)s->mask|=4;
 s->root=open("/",O_RDONLY|O_DIRECTORY|O_CLOEXEC);if(s->root>=0)s->mask|=8;
 return 0;
}
int fx_spawn(struct fx_sample *s,int *in,int *out,int helper){
 const char *path=helper?"/opt/filexplorer-h1/bin/helper":"/usr/lib/openssh/sftp-server";
 if(!trusted(path,0)||!trusted("/opt/filexplorer-h1",1)||!trusted("/opt/filexplorer-h1/bin",1))return -1;
 int a[2],b[2],e[2];if(pipe2(a,O_CLOEXEC)||pipe2(b,O_CLOEXEC)||pipe2(e,O_CLOEXEC))return -1;
 int err=fcntl(e[1],F_DUPFD_CLOEXEC,16);close(e[1]);if(err<0)return -1;
 char *sftp[]={(char*)path,"-d","/data",NULL};
 char *args[]={(char*)path,"/opt/filexplorer-h1/bin/zsh","/data","/data","/opt/filexplorer-h1/terminfo",NULL};
 char *env[]={"PATH=/usr/bin:/bin","LANG=C.UTF-8","LC_ALL=C.UTF-8","HOME=/data",NULL};
 s->child=fork();if(s->child<0)return -1;
 if(s->child==0){
  /* All owned bytes/argv/env prepared BEFORE fork; only async-safe/syscalls here. */
  int error=0;
  if(dup2(a[0],0)<0||dup2(b[1],1)<0||dup3(err,3,O_CLOEXEC)<0)error=errno;
  if(!error&&syscall(SYS_close_range,4U,~0U,0)<0)error=errno;
  if(!error&&prctl(PR_SET_NO_NEW_PRIVS,1,0,0,0)<0)error=errno;
  if(!error)execve(path,helper?args:sftp,env);
  if(!error)error=errno;
  (void)write(3,&error,sizeof(error));_exit(127);
 }
 close(a[0]);close(b[1]);close(err);int error=0;ssize_t n;
 do{n=read(e[0],&error,sizeof(error));}while(n<0&&errno==EINTR);close(e[0]);
 if(n!=0){close(a[1]);close(b[0]);return -1;}
 s->mask|=64;s->pidfd=(int)syscall(SYS_pidfd_open,s->child,0);
 *in=a[1];*out=b[0];return 0;
}
void fx_report(struct fx_sample *s,const unsigned char req[96],unsigned char p[FX_REPORT]){
 memset(p,0,FX_REPORT);fx_p32(p,1);fx_p32(p+16,1);memcpy(p+24,req+4,64);memcpy(p+88,s->incarnation,32);
 uint64_t mask=s->mask;struct stat st;struct statx sx;memset(&sx,0,sizeof(sx));
 if((mask&8)&&!statx(s->root,"",AT_EMPTY_PATH|AT_STATX_SYNC_AS_STAT,STATX_BASIC_STATS|STATX_MNT_ID,&sx)&&
    (sx.stx_mask&(STATX_TYPE|STATX_INO))==(STATX_TYPE|STATX_INO)&&S_ISDIR(sx.stx_mode)){
  mask|=16;fx_p32(p+176,sx.stx_dev_major);fx_p32(p+180,sx.stx_dev_minor);fx_p64(p+184,sx.stx_ino);
  if(sx.stx_mask&STATX_MNT_ID){mask|=32;fx_p64(p+192,sx.stx_mnt_id);}
 }
 siginfo_t info;memset(&info,0,sizeof(info));
 if(s->pidfd>=0&&!waitid(P_PIDFD,(id_t)s->pidfd,&info,WEXITED|WNOHANG|WNOWAIT)&&info.si_pid==0)mask|=128;
 if((mask&4)&&!fstat(s->ns,&st)){fx_p32(p+160,major(st.st_dev));fx_p32(p+164,minor(st.st_dev));fx_p64(p+168,st.st_ino);}else mask&=~UINT64_C(4);
 if(mask&1){memcpy(p+120,s->policy+4,16);fx_p64(p+136,fx_u64(s->policy+20));}
 if(mask&2)memcpy(p+144,s->boot,16);
 /* Wire offsets below are fixed by the shared codec; no native structs on wire. */
 fx_p64(p+8,mask);fx_p64(p+200,1);
 unsigned reason=mask==255?FX_REASON_OK:FX_REASON_EVIDENCE;
 if(fx_u32(req)!=1||fx_u32(req+92)!=1)reason=FX_REASON_PROTOCOL;
 else if(memcmp(req+68,s->policy+4,16)||fx_u64(req+84)!=fx_u64(s->policy+20))reason=FX_REASON_POLICY;
 fx_p32(p+4,reason?FX_INVALID:FX_OK);fx_p32(p+20,reason);
}
void fx_release(struct fx_sample *s){if(s->root>=0)close(s->root);if(s->ns>=0)close(s->ns);if(s->pidfd>=0)close(s->pidfd);}
