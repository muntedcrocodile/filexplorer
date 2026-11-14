#define _GNU_SOURCE
#include "private_io.h"
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

/* Linux/Android only. No numeric fallback for unavailable platform definitions. */
#if !defined(O_PATH) || !defined(SYS_openat) || !defined(SYS_close)
#error "Private IO requires actual Linux O_PATH/openat/close definitions"
#endif

static int remember_error(struct fx_private_lease *lease, int error) {
    if (!lease->error) lease->error = error;
    return error;
}
static int close_field(struct fx_private_lease *lease, unsigned field) {
    int fd = lease->fd[field];
    if (fd < 0) return 0;
    lease->fd[field] = -1; /* NEVER retry an integer, even after EINTR. */
    if (syscall(SYS_close, fd) == 0) return 0;
    int error = errno;
    if (!lease->failed_close) lease->failed_close = error;
    return remember_error(lease, error);
}
int fx_private_init(struct fx_private_gate *gate) {
    memset(gate, 0, sizeof(*gate));
    return pthread_mutex_init(&gate->mutex, NULL);
}
void fx_private_lease_init(struct fx_private_lease *lease) {
    memset(lease, 0, sizeof(*lease));
    for (unsigned i = 0; i < 3; i++) lease->fd[i] = -1;
    lease->control_claim = -1;
    lease->control_mode = -1;
}
static int denied(const struct fx_private_gate *gate, const struct stat *stat) {
    if (fx_private_content_inode(gate, stat, 0) || fx_private_tree_inode(gate, stat)) return 1;
    for (size_t i = 0; i < gate->count; i++)
        if (!gate->denied[i].retired && gate->denied[i].dev == stat->st_dev && gate->denied[i].ino == stat->st_ino) return 1;
    return 0;
}
static int available_protected(struct fx_private_gate *gate) {
    for (size_t i = 0; i < gate->count; i++) if (gate->denied[i].retired) return (int)i;
    return gate->count < FX_PRIVATE_INODES ? (int)gate->count : -1;
}
static int add_protected(struct fx_private_gate *gate, const struct stat *stat) {
    for (size_t i = 0; i < gate->count; i++) if (!gate->denied[i].retired && gate->denied[i].dev == stat->st_dev && gate->denied[i].ino == stat->st_ino) { if (stat->st_nlink > 1 && S_ISREG(stat->st_mode)) gate->denied[i].aliases = 1; return (int)i; }
    size_t index = gate->count;
    for (size_t i = 0; i < gate->count; i++) if (gate->denied[i].retired) { index = i; break; }
    if (index == FX_PRIVATE_INODES) return -1;
    if (index == gate->count) gate->count++;
    gate->denied[index] = (struct fx_private_inode){ stat->st_dev, stat->st_ino, 0, 0, 0, 0, S_ISREG(stat->st_mode) && stat->st_nlink > 1, 0 };
    return (int)index;
}
static int safe_path(const char *path) {
    if (!path || path[0] != '/' || strnlen(path, FX_PRIVATE_PATH + 1) > FX_PRIVATE_PATH) return 0;
    if (path[1] == 0) return 1;
    unsigned depth = 0;
    const char *part = path + 1;
    while (*part) {
        const char *end = strchr(part, '/');
        size_t count = end ? (size_t)(end - part) : strlen(part);
        if (!count || count > 255 || (count == 1 && part[0] == '.') ||
            (count == 2 && part[0] == '.' && part[1] == '.') || ++depth > FX_PRIVATE_DEPTH) return 0;
        if (!end) return 1;
        part = end + 1;
        if (!*part) return 0;
    }
    return 0;
}
/* Caller holds gate mutex. Only metadata handles exist during traversal. Symlinks
 * (including procfs magic links in caller paths) are NEVER followed. Two metadata
 * descriptors maximum; no unbounded one-FD-per-component chain. */
static int walk(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path, int protecting, int leaf_link) {
    if (!safe_path(path)) return remember_error(lease, EINVAL);
    if (gate->poisoned) return remember_error(lease, EIO);
    if (lease->opened || lease->error || lease->fd[0] >= 0 || lease->fd[1] >= 0 || lease->fd[2] >= 0)
        return remember_error(lease, EALREADY);
    lease->opened = 1;
    lease->fd[0] = (int)syscall(SYS_openat, AT_FDCWD, "/", O_PATH | O_NOFOLLOW | O_CLOEXEC | O_DIRECTORY, 0);
    if (lease->fd[0] < 0) return remember_error(lease, errno);
    lease->metadata_opens++;
    const char *part = path + 1;
    for (;;) {
        struct stat stat;
        if (fstat(lease->fd[0], &stat)) return remember_error(lease, errno);
        if (!protecting && denied(gate, &stat)) return remember_error(lease, EACCES);
        if (!*part) return 0;
        if (!S_ISDIR(stat.st_mode)) return remember_error(lease, ENOTDIR);
        const char *end = strchr(part, '/');
        size_t count = end ? (size_t)(end - part) : strlen(part);
        char component[256]; memcpy(component, part, count); component[count] = 0;
        lease->fd[1] = (int)syscall(SYS_openat, lease->fd[0], component, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0);
        if (lease->fd[1] < 0) return remember_error(lease, errno);
        lease->metadata_opens++;
        if (fstat(lease->fd[1], &stat)) return remember_error(lease, errno);
        if (S_ISLNK(stat.st_mode) && !(leaf_link && !end)) return remember_error(lease, ELOOP);
        if (close_field(lease, 0)) { gate->poisoned = 1; return lease->error; }
        lease->fd[0] = lease->fd[1]; lease->fd[1] = -1;
        part = end ? end + 1 : "";
    }
}
int fx_private_protect(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path) {
    pthread_mutex_lock(&gate->mutex);
    int error = walk(gate, lease, path, 1, 0);
    if (!error) {
        struct stat stat;
        if (fstat(lease->fd[0], &stat)) error = remember_error(lease, errno);
        else {
            int index = add_protected(gate, &stat);
            if (index < 0) error = remember_error(lease, ENOSPC);
            else gate->denied[index].pinned = 1;
        }
    }
    pthread_mutex_unlock(&gate->mutex);
    return error;
}
static int component(const char *name) {
    if (!name) return 0;
    size_t n = strnlen(name, 256);
    return n > 0 && n <= 255 && !strchr(name, '/') && strcmp(name, ".") && strcmp(name, "..");
}
static int protect_leaf(struct fx_private_gate *gate, struct fx_private_lease *lease) {
    struct stat stat;
    if (fstat(lease->fd[0], &stat)) return remember_error(lease, errno);
    if (!denied(gate, &stat)) {
        if (add_protected(gate, &stat) < 0) return remember_error(lease, ENOSPC);
    }
    return 0;
}
int fx_private_child(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int create) {
    pthread_mutex_lock(&gate->mutex);
    int error = 0; struct stat stat;
    if (gate->poisoned || parent->error || parent->fd[0] < 0) error = EIO;
    else if (lease->opened || !component(name)) error = EINVAL;
    else if (fstat(parent->fd[0], &stat)) error = errno;
    else if (!S_ISDIR(stat.st_mode)) error = ENOTDIR;
    else if (fx_private_tree_inode(gate, &stat) || fx_private_tree_name(gate, &stat, name) || fx_private_metadata_name(gate, &stat, name)) error = EACCES;
    else {
        lease->opened = 1;
        /* Creation is explicit trusted bootstrap work, never generic read admission.
         * EEXIST is followed only by NOFOLLOW O_PATH validation, no ordinary FD. */
        if (create && mkdirat(parent->fd[0], name, 0700) && errno != EEXIST) error = errno;
        if (!error) {
            lease->fd[0] = (int)syscall(SYS_openat, parent->fd[0], name, O_PATH | O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC, 0);
            if (lease->fd[0] < 0) error = errno;
            else { lease->metadata_opens++; error = protect_leaf(gate, lease); }
        }
    }
    if (error) remember_error(lease, error);
    pthread_mutex_unlock(&gate->mutex); return error;
}
int fx_private_content_name(const struct fx_private_gate *gate, const struct stat *root, const char *name) {
    for (size_t i = 0; i < gate->content_count; i++)
        if (gate->content[i].disposition != 4 && gate->content[i].root_dev == root->st_dev && gate->content[i].root_ino == root->st_ino && !strcmp(gate->content[i].name, name)) return (int)i;
    return -1;
}
int fx_private_content_inode(const struct fx_private_gate *gate, const struct stat *stat, int64_t allowed_producer) {
    for (size_t i = 0; i < gate->content_count; i++)
        if (gate->content[i].disposition != 4 && gate->content[i].created && gate->content[i].dev == stat->st_dev && gate->content[i].ino == stat->st_ino && gate->content[i].producer != allowed_producer) return 1;
    return 0;
}
static int register_content(struct fx_private_gate *gate, struct fx_private_lease *parent, const char *name, int64_t producer, int role, int64_t catalog) {
    pthread_mutex_lock(&gate->mutex);
    struct stat root; int error = 0;
    if (gate->poisoned || parent->error || parent->fd[0] < 0) error = EIO;
    else if (!component(name) || producer <= 0) error = EINVAL;
    else if (fstat(parent->fd[0], &root)) error = errno;
    else if (!S_ISDIR(root.st_mode)) error = ENOTDIR;
    else if (fx_private_metadata_name(gate, &root, name)) error = EACCES;
    else if (fx_private_content_name(gate, &root, name) >= 0) error = EEXIST;
    else {
        size_t index = gate->content_count;
        for (size_t i = 0; i < gate->content_count; i++) if (gate->content[i].disposition == 4) { index = i; break; }
        if (index == FX_PRIVATE_CONTENTS) { pthread_mutex_unlock(&gate->mutex); return ENOSPC; }
        if (index == gate->content_count) gate->content_count++;
        struct fx_private_content *entry = &gate->content[index];
        memset(entry, 0, sizeof(*entry)); entry->root_dev = root.st_dev; entry->root_ino = root.st_ino;
        entry->producer = producer; entry->role = role; entry->catalog = catalog; memcpy(entry->name, name, strlen(name) + 1);
        struct stat existing;
        if (fstatat(parent->fd[0], name, &existing, AT_SYMLINK_NOFOLLOW) == 0) {
            /* Refuse adoption. Retain denial of this already-existing inode too,
             * including aliases outside the registered parent. No ordinary open. */
            entry->dev = existing.st_dev; entry->ino = existing.st_ino; entry->created = -1; error = EEXIST;
        } else if (errno != ENOENT) { gate->poisoned = 1; error = errno; }
    }
    pthread_mutex_unlock(&gate->mutex); return error;
}
int fx_private_register_content(struct fx_private_gate *gate, struct fx_private_lease *parent, const char *name, int64_t producer) {
    return register_content(gate, parent, name, producer, 1, 0);
}
int fx_private_register_managed_content(struct fx_private_gate *gate, struct fx_private_lease *parent, const char *name, int64_t producer, int64_t catalog) {
    if (catalog <= 0) return EINVAL;
    return register_content(gate, parent, name, producer, 2, catalog);
}
static int claim_control(struct fx_private_gate *gate, struct fx_private_lease *lease, const struct stat *stat, int64_t allowed_producer) {
    if (fx_private_content_inode(gate, stat, allowed_producer) || fx_private_tree_inode(gate, stat)) return EACCES;
    for (size_t i = 0; i < gate->count; i++) {
        if (!gate->denied[i].retired && gate->denied[i].dev == stat->st_dev && gate->denied[i].ino == stat->st_ino) {
            if (gate->denied[i].active_control || gate->denied[i].metadata_busy) return EBUSY;
            gate->denied[i].active_control = 1; lease->control_claim = (int)i; return 0;
        }
    }
    return EIO;
}
static int control_internal(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int mode, int64_t producer) {
    pthread_mutex_lock(&gate->mutex);
    int error = 0; struct stat stat;
    if (gate->poisoned || parent->error || parent->fd[0] < 0) error = EIO;
    else if (lease->opened || !component(name) || mode < 0 || mode > 3) error = EINVAL;
    else if (fstat(parent->fd[0], &stat)) error = errno;
    else if (!S_ISDIR(stat.st_mode)) error = ENOTDIR;
    else if (fx_private_tree_inode(gate, &stat) || fx_private_tree_name(gate, &stat, name) || fx_private_metadata_name(gate, &stat, name)) error = EACCES;
    else if (producer && (mode != 2 || fx_private_content_name(gate, &stat, name) < 0 ||
        gate->content[fx_private_content_name(gate, &stat, name)].producer != producer ||
        gate->content[fx_private_content_name(gate, &stat, name)].created)) error = EACCES;
    else if (!producer && fx_private_content_name(gate, &stat, name) >= 0) error = EACCES;
    else {
        lease->opened = 1; lease->parent_dev = stat.st_dev; lease->parent_ino = stat.st_ino;
        lease->fd[0] = (int)syscall(SYS_openat, parent->fd[0], name, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0);
        if (lease->fd[0] < 0 && (mode == 2 || mode == 3) && errno == ENOENT) {
            /* O_EXCL cannot acquire an existing aliased inode. Actual newly-created
             * file is retained in lease BEFORE stat/registration/lock can fail. */
            if (available_protected(gate) < 0) error = ENOSPC; // BEFORE ordinary FD or create effect.
            else lease->fd[2] = (int)syscall(SYS_openat, parent->fd[0], name, O_CREAT | O_EXCL | O_RDWR | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0600);
            if (!error && lease->fd[2] < 0) error = errno;
            else if (!error) {
                lease->ordinary_opens++;
                if (fstat(lease->fd[2], &stat)) error = errno;
                else if (add_protected(gate, &stat) < 0) error = ENOSPC;
                else error = claim_control(gate, lease, &stat, producer);
            }
        } else if (lease->fd[0] < 0) error = errno;
        else {
            lease->metadata_opens++;
            if (mode == 2) error = EEXIST;
            else if (fstat(lease->fd[0], &stat)) error = errno;
            else if (!S_ISREG(stat.st_mode)) error = ENOTSUP;
            else if ((error = protect_leaf(gate, lease)) == 0) {
                /* ALL typed control purposes share inode exclusion, including aliases.
                 * No second owner-lock descriptor exists even briefly. */
                error = claim_control(gate, lease, &stat, producer);
                char path[64]; int n = snprintf(path, sizeof(path), "/proc/self/fd/%d", lease->fd[0]);
                if (!error && (n <= 0 || (size_t)n >= sizeof(path))) error = EOVERFLOW;
                else if (!error) {
                    lease->fd[2] = (int)syscall(SYS_openat, AT_FDCWD, path, (mode == 0 ? O_RDONLY : O_RDWR) | O_CLOEXEC | O_NONBLOCK, 0);
                    if (lease->fd[2] < 0) error = errno; else lease->ordinary_opens++;
                }
            }
        }
        if (producer && lease->fd[2] >= 0) {
            struct stat actual, root;
            if (fstat(lease->fd[2], &actual) || fstat(parent->fd[0], &root)) {
                gate->poisoned = 1; if (!error) error = errno;
            } else {
                int index = fx_private_content_name(gate, &root, name);
                if (index < 0) { gate->poisoned = 1; error = EIO; }
                else { gate->content[index].dev = actual.st_dev; gate->content[index].ino = actual.st_ino; gate->content[index].created = 1; }
            }
        }
        if (!error && mode == 3) {
            struct flock lock = { .l_type = F_WRLCK, .l_whence = SEEK_SET, .l_start = 0, .l_len = 0 };
#ifdef F_OFD_SETLK
            if (fcntl(lease->fd[2], F_OFD_SETLK, &lock)) error = errno == EINVAL ? ENOTSUP : errno;
#else
            error = ENOTSUP;
#endif
        }
    }
    if (!error) lease->control_mode = mode;
    if (error) remember_error(lease, error);
    pthread_mutex_unlock(&gate->mutex); return error;
}
int fx_private_control(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int mode) {
    return control_internal(gate, lease, parent, name, mode, 0);
}
int fx_private_create_content(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int64_t producer) {
    if (producer <= 0) return EINVAL;
    return control_internal(gate, lease, parent, name, 2, producer);
}
int fx_private_user_metadata(struct fx_private_gate *gate,struct fx_private_lease *lease,const char *path){
 pthread_mutex_lock(&gate->mutex);int error=walk(gate,lease,path,0,1);pthread_mutex_unlock(&gate->mutex);return error;
}
int fx_private_user_child(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *parent,const char *name){
 pthread_mutex_lock(&gate->mutex);int error=0;struct stat root,leaf;
 if(gate->poisoned||parent->error||parent->fd[0]<0)error=EIO;
 else if(lease->opened||!component(name))error=EINVAL;
 else if(fstat(parent->fd[0],&root))error=errno;
 else if(!S_ISDIR(root.st_mode))error=ENOTDIR;
 else if(denied(gate,&root)||fx_private_content_name(gate,&root,name)>=0||fx_private_tree_name(gate,&root,name)||fx_private_metadata_name(gate,&root,name))error=EACCES;
 else{lease->opened=1;lease->fd[0]=(int)syscall(SYS_openat,parent->fd[0],name,O_PATH|O_NOFOLLOW|O_CLOEXEC,0);
  if(lease->fd[0]<0)error=errno;else{lease->metadata_opens++;if(fstat(lease->fd[0],&leaf))error=errno;else if(denied(gate,&leaf))error=EACCES;}}
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
int fx_private_user_check(struct fx_private_gate *gate,struct fx_private_lease *lease){
 pthread_mutex_lock(&gate->mutex);struct stat st;int error=lease->error;
 if(!error&&(gate->poisoned||lease->fd[0]<0))error=EIO;
 if(!error&&fstat(lease->fd[0],&st))error=errno;
 if(!error&&denied(gate,&st))error=EACCES;
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
int fx_private_user_promote(struct fx_private_gate *gate,struct fx_private_lease *lease,int directory){
 pthread_mutex_lock(&gate->mutex);struct stat before,after;int error=lease->error;
 if(!error&&(gate->poisoned||lease->fd[0]<0||lease->fd[2]>=0))error=EIO;
 if(!error&&fstat(lease->fd[0],&before))error=errno;
 if(!error&&denied(gate,&before))error=EACCES;
 if(!error&&!(directory?S_ISDIR(before.st_mode):S_ISREG(before.st_mode)))error=ENOTSUP;
 if(!error){char path[64];int n=snprintf(path,sizeof(path),"/proc/self/fd/%d",lease->fd[0]);
  if(n<=0||(size_t)n>=sizeof(path))error=EOVERFLOW;
  else{lease->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_CLOEXEC|O_NONBLOCK|(directory?O_DIRECTORY:0),0);
   if(lease->fd[2]<0)error=errno;else lease->ordinary_opens++;}
  if(!error&&fstat(lease->fd[2],&after))error=errno;
  if(!error&&(before.st_dev!=after.st_dev||before.st_ino!=after.st_ino||before.st_mode!=after.st_mode)) {gate->poisoned=1;error=ESTALE;}
 }
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
/* FD slot exists BEFORE O_EXCL effect. No existing inode is acquired then rejected.
 * Caller still owes original bound-parent policy checks and retained effect owner. */
int fx_private_user_create_file(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *parent,const char *name){
 pthread_mutex_lock(&gate->mutex);int error=0;struct stat root,created;
 if(gate->poisoned||parent->error||parent->fd[0]<0)error=EIO;
 else if(lease->opened||!component(name))error=EINVAL;
 else if(fstat(parent->fd[0],&root))error=errno;
 else if(!S_ISDIR(root.st_mode))error=ENOTDIR;
 else if(denied(gate,&root)||fx_private_content_name(gate,&root,name)>=0||fx_private_tree_name(gate,&root,name)||fx_private_metadata_name(gate,&root,name))error=EACCES;
 else{
  lease->opened=1;lease->parent_dev=root.st_dev;lease->parent_ino=root.st_ino;
  lease->fd[2]=(int)syscall(SYS_openat,parent->fd[0],name,O_CREAT|O_EXCL|O_RDWR|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC,0600);
  if(lease->fd[2]<0)error=errno;
  else{lease->ordinary_opens++;if(fstat(lease->fd[2],&created))error=errno;else if(!S_ISREG(created.st_mode)||created.st_nlink!=1||denied(gate,&created))error=EACCES;}
 }
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
int fx_private_user_write(struct fx_private_gate *gate,struct fx_private_lease *lease,const unsigned char *bytes,size_t length,int64_t offset,ssize_t *written){
 pthread_mutex_lock(&gate->mutex);struct stat actual;int error=lease->error;*written=0;
 if(!error&&(gate->poisoned||lease->fd[2]<0))error=EIO;
 if(!error&&(!length||length>32768||offset<0))error=EINVAL;
 if(!error&&fstat(lease->fd[2],&actual))error=errno;
 if(!error&&(!S_ISREG(actual.st_mode)||denied(gate,&actual)))error=EACCES;
 if(!error){*written=pwrite(lease->fd[2],bytes,length,(off_t)offset);if(*written<0)error=errno;else if(!*written)error=EIO;}
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
/* CHECKED only: held identity and current name checks precede unlink, but Linux
 * unlinkat does not atomically compare the leaf inode. The original effect actor
 * must retain post-send ambiguity and own the exact stage; this is not authority
 * derived from a caller path/stat. No protected inode/name is an exception. */
int fx_private_user_unlink_file(struct fx_private_gate *gate,struct fx_private_lease *parent,struct fx_private_lease *file,const char *name){
 pthread_mutex_lock(&gate->mutex);int error=parent->error?parent->error:file->error;struct stat root,held,named,actual;
 if(!error&&(gate->poisoned||parent->fd[0]<0||file->fd[0]<0||parent->fd[2]>=0))error=EIO;
 if(!error&&!component(name))error=EINVAL;
 if(!error&&(fstat(parent->fd[0],&root)||fstat(file->fd[0],&held)))error=errno;
 if(!error&&(!S_ISDIR(root.st_mode)||!S_ISREG(held.st_mode)||held.st_nlink!=1))error=ENOTSUP;
 if(!error&&(denied(gate,&root)||denied(gate,&held)||fx_private_content_name(gate,&root,name)>=0||fx_private_tree_name(gate,&root,name)||fx_private_metadata_name(gate,&root,name)))error=EACCES;
 if(!error&&fstatat(parent->fd[0],name,&named,AT_SYMLINK_NOFOLLOW))error=errno;
 if(!error&&(named.st_dev!=held.st_dev||named.st_ino!=held.st_ino||named.st_mode!=held.st_mode||named.st_nlink!=1))error=ESTALE;
 /* SAME held parent, no caller-path reopen, and no ordinary acquisition until
  * every source/name/private guard above has passed. */
 if(!error){char path[64];int n=snprintf(path,sizeof(path),"/proc/self/fd/%d",parent->fd[0]);
  if(n<=0||(size_t)n>=sizeof(path))error=EOVERFLOW;
  else{parent->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NONBLOCK,0);
   if(parent->fd[2]<0)error=errno;else parent->ordinary_opens++;}
  if(!error&&fstat(parent->fd[2],&actual))error=errno;
  if(!error&&(actual.st_dev!=root.st_dev||actual.st_ino!=root.st_ino||!S_ISDIR(actual.st_mode))){gate->poisoned=1;error=ESTALE;}
 }
 if(!error&&unlinkat(parent->fd[0],name,0))error=errno;
 if(!error&&fsync(parent->fd[2]))error=errno;
 if(!error&&fstat(file->fd[0],&actual))error=errno;
 if(!error&&(actual.st_dev!=held.st_dev||actual.st_ino!=held.st_ino||actual.st_nlink!=0))error=ESTALE;
 /* Even an after-effect failure stays poisoned on these actual leases. Never
  * retry the pathname or infer successful cleanup from ENOENT on a second call. */
 if(error){remember_error(parent,error);remember_error(file,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}
int fx_private_open_read(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path) {
    pthread_mutex_lock(&gate->mutex);
    int error = walk(gate, lease, path, 0, 0);
    if (!error) {
        struct stat before, after;
        if (fstat(lease->fd[0], &before)) error = remember_error(lease, errno);
        else if (!S_ISREG(before.st_mode)) error = remember_error(lease, ENOTSUP);
        else {
            char target[64];
            int n = snprintf(target, sizeof(target), "/proc/self/fd/%d", lease->fd[0]);
            if (n < 0 || (size_t)n >= sizeof(target)) error = remember_error(lease, EOVERFLOW);
            else {
                /* The only followed link is generated internally from our STILL-HELD
                 * O_PATH slot. No caller pathname is re-resolved, and no Java allocation,
                 * duplication or close wrapper occurs between check and acquisition. */
                lease->fd[2] = (int)syscall(SYS_openat, AT_FDCWD, target, O_RDONLY | O_CLOEXEC | O_NONBLOCK, 0);
                if (lease->fd[2] < 0) error = remember_error(lease, errno);
                else {
                    lease->ordinary_opens++;
                    if (fstat(lease->fd[2], &after)) error = remember_error(lease, errno);
                    else if (before.st_dev != after.st_dev || before.st_ino != after.st_ino || !S_ISREG(after.st_mode)) {
                        /* Impossible under the audited procfd path absent platform or
                         * same-process fd-table interference: never enable after this. */
                        gate->poisoned = 1; error = remember_error(lease, EIO);
                    }
                }
            }
        }
    }
    pthread_mutex_unlock(&gate->mutex);
    return error;
}
int fx_private_stat(struct fx_private_lease *lease, struct stat *stat) {
    if (lease->error || lease->fd[2] < 0) return lease->error ? lease->error : EBADF;
    return fstat(lease->fd[2], stat) ? remember_error(lease, errno) : 0;
}
int fx_private_metadata_stat(struct fx_private_lease *lease, struct stat *stat) {
    if (lease->error || lease->fd[0] < 0) return lease->error ? lease->error : EBADF;
    return fstat(lease->fd[0], stat) ? remember_error(lease, errno) : 0;
}
int fx_private_read(struct fx_private_lease *lease, unsigned char *bytes, size_t count, int64_t offset, ssize_t *result) {
    if (lease->error || lease->fd[2] < 0) return lease->error ? lease->error : EBADF;
    if (!bytes || count == 0 || count > 32768 || offset < 0) return remember_error(lease, EINVAL);
    *result = pread(lease->fd[2], bytes, count, (off_t)offset);
    if (*result < 0) return remember_error(lease, errno);
    return 0;
}
int fx_private_close(struct fx_private_gate *gate, struct fx_private_lease *lease) {
    pthread_mutex_lock(&gate->mutex);
    /* Settle ALL remaining actual resources even after the first failed raw close. */
    for (int i = 2; i >= 0; i--) (void)close_field(lease, (unsigned)i);
    if (lease->failed_close) gate->poisoned = 1;
    else if (lease->borrowed_from) {
        for (size_t i = 0; i < gate->content_count; i++) if (gate->content[i].producer == lease->borrowed_from && gate->content[i].readers) gate->content[i].readers--;
        lease->borrowed_from = 0;
    }
    if (!lease->failed_close && lease->control_claim >= 0) {
        gate->denied[lease->control_claim].active_control = 0; lease->control_claim = -1;
    }
    if (!lease->failed_close && lease->tree_node > 0) gate->tree[lease->tree_node-1].closed = 1;
    if (!lease->failed_close && !lease->error && lease->tree_incomplete_node>0) gate->tree[lease->tree_incomplete_node-1].incomplete_validated=1;
    if (!lease->failed_close && !lease->error && lease->tree_validation_ready && lease->tree_validation_node > 0) gate->tree[lease->tree_validation_node-1].validated = 1;
    if (!lease->failed_close && lease->tree_reader_node > 0) { gate->tree[lease->tree_reader_node-1].readers--; lease->tree_reader_node=0; }
    if (!lease->failed_close && !lease->error && lease->tree_disposition_node > 0 && gate->tree[lease->tree_disposition_node-1].disposition==2) gate->tree[lease->tree_disposition_node-1].disposition=3;
    int error = lease->failed_close;
    pthread_mutex_unlock(&gate->mutex);
    return error;
}

/* Platform ancestor policy is intentionally distinct from generic user traversal. */
int fx_private_android_ancestor(const struct stat *stat) {
    if (!S_ISDIR(stat->st_mode) || (stat->st_uid != 0 && stat->st_uid != 1000) || (stat->st_mode & 0002)) return EACCES;
    if ((stat->st_mode & 0020) && stat->st_gid != 0 && stat->st_gid != 1000) return EACCES;
    return 0;
}
int fx_private_android_root(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, const char *package, int uid, const char *data_dir) {
    if (!package || !data_dir || uid < 0 || (uid_t)uid != getuid() || uid % 100000 < 10000 || uid % 100000 > 19999) return EPERM;
    size_t length = strnlen(package, 256);
    if (!length || length > 255) return EINVAL;
    for (size_t i = 0; i < length; i++) if (!((package[i] >= 'a' && package[i] <= 'z') || (package[i] >= 'A' && package[i] <= 'Z') ||
        (package[i] >= '0' && package[i] <= '9') || package[i] == '_' || package[i] == '.')) return EINVAL;
    if (package[0] == '.' || package[length - 1] == '.' || strstr(package, "..")) return EINVAL;
    char ce[FX_PRIVATE_PATH + 1], de[FX_PRIVATE_PATH + 1], legacy[FX_PRIVATE_PATH + 1];
    snprintf(ce, sizeof(ce), "/data/user/%d/%s", uid / 100000, package);
    snprintf(de, sizeof(de), "/data/user_de/%d/%s", uid / 100000, package);
    snprintf(legacy, sizeof(legacy), "/data/data/%s", package);
    int ce_path = !strcmp(data_dir, ce);
    if (!ce_path && strcmp(data_dir, de) && (uid / 100000 != 0 || strcmp(data_dir, legacy))) return ENOTSUP;
    pthread_mutex_lock(&gate->mutex);
    int error = 0;
    if (gate->poisoned || lease->opened || anchor->opened) error = EIO;
    else {
        lease->opened = 1; anchor->opened = 1;
        lease->fd[0] = (int)syscall(SYS_openat, AT_FDCWD, "/", O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
        if (lease->fd[0] < 0) error = errno; else lease->metadata_opens++;
        const char *part = data_dir + 1; unsigned component_index = 0;
        while (!error && *part) {
            struct stat current;
            if (fstat(lease->fd[0], &current)) { error = errno; break; }
            if ((error = fx_private_android_ancestor(&current))) break;
            const char *end = strchr(part, '/'); size_t n = end ? (size_t)(end - part) : strlen(part);
            char name[256]; if (!n || n > 255) { error = EINVAL; break; } memcpy(name, part, n); name[n] = 0;
            lease->fd[1] = (int)syscall(SYS_openat, lease->fd[0], name, O_PATH | O_NOFOLLOW | O_CLOEXEC, 0);
            if (lease->fd[1] < 0) { error = errno; break; } lease->metadata_opens++;
            struct stat next;
            if (fstat(lease->fd[1], &next)) { error = errno; break; }
            if (S_ISLNK(next.st_mode)) {
                if (!ce_path || uid / 100000 != 0 || component_index != 2 || strcmp(name, "0") || anchor->fd[0] < 0 || (next.st_uid != 0 && next.st_uid != 1000)) { error = ELOOP; break; }
                char target[32]; ssize_t got = readlinkat(lease->fd[1], "", target, sizeof(target));
                if (got != 10 || memcmp(target, "/data/data", 10)) { error = ELOOP; break; }
                /* Target is relative to the actual held /data directory captured before
                 * entering user, never a string-replaced caller path or ordinary FD. */
                lease->fd[2] = (int)syscall(SYS_openat, anchor->fd[0], "data", O_PATH | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC, 0);
                if (lease->fd[2] < 0) { error = errno; break; } lease->metadata_opens++;
                if (close_field(lease, 1)) { error = lease->error; break; }
                lease->fd[1] = lease->fd[2]; lease->fd[2] = -1;
            }
            if (component_index == 1 && ce_path) {
                anchor->fd[0] = lease->fd[0]; lease->fd[0] = -1; /* SAME held /data, no dup/reopen. */
            } else if (close_field(lease, 0)) { error = lease->error; break; }
            lease->fd[0] = lease->fd[1]; lease->fd[1] = -1;
            part = end ? end + 1 : ""; component_index++;
        }
        if (!error) {
            struct stat actual;
            if (fstat(lease->fd[0], &actual)) error = errno;
            else if (!S_ISDIR(actual.st_mode) || actual.st_uid != (uid_t)uid || (actual.st_mode & 0077)) error = EACCES;
            else error = protect_leaf(gate, lease);
        }
    }
    if (error) remember_error(lease, error);
    if (lease->failed_close) gate->poisoned = 1;
    pthread_mutex_unlock(&gate->mutex); return error;
}
int fx_private_android_child_permissions(const struct stat *parent, const struct stat *child, uid_t uid) {
    if (!S_ISDIR(parent->st_mode) || !S_ISDIR(child->st_mode) || parent->st_uid != uid || child->st_uid != uid || (parent->st_mode & 0777) != 0700) return EACCES;
    mode_t mode = child->st_mode & 0777;
    return mode == 0700 || mode == 0771 ? 0 : EACCES;
}

void fx_private_snapshot_replaced(struct fx_private_gate *gate, struct fx_private_lease *target) {
    pthread_mutex_lock(&gate->mutex); struct stat actual;
    if (target->fd[0] >= 0 && !fstat(target->fd[0], &actual) && S_ISREG(actual.st_mode) && !fx_private_content_inode(gate, &actual, 0)) {
        for (size_t i = 0; i < gate->count; i++) {
            struct fx_private_inode *entry = &gate->denied[i];
            if (entry->retired || entry->dev != actual.st_dev || entry->ino != actual.st_ino) continue;
            if (actual.st_nlink > 0) entry->aliases = 1;
            else if (!entry->pinned && !entry->aliases && !entry->active_control) entry->unlinked_snapshot = 1;
        }
    }
    pthread_mutex_unlock(&gate->mutex);
}
void fx_private_compact_controls(struct fx_private_gate *gate, struct fx_private_lease *const *leases, size_t count) {
    if (count > 64 || (count && !leases)) return;
    pthread_mutex_lock(&gate->mutex);
    if (!gate->poisoned) for (size_t i = 0; i < gate->count; i++) {
        struct fx_private_inode *entry = &gate->denied[i];
        if (entry->metadata_busy || entry->retired || entry->pinned || entry->aliases || entry->active_control || !entry->unlinked_snapshot) continue;
        struct stat candidate = { .st_dev = entry->dev, .st_ino = entry->ino };
        if (fx_private_content_inode(gate, &candidate, 0)) continue;
        int held = 0;
        for (size_t j = 0; j < count && !held; j++) {
            if (leases[j]->failed_close) { held = 1; break; }
            for (unsigned k = 0; k < 3; k++) if (leases[j]->fd[k] >= 0) {
                struct stat actual;
                if (fstat(leases[j]->fd[k], &actual) || (actual.st_dev == entry->dev && actual.st_ino == entry->ino)) { held = 1; break; }
            }
        }
        if (!held) entry->retired = 1;
    }
    pthread_mutex_unlock(&gate->mutex);
}

/* ARCHIVE_TREE: bounded independent manifest. Caller holds bridge, then gate mutex.
 * Tokens are indexes into this SAME gate, never supplied paths to adopt. */
int fx_private_tree_inode(const struct fx_private_gate *gate, const struct stat *st) {
    for (size_t i=0;i<gate->tree_count;i++) if (gate->tree[i].created && gate->tree[i].disposition!=3 && gate->tree[i].actual.st_dev==st->st_dev && gate->tree[i].actual.st_ino==st->st_ino) return 1;
    return 0;
}
int fx_private_tree_name(const struct fx_private_gate *gate, const struct stat *p, const char *name) {
    for (size_t i=0;i<gate->tree_count;i++) {
        const struct fx_private_tree_node *n=&gate->tree[i];
        dev_t dev=n->parent<0?gate->tree_parent_dev:gate->tree[n->parent].actual.st_dev;
        ino_t ino=n->parent<0?gate->tree_parent_ino:gate->tree[n->parent].actual.st_ino;
        if(dev==p->st_dev && ino==p->st_ino && !strcmp(name,n->name)) return 1;
    }
    return 0;
}
int fx_private_tree_create(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int parent, const char *name, int directory, int64_t writer) {
    pthread_mutex_lock(&gate->mutex);
    int error=0; struct stat st; int chain[257]; unsigned depth=0;
    if(!gate->tree || gate->poisoned || gate->tree_frozen || lease->opened || anchor->error || !component(name) || strchr(name,'\\') || gate->tree_count>=FX_PRIVATE_TREE_NODES) error=EACCES;
    else if(parent < -1 || (parent>=0 && ((size_t)parent>=gate->tree_count || !gate->tree[parent].directory || gate->tree[parent].created!=1 || !gate->tree[parent].closed))) error=EINVAL;
    else if(parent<0 && gate->tree_count) error=EEXIST;
    if(!error && fstat(anchor->fd[0],&st)) error=errno;
    if(!error && parent>=0 && (st.st_dev!=gate->tree_parent_dev || st.st_ino!=gate->tree_parent_ino)) error=ESTALE;
    for(int p=parent;!error && p>=0;p=gate->tree[p].parent) { if(depth>=256) error=EOVERFLOW; else chain[depth++]=p; }
    if(!error) {
        lease->opened=1;
        lease->fd[0]=(int)syscall(SYS_openat,anchor->fd[0],".",O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC,0);
        if(lease->fd[0]<0) error=errno;
    }
    while(!error && depth) {
        struct fx_private_tree_node *p=&gate->tree[chain[--depth]];
        lease->fd[1]=(int)syscall(SYS_openat,lease->fd[0],p->name,O_PATH|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC,0);
        if(lease->fd[1]<0) error=errno;
        else if(fstat(lease->fd[1],&st)) error=errno;
        else if(st.st_dev!=p->actual.st_dev || st.st_ino!=p->actual.st_ino) error=ESTALE;
        if(!error && close_field(lease,0)) { gate->poisoned=1; error=EIO; }
        if(!error) { lease->fd[0]=lease->fd[1]; lease->fd[1]=-1; }
    }
    if(!error && fstat(lease->fd[0],&st)) error=errno;
    if(!error && fx_private_metadata_name(gate,&st,name))error=EACCES;
    if(!error && fx_private_tree_name(gate,&st,name)) error=EEXIST;
    if(!error) {
        size_t index=gate->tree_count++; struct fx_private_tree_node *node=&gate->tree[index];
        memset(node,0,sizeof(*node)); node->parent=parent; node->directory=directory; node->writer=writer;
        if(parent>=0){gate->tree[parent].child_count++;gate->tree[parent].child_name_bytes+=(unsigned)strlen(name);}
        node->depth=parent<0?0:gate->tree[parent].depth+1; memcpy(node->name,name,strlen(name)+1);
        if(parent<0) { gate->tree_parent_dev=st.st_dev; gate->tree_parent_ino=st.st_ino; }
        lease->tree_node=(int)index+1; /* Reservation BEFORE mkdir/open. Unknown never evicted. */
        if(directory) {
            if(mkdirat(lease->fd[0],name,0700)) error=errno;
            else {
                lease->fd[1]=(int)syscall(SYS_openat,lease->fd[0],name,O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC,0);
                if(lease->fd[1]<0) { gate->poisoned=1; error=errno; }
                else if(fstat(lease->fd[1],&node->actual)) { gate->poisoned=1; error=errno; }
                else node->created=1;
            }
        } else {
            lease->fd[2]=(int)syscall(SYS_openat,lease->fd[0],name,O_CREAT|O_EXCL|O_RDWR|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK,0600);
            if(lease->fd[2]<0) error=errno;
            else if(fstat(lease->fd[2],&node->actual)) { gate->poisoned=1; error=errno; }
            else { node->created=1; lease->ordinary_opens++; }
        }
        if(error) {
            /* Never adopt existing object; deny its inode/aliases if metadata available. */
            if(!node->created && fstatat(lease->fd[0],name,&node->actual,AT_SYMLINK_NOFOLLOW)==0) node->created=-1;
        }
    }
    if(error) remember_error(lease,error);
    pthread_mutex_unlock(&gate->mutex); return error;
}

/* Final frozen-tree validation. No ordinary file reads, directory data only from
 * the SAME held leaf. All resources captured in caller lease before syscalls. */
int fx_private_tree_inspect(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int node, int for_read) {
    pthread_mutex_lock(&gate->mutex);int error=0;struct stat st,root;int chain[257];unsigned depth=0;
    if(!gate->tree || gate->poisoned || gate->tree_frozen!=((for_read==3||for_read==4)?3:(for_read?2:1)) || node<0 || (size_t)node>=gate->tree_count || lease->opened || anchor->error)error=EACCES;
    if(!error && for_read==1){if(gate->tree[node].directory || !gate->tree[node].validated || gate->tree[node].readers>=32)error=EACCES;
        else{lease->tree_reader_node=node+1;gate->tree[node].readers++;}}
    if(!error && (fstat(anchor->fd[0],&root) || root.st_dev!=gate->tree_parent_dev || root.st_ino!=gate->tree_parent_ino))error=ESTALE;
    for(int p=node;!error && p>=0;p=gate->tree[p].parent){if(depth>=257)error=EOVERFLOW;else chain[depth++]=p;}
    if(!error){lease->opened=1;lease->fd[0]=(int)syscall(SYS_openat,anchor->fd[0],".",O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC,0);if(lease->fd[0]<0)error=errno;}
    while(!error && depth){
        struct fx_private_tree_node *n=&gate->tree[chain[--depth]];
        lease->fd[1]=(int)syscall(SYS_openat,lease->fd[0],n->name,O_PATH|O_NOFOLLOW|O_CLOEXEC,0);
        if(lease->fd[1]<0)error=errno;
        else if(fstat(lease->fd[1],&st))error=errno;
        else if(n->created!=1 || st.st_dev!=n->actual.st_dev || st.st_ino!=n->actual.st_ino || (st.st_mode&S_IFMT)!=(n->actual.st_mode&S_IFMT))error=ESTALE;
        if(!error && close_field(lease,0)){gate->poisoned=1;error=EIO;}
        if(!error){lease->fd[0]=lease->fd[1];lease->fd[1]=-1;}
    }
    struct fx_private_tree_node *n=error?NULL:&gate->tree[node];
    if(!error && (!n->closed || (for_read==3?n->incomplete_validated:(for_read==4?!n->incomplete_validated:(for_read?!n->validated:n->validated))) || st.st_mode!=n->actual.st_mode || st.st_uid!=n->actual.st_uid || st.st_gid!=n->actual.st_gid))error=ESTALE;
    if(!error && !n->directory && ((!n->sealed && !((for_read==3||for_read==4)&&n->cleanup_recorded)) || !S_ISREG(st.st_mode) || st.st_nlink!=1 || st.st_size!=n->actual.st_size || st.st_mtim.tv_sec!=n->actual.st_mtim.tv_sec || st.st_mtim.tv_nsec!=n->actual.st_mtim.tv_nsec || st.st_ctim.tv_sec!=n->actual.st_ctim.tv_sec || st.st_ctim.tv_nsec!=n->actual.st_ctim.tv_nsec))error=ESTALE;
    if(!error && n->directory && (for_read==2||for_read==4) && (st.st_nlink!=n->actual.st_nlink || st.st_size!=n->actual.st_size || st.st_mtim.tv_sec!=n->actual.st_mtim.tv_sec || st.st_mtim.tv_nsec!=n->actual.st_mtim.tv_nsec || st.st_ctim.tv_sec!=n->actual.st_ctim.tv_sec || st.st_ctim.tv_nsec!=n->actual.st_ctim.tv_nsec))error=ESTALE;
    if(!error && !n->directory && for_read!=2 && for_read!=3 && for_read!=4){
        char path[64];int length=snprintf(path,sizeof(path),"/proc/self/fd/%d",lease->fd[0]);
        if(length<=0 || (size_t)length>=sizeof(path))error=EOVERFLOW;
        else {lease->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_CLOEXEC|O_NONBLOCK,0);if(lease->fd[2]<0)error=errno;else lease->ordinary_opens++;}
        struct stat same;if(!error && (fstat(lease->fd[2],&same)||same.st_dev!=st.st_dev||same.st_ino!=st.st_ino))error=ESTALE;
    }
    if(!error && n->directory){
        char path[64];int length=snprintf(path,sizeof(path),"/proc/self/fd/%d",lease->fd[0]);
        if(length<=0 || (size_t)length>=sizeof(path))error=EOVERFLOW;
        else {lease->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NONBLOCK,0);if(lease->fd[2]<0)error=errno;else lease->ordinary_opens++;}
        struct stat same;
        if(!error && (fstat(lease->fd[2],&same) || same.st_dev!=st.st_dev || same.st_ino!=st.st_ino))error=ESTALE;
        unsigned expected=n->child_count,found=0,calls=0;unsigned char seen[FX_PRIVATE_TREE_NODES]={0},buffer[16384];
        while(!error){
            if(++calls>expected+3){error=EOVERFLOW;break;}
            ssize_t count=syscall(SYS_getdents64,lease->fd[2],buffer,sizeof(buffer));
            if(count<0){error=errno;break;}if(!count)break;
            if((size_t)count>sizeof(buffer)){error=EIO;break;}
            size_t offset=0;
            while(!error && offset<(size_t)count){
                if((size_t)count-offset<20){error=EIO;break;}uint16_t size;memcpy(&size,buffer+offset+16,2);
                if(size<20 || size>(size_t)count-offset){error=EIO;break;}
                char *name=(char*)buffer+offset+19;size_t len=strnlen(name,size-19);
                if(!len || len>255 || len==(size_t)size-19){error=EIO;break;}
                if(strcmp(name,".") && strcmp(name,"..")){
                    int selected=-1;size_t low=0,high=gate->tree_count;
                    while(low<high){size_t middle=low+(high-low)/2;int index=gate->tree_order[middle];struct fx_private_tree_node *candidate=&gate->tree[index];
                        int cmp=candidate->parent==node?strcmp(candidate->name,name):(candidate->parent<node?-1:1);
                        if(cmp<0)low=middle+1;else if(cmp>0)high=middle;else{selected=index;break;}}
                    if(selected<0 || seen[selected] || ++found>expected)error=ESTALE;else seen[selected]=1;
                }offset+=size;
            }
        }
        if(!error && found!=expected)error=ESTALE;
        if(!error && !for_read && fsync(lease->fd[2]))error=errno;
        if(!error && fstat(lease->fd[2],&same))error=errno;
        if(!error && (same.st_dev!=st.st_dev || same.st_ino!=st.st_ino || same.st_mode!=st.st_mode || same.st_uid!=st.st_uid || same.st_gid!=st.st_gid || same.st_mtim.tv_sec!=st.st_mtim.tv_sec || same.st_mtim.tv_nsec!=st.st_mtim.tv_nsec || same.st_ctim.tv_sec!=st.st_ctim.tv_sec || same.st_ctim.tv_nsec!=st.st_ctim.tv_nsec))error=ESTALE;
        if(!error)st=same;
    }
    if(!error && for_read==3){n->actual=st;lease->tree_incomplete_node=node+1;}
    else if(!error && !for_read){n->actual=st;lease->tree_validation_node=node+1;lease->tree_validation_ready=n->directory;}
    else remember_error(lease,error);
    pthread_mutex_unlock(&gate->mutex);return error;
}

/* Exact private node removal only. Caller has frozen original catalog admission,
 * joined readers and durably recorded DISPOSING; Native alone cannot prove that. */
static int tree_remove(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *anchor,int node,int incomplete){
 pthread_mutex_lock(&gate->mutex);int error=0;struct stat st,actual;int chain[257];unsigned depth=0;
 if(gate->poisoned||gate->tree_frozen!=(incomplete?3:2)||node<0||(size_t)node>=gate->tree_count||lease->opened||anchor->error)error=EACCES;
 struct fx_private_tree_node *n=error?NULL:&gate->tree[node];
 if(!error&&(!(incomplete?n->incomplete_validated:n->validated)||n->disposition||n->readers))error=EACCES;
 for(size_t i=0;!error&&i<gate->tree_count;i++)if(gate->tree[i].parent==node&&gate->tree[i].disposition!=3)error=EBUSY;
 if(!error&&(fstat(anchor->fd[0],&st)||st.st_dev!=gate->tree_parent_dev||st.st_ino!=gate->tree_parent_ino))error=ESTALE;
 for(int p=error?-1:n->parent;!error&&p>=0;p=gate->tree[p].parent){if(depth>=256)error=EOVERFLOW;else chain[depth++]=p;}
 if(!error){lease->opened=1;lease->fd[0]=(int)syscall(SYS_openat,anchor->fd[0],".",O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC,0);if(lease->fd[0]<0)error=errno;}
 while(!error&&depth){struct fx_private_tree_node *p=&gate->tree[chain[--depth]];
  lease->fd[1]=(int)syscall(SYS_openat,lease->fd[0],p->name,O_PATH|O_NOFOLLOW|O_DIRECTORY|O_CLOEXEC,0);
  if(lease->fd[1]<0)error=errno;else if(fstat(lease->fd[1],&st))error=errno;else if(p->disposition||st.st_dev!=p->actual.st_dev||st.st_ino!=p->actual.st_ino)error=ESTALE;
  if(!error&&close_field(lease,0)){gate->poisoned=1;error=EIO;}if(!error){lease->fd[0]=lease->fd[1];lease->fd[1]=-1;}}
 if(!error){n->disposition=1;lease->tree_disposition_node=node+1; /* Intent BEFORE target check/effect; no replay. */
  if(fstatat(lease->fd[0],n->name,&actual,AT_SYMLINK_NOFOLLOW))error=errno;
  else if(actual.st_dev!=n->actual.st_dev||actual.st_ino!=n->actual.st_ino||actual.st_mode!=n->actual.st_mode||actual.st_uid!=n->actual.st_uid||actual.st_gid!=n->actual.st_gid)error=ESTALE;
  else if(!n->directory&&(actual.st_nlink!=1||actual.st_size!=n->actual.st_size||actual.st_mtim.tv_sec!=n->actual.st_mtim.tv_sec||actual.st_mtim.tv_nsec!=n->actual.st_mtim.tv_nsec||actual.st_ctim.tv_sec!=n->actual.st_ctim.tv_sec||actual.st_ctim.tv_nsec!=n->actual.st_ctim.tv_nsec))error=ESTALE;
  if(!error){char path[64];int length=snprintf(path,sizeof(path),"/proc/self/fd/%d",lease->fd[0]);
   if(length<=0||(size_t)length>=sizeof(path))error=EOVERFLOW;
   else{lease->fd[2]=(int)syscall(SYS_openat,AT_FDCWD,path,O_RDONLY|O_DIRECTORY|O_CLOEXEC|O_NONBLOCK,0);if(lease->fd[2]<0)error=errno;else lease->ordinary_opens++;}
   if(!error&&fstat(lease->fd[0],&st))error=errno;
   if(!error&&(fstat(lease->fd[2],&actual)||actual.st_dev!=st.st_dev||actual.st_ino!=st.st_ino))error=ESTALE;
   /* Exclusive same-UID private ownership required: stat+unlink is not atomic inode compare. */
   if(!error&&unlinkat(lease->fd[0],n->name,n->directory?AT_REMOVEDIR:0))error=errno;
   if(!error&&fsync(lease->fd[2]))error=errno;
   if(!error)n->disposition=2;
  }
 }
 if(error){remember_error(lease,error);}
 pthread_mutex_unlock(&gate->mutex);return error;
}

int fx_private_tree_remove(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *anchor,int node){
 return tree_remove(gate,lease,anchor,node,0);
}
int fx_private_tree_remove_incomplete(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *anchor,int node){
 return tree_remove(gate,lease,anchor,node,1);
}

int fx_private_metadata_name(const struct fx_private_gate *gate,const struct stat *parent,const char *name){
 if(!gate->metadata)return 0;
 for(unsigned i=0;i<FX_METADATA_REMOVALS;i++){const struct fx_metadata_removal *m=&gate->metadata[i];
  if(m->phase>0&&m->phase<4&&m->parent_dev==parent->st_dev&&m->parent_ino==parent->st_ino&&!strcmp(m->name,name))return 1;}
 return 0;
}
