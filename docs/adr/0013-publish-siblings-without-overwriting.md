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
  Mutations reject redirects and inspect each result in a 207 response.
  To delete an empty collection, first MOVE it to a unique hidden sibling with
  Overwrite F. Require a complete Depth 1 listing of that sibling containing
  only the collection itself. DELETE only that sibling, conditioned on the
  returned ETag when available. On failure try to MOVE it back with Overwrite F.
  Report the hidden name if restoration fails or the first move is ambiguous.

## Consequences

These operations do not establish durability. A crash can leave a backup or a
staged entry. A metadata recheck on a remote path cannot exclude every change
between requests. SFTP can block on a raced special file before the handle check.
A writer using the original WebDAV path after the MOVE cannot add a child to the
moved collection through that path. A writer already holding the private name
can still race the final check when the server lacks a membership-sensitive ETag.
A hidden name is not an access control mechanism.
