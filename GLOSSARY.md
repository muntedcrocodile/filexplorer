# FileXplorer

FileXplorer is a technical file explorer for Android, including GrapheneOS. Its vocabulary describes the filesystem information a user navigates and inspects.

## Language

**Directory**:
A filesystem location containing entries for files and other directories.
_Avoid_: Folder when naming filesystem concepts

**Full path**:
The complete, exact filesystem path identifying a directory or entry, rather than a shortened label or display name.
_Avoid_: Friendly path, breadcrumb label

**Location address**:
The complete identity of a browsable location: a local path, an endpoint-qualified remote path, a labeled document URI, or an archive container and member path.
_Avoid_: Filesystem path when referring to a non-filesystem address

**Tab**:
An independent open directory context with its own current location and navigation history.
_Avoid_: Directory session

**Detailed listing**:
A list of directory entries exposing the information expected from `ls -al`.
_Avoid_: Gallery, grid

**Document location**:
A provider-backed location identified by a document URI, which may have no corresponding filesystem path.
_Avoid_: Filesystem path when referring to a document URI

**Embedded terminal**:
An interactive command-line session used within FileXplorer.
_Avoid_: Root shell when no root privileges are available

**Job**:
A queued or running file operation with inspectable progress and a recorded outcome, including completed items and failures.
_Avoid_: Transaction when completion cannot be rolled back as a whole
