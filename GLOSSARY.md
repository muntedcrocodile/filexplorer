# FileXplorer

FileXplorer is a technical file explorer for Android, including GrapheneOS. Its vocabulary describes the filesystem information a user navigates and inspects.

## Language

**Directory**:
A filesystem location containing entries for files and other directories.
_Avoid_: Folder when naming filesystem concepts

**Directory identity**:
The identity of a directory itself, independent of its address spelling and changes to its entries.
_Avoid_: Directory revision, path equality

**Directory revision**:
An observed version of a directory's state, which may change when entries are created, removed or renamed.
_Avoid_: Directory identity

**Full path**:
The complete, exact filesystem path identifying a directory or entry, rather than a shortened label or display name.
_Avoid_: Friendly path, breadcrumb label

**Location address**:
The complete identity of a browsable location: a local path, an endpoint-qualified remote path, a labeled document URI, or an archive container and member path.
_Avoid_: Filesystem path when referring to a non-filesystem address

**Tab**:
An independent directory context containing both an explorer view and a terminal, with a shared current location and its own navigation history and selection.
_Avoid_: Directory session, explorer-only tab

**Detailed listing**:
A list of directory entries exposing the information expected from `ls -al`.
_Avoid_: Gallery, grid

**Document location**:
A provider-backed location identified by a document URI, which may have no corresponding filesystem path.
_Avoid_: Filesystem path when referring to a document URI

**Embedded terminal**:
A live interactive view of a real local or remote shell, where typing reaches the shell or its foreground program directly.
_Avoid_: Command-and-send form, root shell when no root privileges are available

**Job**:
A queued or running file operation with inspectable progress and a recorded outcome, including completed items and failures.
_Avoid_: Transaction when completion cannot be rolled back as a whole

**Permanent deletion consent**:
Explicit confirmation to permanently delete exactly the identified objects, including any explicitly enumerated descendants. It does not include objects appearing later.
_Avoid_: Blanket recursive permission, trash operation

**View settings**:
The selected listing fields and the rules used to format sizes and timestamps and to group and sort entries.
_Avoid_: Theme when referring to listing behavior

**View preset**:
A named, saved collection of view settings that can be applied to a tab.
_Avoid_: Theme when referring to saved listing behavior

**Terminal availability**:
Whether a tab's location can provide a real shell in the same accessible filesystem context; unavailable terminals are disabled.
_Avoid_: Backend command mode, substitute interpreter

**Transfer checkpoint**:
A durable record of a job item's validated partial progress and phase, used to determine whether work can safely resume or must restart.
_Avoid_: Completed transfer when only partial bytes are recorded
