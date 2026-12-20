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

- Local moves use `renameat2(RENAME_NOREPLACE)`. On kernels rejecting that flag
  with EINVAL or ENOSYS, only regular files can fall back to link and unlink.
  If linking fails, refuse the move. The fallback can leave two names.
- SAF creates a distinct document and checks its name, identity and contents
  before consuming the stage. The document can be visible during copying.
  Generic document providers offer no safe replacement primitive.
- SMB uses rename without replacement. SFTP admits staged publication on servers
  with the POSIX rename extension but uses standard no-overwrite SFTP RENAME for
  each move. Only an explicitly replacing save uses the POSIX extension.
- WebDAV file publication uses MOVE with Overwrite F and a strong source ETag.
  Use `writeWithReceipt` only on a fresh staging name with If-None-Match star.
  A server may truncate when PUT starts, so cancellation alone cannot protect
  an existing destination. Verify and publish the stage separately.
  Require reported sizes before replacement. A successful MOVE acknowledges
  the namespace change and may assign a new ETag and modification time. Check
  type, size and available identity across the move, then use the new validator.
  Restore a confirmed backup directly with an exclusive MOVE even if the
  server refuses to return metadata for its temporary name.
  Mutations reject redirects and inspect each result in a 207 response.
  To delete an empty collection, first MOVE it to a unique hidden sibling with
  Overwrite F. Require a complete Depth 1 listing of that sibling containing
  only the collection itself. DELETE only that sibling, conditioned on the
  returned ETag when available. On failure try to MOVE it back with Overwrite F.
  Report the hidden name if restoration fails or the first move is ambiguous.

## Consequences

These operations do not establish durability. A crash can leave a backup or a
staged entry. A metadata recheck on a remote path cannot exclude every change
between requests. Use unique random names owned by the job for staging and backup.
The link fallback's unlink and backup cleanup by path can race another writer
after the final check. This is not a privilege boundary because a writer with
that directory access could already delete entries directly.

A third party can write same-length data to a WebDAV destination between MOVE
and verification. The move can change its validators, so this write can go
undetected. The later writer supersedes both versions just as it would after
the replacement completes. Backup cleanup follows the same rule in either case.

ADR 0012 removed ADR 0009's separate observed-path mode. SFTP checks the path
before opening and checks the resulting handle before payload I/O or truncation.
A raced FIFO can block OPEN before the handle check. The user can cancel the job,
though local cancellation does not guarantee server-side termination.

A writer using the original WebDAV path after the MOVE cannot add a child to the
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
