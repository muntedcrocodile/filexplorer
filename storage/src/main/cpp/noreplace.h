#ifndef FILEXPLORER_NOREPLACE_H
#define FILEXPLORER_NOREPLACE_H
#include <stddef.h>
/* No ownership transfer: both directory descriptors remain the caller's. Returns errno or 0. */
int fx_rename_noreplace(int from_fd, const char *from, int to_fd, const char *to);
int fx_unlink_alias(int parent_fd, const char *name);
int fx_unlink_status(int error);
int fx_component_valid(const unsigned char *name, size_t length);
/* Private JNI status ABI. The low 32 bits separately preserve the actual errno. */
enum fx_rename_status { FX_OK, FX_CONFLICT, FX_UNSUPPORTED, FX_DENIED, FX_MISSING, FX_INVALID, FX_AMBIGUOUS };
int fx_rename_status(int error);
#endif
