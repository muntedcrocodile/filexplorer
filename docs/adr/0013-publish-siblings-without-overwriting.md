# 13. Publish staged siblings without overwriting unapproved entries

Status: accepted.

Date: 2026-12-20

## Context

Checking a destination and then renaming over it can destroy an entry created
between those operations. Deleting the old entry before publishing its replacement
can lose both versions. WebDAV has a related risk because a collection DELETE
also removes children that arrive after the last listing.

## Application integration

Transfer jobs publish a staged file with `publishNoReplace` or
`replaceRecoverably`. They journal the final name before calling either
operation. For a visible copy they record the new identity before the first
write. Remote creation receipts come from the session that performed the
move. After a copy-based move the worker removes a source directory only
when the backend advertises `emptyOnlyDelete` and a complete listing is empty.

## Decision

Callers close and verify a staged sibling, then check the destination parent's
`publishNoReplace` and `recoverableReplace` capabilities. The first operation
consumes the stage without overwriting an existing destination. For an approved
replacement, record the staging, destination and unique backup names before
calling `replaceRecoverably`. The backend rechecks the approved entry, moves it
to the backup, verifies the moved entry, publishes the stage, verifies the result
and removes the backup. Publication and rollback refuse occupied public names.
A failed or ambiguous operation requires reconciliation of all three names.

Pass the verified stage as `expectedStage` to reject drift before moving either
file. The caller can verify the moved backup with `verifyOriginal` and the new
file with `verifyPublished`. Both receive readers bound to the session doing the
replacement. The caller records the verified new identity in `onCommitted`.
Recheck that version after the callback and before deleting the backup. A
failed original check triggers rollback. A failed destination check or commit
callback leaves the backup for recovery. For remote publication, confirm and
deliver the creation receipt on the same session that performed the move.
If that session cannot confirm the result, reconcile both names.

- Backends must explicitly implement publication and replacement. The defaults
  refuse both. Local storage probes publication of a disposable sibling and
  caches the mode per device (`st_dev`). First try `renameat2(RENAME_NOREPLACE)`.
  On EINVAL or ENOSYS a job-owned regular file can use link, identity checks and
  file-only unlink. This can leave two names. Directory stages are unsupported.
  Callers create directories in place with mkdir.
- On FUSE and other filesystems where link returns EPERM, ENOSYS, EXDEV or
  EOPNOTSUPP, publication and rollback open the final file with O_CREAT,
  O_EXCL, O_NOFOLLOW and O_WRONLY. Copy the staged bytes, fsync, verify the
  identity and SHA-256 digest, then unlink the job-owned source. Before any
  read, compare the open regular file's device, inode and size with the
  expected entry. This applies to the source, read-back and verification
  callbacks. During copy rollback restore the backup's modification time
  and, where supported, mode on the newly created file. Keep the backup
  if applying or verifying that metadata fails. Replacement
  can use ordinary rename only to move the approved original to an unused,
  random private backup. Verify the moved identity before installing the stage.
  The new public file has its own identity. It can be visible and partial
  during copying, and can remain partial after interruption. `publishByCopy`
  advertises this mode. Journal the final name before calling. The
  `publishNoReplace` overload with `onCreated` reports the exclusive copy's
  identity before the first write. Reconcile a partial destination with the
  stage and any backup before retrying.
- The FUSE reservation fallback belongs to ordinary rename and native move.
  Reserve a file with O_CREAT, O_EXCL and O_NOFOLLOW,
  or a directory with mkdir. Record device and inode and recheck the empty
  reservation before rename. Remove only a matching empty reservation on
  failure. Report the ambiguous destination when cleanup cannot be confirmed.
  That rename can hang and still take effect long after the job was cancelled.
  Until it has returned, no other job and no new file or folder may replace the
  reservation or take its name. Saving the opened file in the editor checks it
  before it writes a stage and its save record. "Save as" checks it before it
  writes a stage, and works without a save record. A rename through Android's
  document provider checks it before it asks the provider. The list of these
  names is kept in memory only, because the rename ends with the process.
- SAF creates a distinct document and checks its name, identity and contents
  before consuming the stage. The document can be visible during copying.
  On verification failure keep both names for reconciliation. Even matching
  metadata after a content mismatch cannot prove ownership, and SAF offers
  neither conditional deletion nor a safe generic replacement primitive.
- SMB uses rename without replacement, requires full writes and successful
  flush and close, and checks and deletes on the same non-following handle.
- SFTP publishes and rolls back with `hardlink@openssh.com` where links work,
  then removes the old name. The link fails if the name is taken. Elsewhere it
  uses the request that the server was seen to refuse. See
  [SFTP servers and occupied names](#sftp-servers-and-occupied-names). Only an
  explicitly replacing save uses the POSIX rename extension.
- WebDAV file publication uses MOVE with Overwrite F and a strong source ETag.
  File deletion and the isolated folder DELETE also require a strong ETag.
  Apache serves a weak `W/` ETag for a resource modified less than one second
  before the request. When the observed ETag is weak and the modification time
  is within about two seconds of the server's `Date` (or of the local clock,
  with a skew tolerance, when there is no `Date`), wait and look again, within
  a few attempts and a few seconds, cancellably. The re-stat becomes the
  observation the operation binds to. It is the same version only when type,
  size, modification time and the validator value are unchanged apart from
  the `W/` prefix; anything else is a change and the operation stops. A strong
  ETag is still required afterwards, so weak-only servers remain unsupported.
  A caller's weak validator matches the strong form only with the same known
  size and modification time. Folders have no size, so for a folder the same
  modification time is enough. Before a collection DELETE the two listings and not
  the tag show that the folder is empty. The publisher's own version checks (expected
  original and staged file) and the editor's save checks use the same rule.
  Remaining limit: server modification times are coarse (one second, or two
  on FAT), so a same-size rewrite made between the first weak look and the
  re-stat, within that granularity, can be accepted as the same version. A
  `W/` validator is exactly Apache's signal that it cannot rule this out.
  Use `writeWithReceipt` only on a fresh staging name with If-None-Match star.
  A server may truncate when PUT starts, so cancellation alone cannot protect
  an existing destination. Verify and publish the stage separately.
  Apache answers a PUT without an ETag. An archive job then binds the stage to
  its first look after the upload, and reads the bytes back after publication.
  An ETag that the answer does carry must match that look.
  Require HTTP 201 for exclusive MOVE and create-only PUT. A 200 or 204 is
  ambiguous and requires reconciliation. Require reported sizes before
  replacement. A successful MOVE acknowledges
  the namespace change and may assign a new ETag and modification time. Check
  type, size and available identity across the move, then use the new validator.
  Restore a confirmed backup directly with an exclusive MOVE even if the
  server refuses to return metadata for its temporary name.
  Mutations reject redirects and immediate 503 retries. Allow at most one
  authentication follow-up for an unauthenticated request or a stale Digest
  nonce. Inspect each result in a 207 response. Stream multistatus responses
  through SAX with a 4 MiB input limit, at most 48 nested elements, 10,000
  responses, 10,000 hrefs and 16,384 UTF-16 code units per text field. Reject
  DTDs and entity declarations before SAX sees them. Conflicting property
  values or child elements inside scalar fields invalidate that response.
  Browsing and search may show partial listings. Archive creation may use
  the returned entries and reports the incomplete directory as a failure.
  Transfer planning, deletion and emptiness checks require complete listings.
  A partial mutation result never confirms success.
  Compare encoded paths, normalising only
  unreserved escapes and allowing an optional final slash for collections.
  PROPFIND can follow one same-origin 301 or 308 adding a trailing slash.
  To delete an empty collection, require a complete Depth 1 listing showing
  only that collection. MOVE it with Overwrite F to a sibling named
  `.<truncated-original>.<short-hash>.filexplorer-delete-<UUID>` within
  255 encoded bytes. Repeat the complete emptiness
  check at that name. DELETE only that sibling, conditioned on the
  returned ETag when it is strong. A weak ETag cannot condition the DELETE,
  so the backend restores the folder and reports that it cannot confirm it.
  An explicit collection delete can proceed without any ETag after both
  checks and an exclusive isolation MOVE.
  File deletion still requires a strong ETag. On failure try to MOVE the
  collection back with Overwrite F.
  Report the hidden name if restoration fails or the first move is ambiguous.

## Consequences

Publication does not make a name durable. [Transfer and deletion
recovery](#transfer-and-deletion-recovery) says what is flushed. A crash can
leave a backup or a staged entry. A crash after moving a WebDAV collection can leave it under its
hidden sibling name before the client can attempt recovery or report that name.
A metadata recheck on a remote path cannot exclude every change
between requests. Use unique random names owned by the job for staging and backup.
The link fallback's unlink and backup cleanup by path can race another writer
after the final check. An ordinary FUSE rename or move overwrites a writer
that fills or replaces the placeholder between the final identity check and
rename. A crash in this window can leave an empty placeholder. An empty
directory substituted before the first lstat can also be replaced without
losing contents. The kernel refuses to replace a nonempty directory. FUSE
lacks a conditional rename and refusing this fallback would disable ordinary
rename and move on shared storage. These races cross no privilege boundary
because a writer with that directory access could already delete entries.

Local, SFTP and SMB enforce empty-directory deletion at the backend and
advertise `emptyOnlyDelete`. SAF and WebDAV leave it false. Both refuse an
incomplete or nonempty final listing, but recursive deletion removes members
that the backend hides from listings, including non-WebDAV members omitted
from PROPFIND. SAF may also delete a child created between the final listing
and `deleteDocument`. Generic SAF has no empty-only delete. Keep user-initiated
folder deletion available. Copy-move jobs must retain and report source folders
when `emptyOnlyDelete` is false.

A third party can write same-length data to a WebDAV destination between MOVE
and verification. The move can change its validators, so this write can go
undetected. The later writer supersedes both versions just as it would after
the replacement completes. Backup cleanup follows the same rule in either case.

Two SFTP profiles with the same trusted host-key fingerprint, username
and normalised path identify an alias even when their host or port differs.
WebDAV compares the normalised URL including the profile's base folder,
so two different roots can still identify one resource.
SMB and WebDAV profiles can reach the same server through different DNS
names or IP addresses. The alias check cannot reliably detect those cases.
Neither can it see a symlinked parent, a second route to one folder, or the
same storage behind two protocols.

So replacement does not rely on the alias check alone. While the original has
only its backup name and before the stage is installed, the transfer worker
looks at the source again. If the source is missing or no longer matches the
plan, it may have been the same file, or another program may have changed it.
The publisher puts the original back and the item fails. Any other lookup
failure also rolls back.

This check does depend on a current answer. A server that exposes one folder
through two mounts, or a document provider that answers from its own database,
can report the source unchanged after it was renamed under its other name.
Therefore, after a Replace, a move removes the source only if the source is on
local storage. Local removal requires the planned device and inode, which the
new copy does not have. For a source on a server or behind a document provider
the worker publishes the copy, keeps the source and its source folders, and
says so in the result. Recovery follows the same rule, whatever an earlier
version recorded in the receipt.

The file being replaced can also be another source of the same job, when the
destination lies inside the source. The item fails before anything moves if an
address, a document ID or a device and inode show that an unfinished source is
the original, whatever its name, size and time are now. It also fails if an
unfinished source outside local storage has the original's name, type, size and
modification time, because its server's answers may be old. Names are compared
in one Unicode form and without regard to case.

Neither refusal applies if the original already has the contents of the new
copy, because then nothing can be lost. Duplicate files in one job therefore
don't block each other. The worker reads the original for this only when it
would otherwise refuse, and refuses if it can't read it.

Any other unfinished source with that name is looked up while the original is
away, unless a device and inode prove it separate. It must be exactly as it was
just before, because a renamed document can keep its ID. Otherwise the original
goes back. Both files are kept, and the message names the other one.

Two rules limit these lookups when many files share a name. The worker skips a
source whose folder can't be the destination folder, because the names of the
folders or of their parents differ, up to and including the selected folder, or
because the two local folders have different identities now. The top of a
connection or document tree is not compared, since its name need not be the
folder's own. Once a lookup shows that two folders are separate, it isn't
repeated for them.

These cases remain open:

- A server or provider gives an old answer, and also reports another size or
  time for the same file. The old answer then counts for the whole folder.
- An old answer has the same size and time, and the old contents are the same
  as the new copy. The contents check then passes, although the file is newer.
- A second route reports a different name for the same file.
- A source on a server or behind a document provider is renamed after planning
  to the name of the file being replaced. Only a document ID can still show it.
- The selected folder, or a folder below it, is really the destination folder
  or one of its parents, but has another name there. Examples are a link that
  the server follows, a bind mount and a provider that shows its own folder
  names. The file is missed if it was also edited after planning, or if its
  size or time differs between routes.

A move without Replace publishes to a name that was free when the worker
looked. If the backend also guaranteed that the name was still free, the move
removes its source, whatever backend holds it. An SFTP server guarantees that
only when it publishes by link. Otherwise the copy may have replaced a file
that nobody saw, and that file could be the source under another address. So
the move removes the source only if it is on local storage. For any other source
the worker keeps it and its source folders, and says why. After a restart the
guarantee is no longer known, so an interrupted publication keeps such a
source too. Just before removal the worker checks the source against the plan and compares
its SHA-256 with the copy. Storage can report times in steps of up to two
seconds, so an edit after that comparison could go unseen if the file was also
changed just before the job. The comparison therefore waits until 3 seconds after
the job started. If the ctime is not the planned one, the job can have accepted it only
just now, so it waits until 3 seconds after this check instead. A file on this device
needs either wait only if its modification time or ctime is within the 3 seconds before
the comparison. The clock of a server can differ, so there every move waits, once for the
whole job. In a move to another volume, each further hard link to one file can wait up to
3 seconds, because removing the link before it gave it another ctime. The same wait comes before the contents check that lets a
job replace one of its own sources. One limit is accepted here: if a server or provider
returns an old version of the source, the worker can delete a newer one that it
never saw.

A folder merged into itself is never moved aside, so it gets no such check. Folder removal is empty-only,
so contents protect it. An empty source folder is removed only if an identity
proves the two folders differ or the destination has entries. When both are
empty the source folder is kept and reported, along with its source parents.

A local pathname race remains. Before descending, listing,
publishing or removing an item, the job checks the relevant directory
ancestors and the current item against its saved observations. Those checks
do not pin every ancestor by descriptor. A writer can substitute a symlink
between the last check and the subsequent pathname operation, redirecting
that operation. Shared storage is not a privilege boundary.

SAF and SFTP delete by path or document ID. A concurrent writer can replace
an entry between the final observation and deletion. For explicit deletes
through ExternalStorageProvider, the confirmation records the local device
and inode when accessible. On resume the job requires a fresh confirmation
if that evidence is unavailable. Other SAF providers supply opaque IDs.
SFTP can also miss
a replacement made during suspension if its metadata matches. On SMB, the
job checks the file index, type, size, full-resolution last-write and
change timestamps, and link count on the
opened deletion handle before setting delete disposition. A missing file
index or a changed version keeps the source. Failed SMB stage cleanup uses
the same handle check. A share connection failure cannot establish absence.

ADR 0012 removed ADR 0009's separate observed-path mode. SFTP checks the path
before opening and checks the resulting handle before payload I/O or truncation.
A raced FIFO can block OPEN before the handle check. The user can cancel the job,
though local cancellation does not guarantee server-side termination.

The filesystem layer keeps no crash journal for WebDAV isolation. The caller
can persist the exact result of `webDavIsolationName` before delete and supply
it to the backend. The deterministic `webDavDeletePrefix` aids recognition.
Only the exact journalled sibling identifies a recovery candidate. A writer
using the original WebDAV path after the MOVE cannot add a child to the
moved collection through that path. A writer already holding the private name
can still race the final check when the server lacks a membership-sensitive ETag.
A hidden name is not an access control mechanism.

Archive jobs recheck every remote destination directory component before each
mutation and on recovery, reject links and skip link materialisation. SFTP, SMB
and WebDAV expose no stable directory handle here. Another client with write
access to the tree could swap a verified directory for a link between a check
and a write. These checks do not establish a privilege boundary.
Recovery treats a journalled, unique random staging name as job-owned when the
backend has no stable ID. A writer who substitutes another file at that private
name can race cleanup too.
If the look right after the publishing MOVE or rename was cut off, recovery accepts the file at the
final name only when the staging name is gone and a full read gives the recorded SHA-256.
SFTP and SMB close the exclusive creation handle, then reopen the empty stage
without creation or truncation and compare the recorded metadata with the open
handle before writing. Those validators cannot distinguish a substitution with
identical metadata, especially with second-resolution SFTP timestamps.

## SFTP servers and occupied names

draft-ietf-secsh-filexfer-02 §6.5 says RENAME fails when the new name exists.
Servers do not all follow it. Requests sent by hand on 25 December 2026, without
the app's own checks, gave these results for a name that a file already had:

| Server | RENAME | OPEN with CREAT and EXCL | `hardlink@openssh.com` |
| --- | --- | --- | --- |
| OpenSSH 9.2p1 | refused | refused | refused |
| OpenSSH 9.2p1 where `link()` fails | refused | refused | fails for every name |
| SFTPGo 2.6.6 | replaces the file | refused | not offered |
| rclone 1.71.2 `serve sftp` | replaces the file | replaces the file | offered, but unsupported |

Two more results matter. Without links, OpenSSH checks the name with `stat()`
before it renames, so its RENAME replaced a dangling symlink. rclone answers from
a directory cache: LSTAT reported a file made on the server as missing, and both
RENAME and an exclusive OPEN then destroyed that file. So neither LSTAT nor an
advertised extension shows that a name can be claimed.

The first time a connection needs a new name in a folder, the app tries the
requests on its own empty files, which get random `.fx-probe-` names in that
folder. The result depends only on what the server did, never on its name or
version:

- A request counts as refused only if the server answered with a failure for a
  taken name and then accepted a free one. The status does not decide this.
  FAILURE can also mean a full disk, and PERMISSION_DENIED can come from an
  account that may not overwrite.
- If the free name fails too, or the connection is lost, that error is reported
  as itself. It decides nothing and the next operation tries again.
- Where hard links are offered, they are tried in the same way. A link that
  replaces the file, or that doesn't work at all, is not used.
- The files are removed whatever the result. Cancel closes an SFTP connection
  only once such a check has ended, or after 3 seconds. The same applies to the
  placeholder below. Without this, cancelling could leave a file behind. While a
  file is being published, Cancel leaves the connection open
  ([ADR 0025](0025-let-a-cancelled-worker-roll-back.md)).
- If a file may remain, because the server refused its removal or the connection
  was lost, the user is told its name. If the check failed, its error names the
  file, and the pool passes that error on even after Cancel.
- If the check gave an answer, a remaining file never stops the operation. An
  account that may create and rename but not delete can still create, rename,
  copy or save a file under a new name, and restore an original. A note names the
  test files: in the item's result for a transfer, as a separate result for an
  archive job, and on screen otherwise. Publication then uses RENAME, because a
  link needs its old name removed.
- Replacing a file still fails on such an account, both when saving over it and
  when copying with Replace. The new file is installed, but the backup of the
  original can't be removed, so the operation reports an error that names the
  backup. Each attempt can leave another backup.
- Limit: a transfer keeps that note in memory until the item has a result. If the
  job stops during the upload, because of Cancel, an interruption or a crash,
  nothing names the test files. They are empty.
- Limit: the first save in a folder runs two checks, one before it creates the
  stage and one before publication. On screen the second note replaces the first,
  so the first check's test files are named only briefly.
- The answers hold for one folder, because one account can join different
  storage. They last as long as the connection. A transfer or archive job keeps
  them for the whole job instead, because it can need a new connection for every
  file. The first file in each folder then costs about 20 round trips.
- Transfers and archive jobs run the checks before they name a stage, and
  publication makes sure of them again before it moves an original.

The results decide how the app names files:

- Publication links a regular file to its final name, checks the result and
  removes the stage name. Status codes do not say why a link failed. If LSTAT
  shows the name, it is taken. Otherwise publication continues as an ordinary
  rename.
- Symbolic links are always published by an ordinary rename, because POSIX lets
  `link()` follow them. So a move between servers keeps the original link.
- An ordinary rename uses RENAME alone if the server refused it for an occupied
  name. If only the exclusive OPEN was refused, an empty placeholder claims the
  name and RENAME replaces that. A failed rename removes the placeholder only if
  it is still empty and unchanged.
- If the server did not refuse the exclusive OPEN, the app does not create or
  publish files there, and fails before it uploads anything. If it refused
  neither request, the app does not rename files there either. The error says
  that no file was changed. If the app's own stage or backup already exists, for
  example in a resumed job, the error names that file instead. Folders can still
  be created and renamed, because every server tried refuses to replace a file or
  a folder with contents by a folder.
- Moving an original to its backup name uses RENAME everywhere. The name is
  random, so nothing else has it, and one request also moves a version saved a
  moment earlier.

Two gaps remain without links. A program can replace the placeholder between the
check and the RENAME. OpenSSH can miss a name taken between its own check and its
rename. Both are why such a publication does not count as guaranteed.

A connection lost between the link and the removal leaves one file with two
names. SFTP reports no inode to show that. Recovery compares the published file
with the recorded stage by time, mode and size, and with its SHA-256. If all
match, it removes the stage name and finishes the item. That loses nothing even
if they were two files. If anything differs, it keeps and reports both names.
After an interrupted Replace it reports every name, as before.

## Transfer and deletion recovery

A copy-based move reads back the published file and checks the source against
the saved plan before removal. On local destinations, including moves across
volumes, the worker also syncs the file and its containing directory. It
syncs the parent of each newly created directory in order from the existing
destination down, before processing children. Recovery repeats that check.
A sync failure keeps the affected sources. An archive job that replaces a
local file syncs the stage before publication, and a failure keeps the
original. WebDAV file deletion carries the verified source ETag through to
the conditional request. A later observation cannot authorize removal of a
newer version.

A read-back can come from a cache, so it does not show that the bytes are on
disk. SMB and SFTP therefore flush each written file before its stream closes,
so before the stage is published. SAF publishes by copying the stage, and
flushes that copy. Both happen before the source, backup or SAF stage is
deleted.

- SMB sends FLUSH on the open handle.
- SFTP sends `fsync@openssh.com` on the open handle when the server offers it.
  It waits up to ten minutes for the reply. OP_UNSUPPORTED, BAD_MESSAGE and
  PERMISSION_DENIED mean the server cannot flush, although it offered to. The
  session then stops asking. Any other refusal is an error.
- SAF calls fsync on the provider's descriptor for the published copy. The
  stage is not flushed, because it is deleted only after that. EBADF, EINVAL,
  ENOSYS and EOPNOTSUPP mean the provider cannot flush, for example because it
  returned a pipe. Any other error is a failure.

A failed flush fails the item and keeps both copies. WebDAV has no flush
request. There, and on SFTP servers and SAF providers that cannot flush, the
acknowledgement is the only evidence. The job still proceeds, and
`Capabilities.unflushedWrites` marks the destination.

A flush covers a file's contents, not its name. SFTP defines no folder flush
and SAF gives no descriptor for a folder, so a power loss can still undo a
recent creation or rename. Symbolic links cannot be flushed either. A
successful reply says only that the server or provider accepted the flush. It
may not have passed it on, and a drive can hold data in its own cache.

The backends cannot tell a move from a copy, so plain copies are flushed too.
This costs one disk commit per file, plus one round trip on SFTP. After a
power loss a SAF stage can be incomplete. The resumed job then fails that item
and keeps the source. A stage written by a version without these flushes is
not flushed when its job resumes.

Removing or renaming one hard link changes the ctime of the others. When the
same job removes a link, it looks at another one at once. If only ctime and the
link count differ, it saves the new ctime with the removal and expects that one
from then on. If the look or the save doesn't happen, the other links are kept.
An edit that restores the file time in the instant before that look is missed.

Two values of a local file can change although nobody touched it:

- The device number of a volume. Shared storage on Android is a FUSE file system,
  which can get another number each time it is mounted, so also after a restart.
- The ctime of a file. After a start Android scans the storage and gives files that are
  new since the last start another ctime, up to about a minute later, and so also while a
  resumed job runs. This includes stages and backups. The kernel can also show an earlier
  ctime than the one saved below it, until it drops the file from memory. No call
  shows the saved one sooner.

What must never happen in a copy or move, also then:

- A source is removed although it and its copy were not both read again in this run and
  found equal, or although its ctime changed after that.
- A file is replaced or removed because its name, size and modification time match.
- A stage or backup is taken for the job's own without its random name and its inode, or
  a stage is published without the SHA-256 that was saved for it.
- Two addresses of one file count as two files because one device number is old.
- A job pauses again and again without a reason and a way out.

Before a resumed job compares anything, it gives every saved local entry the number that
its volume has now, and saves that. A volume is known by its path, such as
`/storage/emulated/0` or `/storage/<ID>`, which receipts of older versions contain too.
Folders under `/sdcard`, `/mnt/sdcard` and `/storage/self/primary` are in the shared storage of the
current Android user. They count as the same volume, so that one file still has one number under
all its addresses. These three paths themselves are links and stay outside this rule.
This alone permits nothing: the inode and everything else must still match. So the
job goes on neither with another card nor in another folder at the same path. If the
destination folder is missing or has another inode, the job pauses, says which folder it is,
and asks to connect the storage or to cancel the job and start it again. Numbers of
other places, such as the app's own folder, are not changed.

A job that waited in the queue, or was cut off before it saved a plan, has only the items and
the folder that the user chose. Before the first comparison they get the numbers of now too,
in each run. The same folder rule applies to them.

If only the ctime of a local file differs, that says nothing about its contents, so the job
reads it. Type, inode, size, modification time, mode, link count, owner and group must be equal.

- The job has not read the source yet, also if it has no plan yet: there is nothing to compare it with. The source is
  copied as it is now. If a program edited it since the plan, kept its size and
  restored its modification time, the copy holds the edited contents. Nothing is lost.
- The job has read it before, or it is a stage or the published copy: the job reads it
  again, compares it with the saved SHA-256 and from then on expects the ctime from before that
  reading. If the ctime changes again, it reads once more, at most three times. Then it keeps
  both files and says why. This also covers a scan between the last check and the removal.
- The job never read a file that it is to replace. With another ctime the user's choice of
  Replace no longer counts for it. Both files stay, and the item must be started again.

A deletion job has no saved contents either, so it still refuses such files. Archive jobs
and the editor's drafts still treat another number or ctime as a change. The editor puts a
backup back by its SHA-256 and inode, whatever its volume's number is.

Each transfer records a fresh stage name before creation or conditional PUT,
and the backup name before replacement. Recovery checks all three names.
A remote write without a confirmed outcome can still become visible after
a missing lookup. Keep and report its recorded stage name without retrying.

A pause leaves the open streams idle, and a server may close them. If a copy
fails with a connection or I/O error after its job was paused for a second or
more, the item starts again once, under a new stage name. This requires that
nothing was published and that the worker removed its own stage or found none.
A copy or move to a server is never repeated and keeps the rule above. An
archive job may write to a server again, but only after it found and deleted
the broken stage. A read-back or source check that dies the same way is read
again once. A failure without a pause, or a second failure, is the item's
result.
Creating an archive checks a source for changes only after a pause of a second
or more while it was being read, and before a second attempt.

Each WebDAV backup name embeds a fresh random UUID recorded for that job
and item before MOVE. The exact journalled name provides ownership evidence
across a MOVE that changes the ETag. Recovery checks the original's type
and size and binds the exclusive restore to the checked backup validator.
The publisher and recovery worker persist rollback intent before restoring.
What happens when a rollback fails is described in
[Putting the original back after a lost connection](#putting-the-original-back-after-a-lost-connection).
If confirmation fails the job reports both names. A writer that knows and
reuses the private name can still interfere with recovery.
When the original is confirmed at its backup name and the destination is
empty, an exclusive move restores it. An ambiguous stage is left recorded for
inspection. A legacy result without source observations never authorizes
deletion.

Before mutation the worker checks every indexed terminal outcome against
the durable results, validates live destination folders across all roots,
and checks that delete results agree with the confirmed plan in reverse
order. An inconsistent checkpoint pauses the job as recovery uncertain.
Adding a child changes a folder's size, timestamps and ETag, so after the
first commit only an identity independent of contents can confirm a saved
folder: a device and inode, an SMB file index or a SAF document ID. WebDAV
and SFTP address folders by path alone. If a folder created or merged into
during the job still anchors work, recovery on those backends pauses as
recovery uncertain because a folder replaced at the same path looks the same.
The pause names every such folder by its path below the destination, for
example “Folder <name> can't be confirmed on this server. Resume uses the
folder now at this path.” If there are more than five, the pause gives only
their number. In both cases Resume first lists them all. The queue journals
the folders with the pause. Only the user's Resume confirms them, and only those
that it was shown: a Resume without the same list confirms nothing and the job
pauses again. A folder that was not listed pauses with its own prompt, and
earlier confirmations carry over until the job proceeds. When every such folder is
confirmed the worker re-binds each to its current observation and continues.
Publication still refuses occupied names and source removal still requires
verified publication, so a replaced folder can at worst receive new, uniquely
named entries and no data is lost. The confirmation is consumed by that run.
Any later recovery checks against the re-bound observation and pauses again.
The destination root is the path the user chose and is checked by path.
For SAF it verifies planned child membership against a complete parent
listing. After an interrupted child deletion, absence requires a complete
listing of the surviving parent and a check of its ancestor chain.
If the saved document ID still resolves, the child may have moved to
another folder in the grant, so the outcome stays uncertain.
A tree grant alone cannot confirm membership in a specific folder.
A resumed directory move processes the saved plan item by item so it
cannot move a newly added subtree by renaming a live directory.

For SAF the worker indexes one complete listing per parent and adds its own
creations. A miss still requires createDocument to return a distinct ID and
the requested name. Conflicts invalidate the index. Publication checks for
cancellation while copying and reading back the new document.

Storage that was removed and a provider that stopped also answer “not found”.
For a selected item, whose folder is not part of the plan, absence therefore
counts only while that folder, or the root of its document tree, still
resolves. Otherwise the job pauses and says so, and Resume looks again.

After a copy-based move, a backend must enforce empty-only folder removal
before the worker may delete a source folder. SAF and WebDAV cannot provide
this guarantee. The job reports “Source folder kept” even if a complete
listing appears empty.

For an explicit WebDAV folder delete the job journals the public path and
exact random isolation name before MOVE. The last public PROPFIND must
still match the checked modification time and ETag, including a weak ETag
or its strong form.
Only a strong ETag can condition MOVE. Without one a concurrent writer
can still replace the empty folder after that check and before isolation.
If both paths appear absent on recovery, the MOVE may still be in flight.
The worker reports both paths as uncertain. Recovery restores that sibling with
Overwrite: F when the public name is free. If restoration is uncertain the
job reports both paths. A matching prefix alone never establishes ownership.

## Putting the original back after a lost connection

If the connection to a server is lost during a Replace, there may be no file with the
normal name. The transfer worker then looks at the backup name first, then at the normal
name and the stage. If only the backup name is left, it puts the original back. It does the
same at Resume and after a restart. Archive jobs and the editor don't do this.

These things may never happen:

- A file with the normal name is never overwritten, moved or deleted, whoever made it and
  even if it is empty. The app then leaves all files and names them.
- The app never puts an original back on a server that can replace files when it renames
  one, such as SFTPGo. The new file's own RENAME may still be on its way there and could
  replace the original. Hard links on such a server change nothing. The app tries the
  server's behaviour on its own empty files. If that gives no answer, it does the same as on
  such a server. The rollback on the connection that is still open is not affected.
- No request is repeated blindly. Each try begins with a new look at the names. If the
  backup is gone and a file has the normal name, the result says that the original should be
  back, and not that it is.
- A late request does no harm. The server refuses a late install because the name is taken.
  A late first restore finds no backup.
- A backup that is not the original any more is not put back. It needs the recorded random
  name, type and size. SFTP also compares the time and mode, and SMB the file index and the
  exact write time. WebDAV gives a moved file new validators, so a change of the same size
  is not seen there. Such a file is only moved, so its contents stay.
- This recovery deletes neither the stage nor the backup and does not send the new file again.
- While it is open whether the original is back, no result is recorded. "restoring" is saved
  before the request. So a second loss or the end of the app leads back to the first look.

The worker looks at once and then waits 2, 5, 10, 20, 30, 30 and 30 seconds between further
looks. It sends at most three restores in one run. While it waits it holds no connection, no
wake lock and no place among the running jobs. Only the foreground service stays, because
Android may refuse to start it again. After the last look the job pauses, and Resume starts
again. A refused sign-in, a changed connection or destination folder, or a taken name ends
this at once.

Whenever the app gives up, the result names both files, says which one is the old one and
says what to do.

One small gap remains. OpenSSH without hard links looks at the name first and then renames.
Another program that takes the name between these two steps can lose its file. The app can't
see or prevent that.
