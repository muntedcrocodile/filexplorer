# Persist job changes in a framed, append-only journal

FileXplorer retains one private `jobs/<uuid>.json` file per job. A single IO
owner orders journal writes, user commands and worker completion. Rewriting all
prior results and the complete per-item state for every new result made total
write volume grow quadratically.

## Format and migration

The version 3 header is the exact UTF-8 string `["FXJ",3]` followed by LF.
A legacy object reader cannot mistake it for an executable queued job.

Every record, including the initial snapshot, has these fields in order.

1. Eight lowercase hexadecimal digits giving the UTF-8 payload length in bytes.
2. One ASCII space, eight lowercase hexadecimal digits giving the CRC32 of
   the payload bytes, then another ASCII space.
3. A compact JSON object encoded in UTF-8 and an LF terminator.

The checksum detects accidental damage. The length and CRC exclude the prefix
and LF. The first payload is a version 1 snapshot with job ID, kind, title,
specification, creation time, status, progress, state and results. Further
payloads carry the starting byte offset of their frame, current status and
progress, and optionally one `result` and a `changes` array. Absent optional
progress fields clear their previous values. The initial snapshot retains
identity, creation time and specification.

A change is `[path,value]` for assignment or `[path]` for removal. Paths are
nonempty arrays of literal object keys and zero-based array indices. Array
growth appends at the current length and removals proceed from the tail.
In-bounds Java null padding in Android arrays becomes a JSON null value.
Replay applies edits in order. For example, `[[["done",3],"notes.txt"]]`
appends a fourth name to `done`.

Existing unversioned and version 1 objects and version 2 unframed JSON Lines
journals remain readable. The next required write migrates the complete
current record. Loading alone leaves the file unchanged, including queued
deletes that require explicit confirmation after a restart.

## Durability and recovery

A worker's `commit(result)` records state changes and result in the same frame.
`saveState()` records state changes alone and `result(item)` adds only the
result. Each call waits for the owner to write and sync the file. Status and
progress checkpoints use the same log. A failed write stops the worker.
The owner attempts a terminal failure checkpoint and, if that also fails,
tries to retire the stale record. A fully unwritable directory can prevent
both actions.

Recovery reads the fixed prefix and exactly the declared number of payload
bytes, then verifies the LF at the expected position. It checks the checksum,
offset, JSON fields, edits and result before accepting an entry. If any edit
fails, the owner reverses earlier edits in that delta.

A damaged length or separator can hide later commits. After a bad frame,
recovery searches again starting one byte past that frame's start. A later
frame counts only if its length, terminator and CRC are valid and the payload
records its actual starting byte offset. Finding one means interior damage.
The entire file is preserved in quarantine, as it is for a malformed initial
snapshot or unsupported format. Without a later verified frame, recovery
logs and ignores the invalid tail. The next append replaces that tail at
the last verified offset. A read IO error leaves the file in place for retry.

## Bounded work and compaction

Workers can pass changed paths to `saveState` and `commit`. For example,
`commit(item, listOf("outcomes", key))` looks up one outcome without scanning
the plan or other outcomes. Segments are literal keys in objects and decimal
indices in arrays. Include all changed subtrees, including consecutive new
array indices or removed tail indices. A change in an ancestor's type
requires selecting that ancestor. Rejected edits leave the previous state
intact so a wider retry can persist the whole change. Unlisted changes stay
in worker memory until selected. No paths or an empty path compares the
whole state. Both forms use the same edits and recovery code.

For a fixed-size item and edit, ordinary appends are proportional to the new
data plus status fields and the digits in offsets and indices. Existing
results share append-only storage with fixed-length UI views.

After appended frames reach the larger of 1 MiB and the last snapshot's
byte length, the next checkpoint replaces the file with one full snapshot
including that checkpoint. Scaling the threshold with retained data avoids
frequent rewrites of large, growing result histories. Creation, migration
and compaction all sync a unique sibling temporary file, atomically rename
it over the destination, then sync the directory.

Before rename the old log is authoritative. If a compaction fails at this
stage, the owner frees the staging space, appends and syncs the pending delta
in the existing log, and defers another compaction attempt for one more
threshold of log growth. An append failure follows normal checkpoint failure
handling. Creation and migration have no appendable base for this fallback.

After rename the replacement is authoritative. The owner resets the offset
to the new snapshot length and clears the staged delta before directory
sync. If that sync fails, the worker stops and the terminal failure checkpoint
uses the new offset and retries directory sync. Persistent sync failure is
reported as uncertain durability and leaves the replacement in place.

At startup, before any writer runs, the owner removes stale regular files
named `<canonical-job-uuid>-<decimal-suffix>.tmp` and syncs the directory.
Other files and symbolic links are left alone. A cleanup failure is logged
without blocking recovery of the published records.
