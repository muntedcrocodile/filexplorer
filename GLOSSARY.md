# FileXplorer

FileXplorer is a technical file explorer for Android, including GrapheneOS. Its vocabulary describes the filesystem information a user navigates and inspects.

## Language

Terms marked historical belong to the first version of the app and to superseded
[decisions](docs/adr/README.md). Do not use them for current behaviour.

**Directory**:
A filesystem location containing entries for files and other directories.
_Avoid_: Folder when naming filesystem concepts

**Directory identity**:
The identity of a directory itself, independent of its address spelling and changes to its entries.
_Avoid_: Directory revision, path equality

**Directory revision**:
An observed version of a directory's state, which may change when entries are created, removed or renamed.
_Avoid_: Directory identity

**Observed path** (historical):
A location address chosen for an operation using available observations without claiming stable object identity. A different object may occupy that address when the operation acts.
_Avoid_: Directory identity, guaranteed same object

**Observed path resolution** (historical):
An explicitly accepted use of a path whose components may resolve through a replacement symbolic link when opened, despite earlier checks.
_Avoid_: No-follow access, identity-bound access

**Operation-scoped observed parent risk** (historical):
An explicitly accepted possibility of parent substitution during one file operation,
despite checking and retaining the available parent facts before and after its effect.
_Avoid_: Directory identity, reusable parent binding, recursive consent

**Identity-bound operation**:
An operation constrained to the identities of the selected objects and chosen directories, rather than solely their addresses.
_Avoid_: Observed-path operation

**Full path**:
The complete, exact filesystem path identifying a directory or entry, rather than a shortened label or display name.
_Avoid_: Friendly path, breadcrumb label

**Location address**:
The complete identity of a browsable location: a local path, an endpoint-qualified remote path, a labeled document URI, or an archive container and member path.
_Avoid_: Filesystem path when referring to a non-filesystem address

**Tab**:
An independent directory context containing both an explorer view and a terminal, with a shared current location and its own navigation history and selection.
_Avoid_: Directory session, explorer-only tab

**Confirmed location**:
A tab's location established by its latest accepted navigation result or parent-shell report. It describes that observation, without promising that the shell or filesystem cannot change afterward.
_Avoid_: Instantaneous shell state when only an earlier observation is available

**Detailed listing**:
A list of directory entries exposing the information expected from `ls -al`.
_Avoid_: Gallery, grid

**Grid view**:
The per-tab alternative to the detailed listing, showing entries as square tiles in four columns with a caption below. A tab starts in list view.
_Avoid_: Gallery, view preset

**Thumbnail**:
A small preview made from an entry's contents, or supplied by its document provider, shown on grid tiles and list rows. An entry with no preview shows its type icon instead.
_Avoid_: Icon when referring to a content preview

**Connection**:
A saved description of a remote server: its protocol, address, account and trust settings, with passwords or keys saved only if the user chooses. It exists whether or not the app is signed in.
_Avoid_: Session, tab

**Place**:
A fixed starting location that the app itself offers, such as shared storage or the app home.
_Avoid_: Bookmark, tab

**Bookmark**:
A location the user has saved under a name. It exists whether or not a tab is open there.
_Avoid_: Place, tab

**Tabs list**:
The list in the left drawer that holds the places, the bookmarks and every open tab exactly once: under the place or bookmark with the same location, otherwise under Tabs.
_Avoid_: Folder list, locations page

**Document location**:
A provider-backed location identified by a document URI, which may have no corresponding filesystem path.
_Avoid_: Filesystem path when referring to a document URI

**Embedded terminal**:
A live interactive view of a real local or remote shell, where typing reaches the shell or its foreground program directly.
_Avoid_: Command-and-send form, root shell when no root privileges are available

**Raw SSH terminal**:
A persistent remote interactive shell using standard SSH PTY and shell requests, without claiming synchronized explorer navigation.
_Avoid_: Synchronized terminal merely because SSH or SFTP connected

**Helper SSH terminal**:
A remote interactive shell served by an explicitly configured, manually installed helper over authenticated SSH, with a real inner PTY. Sharing an explorer location additionally requires verified authority and namespace mapping.
_Avoid_: Automatic server installation, repeated command execution, mapped terminal based only on a helper report

**Safe shell boundary**:
A point at which the parent shell can apply an automatic directory request without consuming or interrupting unfinished user input. Ordinary foreground input remains available while such a request waits.
_Avoid_: Apparent prompt, reusable idle permission

**Retained shell context**:
A still-owned shell context kept available while navigation, uncertain outcomes or unfinished work require it. Retention does not mean that the shell is idle or terminated.
_Avoid_: Closed session, replacement shell

**Noted items**:
The entries that Copy or Cut has remembered for Paste, with the facts observed at that moment. Nothing has been copied or moved yet.
_Avoid_: Selection, clipboard

**Paste**:
Starting one job that copies or moves the noted items into the folder on screen, after comparing each item with what was noted.
_Avoid_: Copy to, move to

**Job**:
A queued or running file operation with inspectable progress and a recorded outcome, including completed items and failures.
_Avoid_: Transaction when completion cannot be rolled back as a whole

**Draft**:
Unsaved editor text kept in the app's private storage, separate from the file being edited, so that it survives a crash or a closed app.
_Avoid_: Saved copy, backup

**Permanent deletion consent**:
Explicit confirmation to delete an exact selection permanently, including any explicitly enumerated descendants. Identity-bound consent excludes replacement objects.
_Avoid_: Blanket recursive permission, trash operation

**View settings**:
The selected listing fields and the rules used to format sizes and timestamps and to group and sort entries.
_Avoid_: Theme when referring to listing behavior

**Settings**:
The page that holds all of the app's settings in groups. View is its first group.
_Avoid_: View page, locations page

**View preset**:
A named, saved collection of view settings that can be applied to a tab.
_Avoid_: Theme when referring to saved listing behavior

**Terminal availability**:
Whether a tab's location can provide a real shell in the same accessible filesystem context; unavailable terminals are disabled.
_Avoid_: Backend command mode, substitute interpreter

**Transfer checkpoint**:
A durable record of a job item's validated partial progress and phase, used to determine whether work can safely resume or must restart.
_Avoid_: Completed transfer when only partial bytes are recorded
