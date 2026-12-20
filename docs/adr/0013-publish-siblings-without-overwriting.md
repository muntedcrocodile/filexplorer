# 13. Publish staged siblings without overwriting unapproved entries

Date: 2026-12-20

## Context

Checking a destination and then renaming over it can destroy an entry created
between those operations. Deleting the old entry before publishing its replacement
can lose both versions. WebDAV has a related risk because a collection DELETE
also removes children that arrive after the last listing.

## Decision

Callers close and verify a staged sibling, then check the destination parent's
`publishNoReplace` and `recoverableReplace` capabilities. The first operation
consumes the stage without overwriting an existing destination. For an approved
replacement, record the staging, destination and unique backup names before
calling `replaceRecoverably`. The backend rechecks the approved entry, moves it
to the backup, verifies the moved entry, publishes the stage, verifies the result
and removes the backup. Each move refuses an occupied target, including rollback.
A failed or ambiguous operation requires reconciliation of all three names.

- Backends must explicitly implement publication and replacement. The defaults
  refuse both. Local storage probes a move of a disposable sibling and caches
  support per device (`st_dev`). Each move tries `renameat2(RENAME_NOREPLACE)`.
  On EINVAL or ENOSYS, a regular file at a job-owned staging or backup name
  can use link, identity checks and file-only unlink. This can leave two names.
  If link reports EPERM, ENOSYS, EXDEV or EOPNOTSUPP, or the source is public
  or a symlink, reserve the file destination with O_CREAT, O_EXCL and O_NOFOLLOW.
  Record device and inode on the open descriptor, close it, then check the empty
  reservation by path immediately before renaming over it. For directories,
  reserve with mkdir. Rename refuses to replace a populated directory.
  On failure remove only a matching empty reservation, using rmdir semantics
  for directories and unlink for files.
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
  Mutations reject redirects and immediate 503 retries and inspect each
  result in a bounded 207 response. Compare encoded paths, normalising only
  unreserved escapes and allowing an optional final slash for collections.
  PROPFIND can follow one same-origin 301 or 308 adding a trailing slash.
  To delete an empty collection, require a complete Depth 1 listing showing
  only that collection. MOVE it with Overwrite F to a sibling named
  `.<original>.filexplorer-delete-<random>`. Repeat the complete emptiness
  check at that name. DELETE only that sibling, conditioned on the
  returned ETag when available. On failure try to MOVE it back with Overwrite F.
  Report the hidden name if restoration fails or the first move is ambiguous.

## Consequences

These operations do not establish durability. A crash can leave a backup or a
staged entry. A metadata recheck on a remote path cannot exclude every change
between requests. Use unique random names owned by the job for staging and backup.
The link fallback's unlink and backup cleanup by path can race another writer
after the final check. On filesystems requiring destination reservation, a
writer can also replace a file placeholder between the last identity check
and rename. These races cross no privilege boundary because a writer with
that directory access could already delete entries directly.

SAF refuses to delete a directory after an incomplete or nonempty final
listing. A provider may recursively delete a child added between that listing
and `deleteDocument`. Generic SAF has no empty-only delete. We retain folder
deletion with this concurrent-writer limitation.

A third party can write same-length data to a WebDAV destination between MOVE
and verification. The move can change its validators, so this write can go
undetected. The later writer supersedes both versions just as it would after
the replacement completes. Backup cleanup follows the same rule in either case.

ADR 0012 removed ADR 0009's separate observed-path mode. SFTP checks the path
before opening and checks the resulting handle before payload I/O or truncation.
A raced FIFO can block OPEN before the handle check. The user can cancel the job,
though local cancellation does not guarantee server-side termination.

WebDAV empty-folder deletion assumes a conforming server that reports all
members in PROPFIND. Servers that silently omit members are unsupported for
this guarantee. The filesystem layer keeps no crash journal mapping a hidden
collection to its public name. The hidden name includes the original name to
aid recovery. A writer using the original WebDAV path after the MOVE cannot add a child to the
moved collection through that path. A writer already holding the private name
can still race the final check when the server lacks a membership-sensitive ETag.
A hidden name is not an access control mechanism.

## Transfer and deletion recovery

A copy-based move reads back the published file and checks the source against
the saved plan before removal. On local destinations, including moves across
volumes, the worker also syncs the file and its containing directory. Sync
failure keeps the source. On SAF and remote destinations the provider or
server acknowledgement is the available evidence. It does not guarantee that
the other device has flushed its storage. WebDAV file deletion carries the
verified source ETag through to the conditional request. A later observation
cannot authorize removal of a newer version.

Each transfer records a fresh stage name before creation or conditional PUT,
and the backup name before replacement. Recovery checks all three names.
When the original is confirmed at its backup name and the destination is
empty, an exclusive move restores it. An ambiguous stage is left recorded for
inspection. A legacy result without source observations never authorizes
deletion.

For SAF the worker indexes one complete listing per parent and adds its own
creations. A miss still requires createDocument to return a distinct ID and
the requested name. Conflicts invalidate the index. Publication checks for
cancellation while copying and reading back the new document.

After a copy-based move, a backend must enforce empty-only folder removal
before the worker may delete a source folder. SAF and WebDAV cannot provide
this guarantee. The job reports “Source folder kept” even if a complete
listing appears empty.

For an explicit WebDAV folder delete the job journals the public path and
exact random isolation name before MOVE. Recovery restores that sibling with
Overwrite: F when the public name is free. If restoration is uncertain the
job reports both paths. A matching prefix alone never establishes ownership.
