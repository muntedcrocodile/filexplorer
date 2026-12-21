# 13. Publish staged siblings without overwriting unapproved entries

Date: 2026-12-20

## Context

Checking a destination and then renaming over it can destroy an entry created
between those operations. Deleting the old entry before publishing its replacement
can lose both versions. WebDAV has a related risk because a collection DELETE
also removes children that arrive after the last listing.

## Application integration

TD-1 provides the filesystem operations described below. At this revision
`Operations.copyFile` still publishes a stage through `destFs.rename`, which
uses `movePublic` on local storage and can enter the FUSE reservation fallback.
`CopyJob` still removes source folders after an empty listing without checking
`emptyOnlyDelete`. The publication and source-folder safeguards take effect
in these application paths only when TD-2 switches the callers.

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
  The legacy copy caller above still reaches it until TD-2.
  Reserve a file with O_CREAT, O_EXCL and O_NOFOLLOW,
  or a directory with mkdir. Record device and inode and recheck the empty
  reservation before rename. Remove only a matching empty reservation on
  failure. Report the ambiguous destination when cleanup cannot be confirmed.
- SAF creates a distinct document and checks its name, identity and contents
  before consuming the stage. The document can be visible during copying.
  On verification failure keep both names for reconciliation. Even matching
  metadata after a content mismatch cannot prove ownership, and SAF offers
  neither conditional deletion nor a safe generic replacement primitive.
- SMB uses rename without replacement, requires full writes and successful
  flush and close, and checks and deletes on the same non-following handle.
  SFTP admits staged publication on servers with the POSIX rename extension.
  Publication and rollback use only standard RENAME and require a server that
  refuses occupied destinations as specified by draft-ietf-secsh-filexfer-02
  §6.5. A generic SSH_FX_FAILURE indicates a collision only if a follow-up
  LSTAT confirms the destination exists. Only an explicitly replacing save
  uses the POSIX extension.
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
  size and modification time. The publisher's own version checks (expected
  original and staged file) and the editor's save checks use the same rule.
  Remaining limit: server modification times are coarse (one second, or two
  on FAT), so a same-size rewrite made between the first weak look and the
  re-stat, within that granularity, can be accepted as the same version. A
  `W/` validator is exactly Apache's signal that it cannot rule this out.
  Use `writeWithReceipt` only on a fresh staging name with If-None-Match star.
  A server may truncate when PUT starts, so cancellation alone cannot protect
  an existing destination. Verify and publish the stage separately.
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
  returned ETag when available. On failure try to MOVE it back with Overwrite F.
  Report the hidden name if restoration fails or the first move is ambiguous.

## Consequences

These operations do not establish durability. A crash can leave a backup or a
staged entry. A crash after moving a WebDAV collection can leave it under its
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
SFTP and SMB close the exclusive creation handle, then reopen the empty stage
without creation or truncation and compare the recorded metadata with the open
handle before writing. Those validators cannot distinguish a substitution with
identical metadata, especially with second-resolution SFTP timestamps.
