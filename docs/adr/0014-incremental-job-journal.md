# Persist job changes in an append-only journal

FileXplorer retains one private `jobs/<uuid>.json` file per job. A single IO
owner orders journal writes, user commands and worker completion. Rewriting all
prior results and the complete per-item state for every new result made total
write volume grow quadratically.

## Format and migration

The version 2 file is UTF-8 JSON Lines. Each committed line ends in LF.

1. The exact header is `["FXJ",2]`. A legacy object reader cannot mistake it
   for an executable queued job.
2. The initial snapshot is the version 1 object, including the job ID, kind,
   title, specification, creation time, status, progress, state and results.
3. Each later line contains its starting byte offset, current status and
   progress fields, and optionally one `result` and a `changes` array. Absent
   optional progress fields clear their previous values. Identity, creation
   time and specification stay in the initial snapshot.

A change is `[path,value]` for assignment or `[path]` for removal. Paths are
nonempty arrays of literal object keys and zero-based array indices. A JSON
null value is distinct from removal. Array growth appends at the current
length and removals proceed from the tail. Replay applies edits in order.
For example, `[[["done",3],"notes.txt"]]` appends a fourth name to `done`.

Existing unversioned and version 1 objects remain readable. The next required
write migrates the complete current record. Creating or migrating a file uses
a unique sibling temporary file, file sync, atomic replacement and directory
sync. Loading alone leaves legacy files unchanged, including queued deletes
that require explicit confirmation after a restart.

## Durability and recovery

A worker's `commit(result)` records its state changes and result in the same
line. `saveState()` records state changes alone and `result(item)` adds only
the result. Each call waits for the owner to write and sync the file. Status
and progress checkpoints use the same log. A failed write stops the worker.
The owner attempts a terminal failure checkpoint and, if that also fails,
tries to retire the stale record. A fully unwritable directory can prevent
both actions.

Recovery streams complete lines, validates their offsets, fields, edits and
results, and reconstructs the latest state and result history. A final line
without LF is uncommitted, even if its JSON parses. The next writer truncates
that tail before appending. A missing initial snapshot or invalid committed
line quarantines the job as a whole. An IO error reading the file leaves it
untouched for retry on the next launch.

For a fixed-size item and edit, writes are proportional to the new data plus
status fields and the digits in offsets and indices. Existing results share
append-only storage with fixed-length UI views. Long jobs accumulate log
entries until removal, and startup replays that history on the IO thread.

Workers can pass changed paths to `saveState` and `commit`. For example,
`commit(item, listOf("outcomes", key))` looks up one outcome without scanning
the plan or other outcomes. Segments are literal keys in objects and decimal
indices in arrays. Include all changed subtrees, including consecutive new
array indices or removed tail indices. Unlisted changes stay in worker memory
until selected. No paths or an empty path compares the whole state. Both
forms write the same edits and use the same recovery code.
