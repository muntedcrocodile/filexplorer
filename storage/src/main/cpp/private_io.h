#ifndef FILEXPLORER_PRIVATE_IO_H
#define FILEXPLORER_PRIVATE_IO_H
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>
#include <sys/stat.h>

/* No Java FileDescriptor/PFD is ever constructed. These structures must already be
 * owned before calling any acquiring function. Every descriptor goes directly into
 * a reserved field; close attempts invalidate the number BEFORE the syscall. */
#define FX_PRIVATE_INODES 4096
#define FX_PRIVATE_PATH 4096
#define FX_PRIVATE_DEPTH 256
#define FX_PRIVATE_CONTENTS 128
#define FX_PRIVATE_TREE_NODES 10001 /* Separate ARCHIVE_TREE role, NOT control quota. */
struct fx_private_tree_node {
    unsigned readers; int parent; int directory; int created; int closed; int sealed; int validated; int disposition; int cleanup_recorded; int incomplete_validated;
    unsigned depth; unsigned child_count; unsigned child_name_bytes; int64_t writer;
    char name[256]; struct stat actual; unsigned char sha256[32];
};
struct fx_private_inode { dev_t dev; ino_t ino; unsigned active_control; int retired; int pinned; int unlinked_snapshot; int aliases; int metadata_busy; };
struct fx_private_lease {
    int fd[3]; /* traversal current, traversal next, ordinary reader */
    int failed_close;
    int error;
    int opened;
    unsigned ordinary_opens;
    unsigned metadata_opens;
    int control_claim;
    int control_mode;
    dev_t parent_dev; ino_t parent_ino;
    int64_t borrowed_from;
    int tree_node; /* index+1, zero means not a tree resource */
    int tree_validation_node; int tree_validation_ready; int tree_reader_node; int tree_disposition_node; int tree_incomplete_node;
};
struct fx_private_content {
    int64_t producer;
    int role; /*1 archive,2 managed*/
    int64_t catalog;
    int64_t consumer;
    int64_t consumer_cap;
    int64_t consumer_reserved;
    int consumer_frozen;
    dev_t root_dev; ino_t root_ino;
    char name[256];
    dev_t dev; ino_t ino;
    int created;
    int sealed;
    int frozen;
    unsigned readers;
    int writer_closed;
    int disposition; int cleanup_recorded; int incomplete_validated; /*0live,1intent/unknown,2synced awaitingclose,3disposed,4retired*/
    int64_t disposition_slot;
    int disposition_dir_closed;
    struct stat sealed_stat;
    unsigned char sha256[32];
};
#define FX_METADATA_REMOVALS 64
struct fx_metadata_removal {
 int phase,control_index,file_closed,directory_closed;
 int64_t file,directory;dev_t parent_dev,dev;ino_t parent_ino,ino;char name[256];
};
struct fx_private_gate {
    pthread_mutex_t mutex;
    struct fx_private_inode denied[FX_PRIVATE_INODES];
    size_t count;
    struct fx_private_content content[FX_PRIVATE_CONTENTS];
    size_t content_count;
    int poisoned;
    struct fx_metadata_removal *metadata;
    struct fx_private_tree_node *tree; /* bridge-owned fixed table; no large per-thread stack allocation */
    size_t tree_count; int tree_manifest_attempted; int tree_claim_attempted; int tree_read_attempted; int tree_incomplete_attempted; int tree_frozen; int *tree_order;
    dev_t tree_parent_dev; ino_t tree_parent_ino;
    /* This low-level field is not a product graph seal. The JNI layer does not
     * expose a public set-sealed boolean; graph authority is a separate layer. */
};
int fx_private_android_child_permissions(const struct stat *parent, const struct stat *child, uid_t uid);
void fx_private_snapshot_replaced(struct fx_private_gate *gate, struct fx_private_lease *target);
void fx_private_compact_controls(struct fx_private_gate *gate, struct fx_private_lease *const *leases, size_t count);
int fx_private_android_ancestor(const struct stat *stat);
int fx_private_android_root(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *anchor, const char *package, int uid, const char *data_dir);
int fx_private_init(struct fx_private_gate *gate);
void fx_private_lease_init(struct fx_private_lease *lease);
int fx_private_protect(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path);
/* Relative exact-member primitives; caller must hold the bridge mutex and retain
 * both leases. Root membership is never supplied as an integer from app/UI code. */
int fx_private_child(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int create);
int fx_private_register_managed_content(struct fx_private_gate *gate, struct fx_private_lease *parent, const char *name, int64_t producer, int64_t catalog);
int fx_private_register_content(struct fx_private_gate *gate, struct fx_private_lease *parent, const char *name, int64_t producer);
int fx_private_create_content(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int64_t producer);
/* Caller holds gate mutex for these pure actual namespace/inode tests. */
int fx_private_content_name(const struct fx_private_gate *gate, const struct stat *root, const char *name);
int fx_private_content_inode(const struct fx_private_gate *gate, const struct stat *stat, int64_t allowed_producer);
int fx_private_control(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name, int mode);
int fx_private_open_read(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path);
/* Generic user primitives. No trusted-control exemption. Leaf metadata may inspect
 * a link itself; traversal NEVER follows it. Promotion rechecks all inode denials. */
int fx_private_user_metadata(struct fx_private_gate *gate, struct fx_private_lease *lease, const char *path);
int fx_private_user_child(struct fx_private_gate *gate, struct fx_private_lease *lease, struct fx_private_lease *parent, const char *name);
int fx_private_user_check(struct fx_private_gate *gate, struct fx_private_lease *lease);
int fx_private_user_promote(struct fx_private_gate *gate, struct fx_private_lease *lease, int directory);
int fx_private_user_create_file(struct fx_private_gate *gate,struct fx_private_lease *lease,struct fx_private_lease *parent,const char *name);
int fx_private_user_write(struct fx_private_gate *gate,struct fx_private_lease *lease,const unsigned char *bytes,size_t length,int64_t offset,ssize_t *written);
int fx_private_user_unlink_file(struct fx_private_gate *gate,struct fx_private_lease *parent,struct fx_private_lease *file,const char *name);
/* Exact held metadata leaf, for internal bridge inspection only. */
int fx_private_metadata_stat(struct fx_private_lease *lease, struct stat *stat);
int fx_private_stat(struct fx_private_lease *lease, struct stat *stat);
int fx_private_read(struct fx_private_lease *lease, unsigned char *bytes, size_t count, int64_t offset, ssize_t *result);
int fx_private_close(struct fx_private_gate *gate, struct fx_private_lease *lease);
int fx_private_metadata_name(const struct fx_private_gate *gate,const struct stat *parent,const char *name);
int fx_private_tree_inode(const struct fx_private_gate *gate, const struct stat *stat);
int fx_private_tree_name(const struct fx_private_gate *gate, const struct stat *parent, const char *name);
int fx_private_tree_create(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int parent, const char *name, int directory, int64_t writer);
int fx_private_tree_remove(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int node);
int fx_private_tree_remove_incomplete(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int node);
int fx_private_tree_inspect(struct fx_private_gate *gate, struct fx_private_lease *lease,
    struct fx_private_lease *anchor, int node, int for_read);
#endif
