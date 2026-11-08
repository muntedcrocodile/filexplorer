# FileXplorer

FileXplorer is a technical file explorer for Android, including GrapheneOS. Its vocabulary describes the filesystem information a user navigates and inspects.

## Language

**Directory**:
A filesystem location containing entries for files and other directories.
_Avoid_: Folder when naming filesystem concepts

**Full path**:
The complete, exact filesystem path identifying a directory or entry, rather than a shortened label or display name.
_Avoid_: Friendly path, breadcrumb label

**Detailed listing**:
A list of directory entries exposing the information expected from `ls -al`.
_Avoid_: Gallery, grid
