# Persist job changes in a framed, append-only journal

Status: accepted.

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

Each UTF-8 payload is limited to 32 MiB, including initial and compacted
snapshots. Before installing edits or adding a result to history, the owner
checks the complete encoded delta including its metadata, offset, edits
and result. An oversized delta fails the job. The FAILED checkpoint can
still be written with the previous state and results intact.
Both ordinary recovery and the search for later frames validate the declared
length before allocating a payload buffer. The same limit applies per legacy
object or line. If a record still exhausts memory during decoding, recovery
quarantines that job and continues with the remaining files.

The checksum detects accidental damage. The length and CRC exclude the prefix
and LF. The first payload is a version 1 snapshot with job ID, kind, title,
specification, creation time, status, progress, state and results. Further
payloads carry the starting byte offset of their frame, current status and
progress, and optionally one `result` and a `changes` array. Absent optional
progress fields clear their previous values. The initial snapshot retains
identity, creation time and specification.

`conflictChoice` stands beside the status in every record once the user has answered
a conflict for the whole job, as `REPLACE`, `SKIP` or `KEEP_BOTH`. The write that closes
the question adds it, and the worker uses the answer only after that write is synced.
So a choice that could not be saved, or whose record is torn, is unknown after a restart
and the job asks again. The same goes for a record without the field, such as one from
1.0.1, and for a value that this version cannot use. The choice belongs to one job and is never
copied to another. It only answers the question: an item is still checked before it is
replaced, and an uncertain recovery still waits for Resume.

1.0.1 ignores the field. It would open an unfinished job of a later version and ask
again. Its own records leave the field out, so a later version then asks too.

The question shows one version of the existing file, and the answer is for that version. `conflictSeen`
is saved in the same write as `conflictChoice`. It holds two hashes of 32 hexadecimal digits: one of the
item that the question was about, and one of the place, size, times, identity and validator of the
existing file. For a folder it leaves out what changes with its contents. A restarted job that comes to
the same item compares them. If the file is another version by now, the job asks about it again. The
choice for all stays for every other item. If the user now answers for this file alone, the choice for
all still holds for the rest. If the user answers for all, the new answer replaces the old one. A new
change time alone, such as after Android has scanned the storage, also counts as another version. If a
server gives no change time or validator, as with SFTP, an edit that keeps the size and the modification
time is not noticed, so the job does not ask again.

Other files that change before the job reaches them are replaced as the user chose for all, with or
without a restart. A record with a choice but without `conflictSeen` uses the choice without this
check. If `conflictSeen` cannot be read, the choice is not used and the job asks.

The number of finished items is reported by the worker before it saves the result or the state of
an item. Every record and every open question takes the progress reported last, so the count in the
journal and on the screen is that of the finished items.

A change is `[path,value]` for assignment or `[path]` for removal. Paths are
nonempty arrays of literal object keys and zero-based array indices. Array
growth appends at the current length and removals proceed from the tail.
In-bounds Java null padding in Android arrays becomes a JSON null value.
Replay applies edits in order. For example, `[[["done",3],"notes.txt"]]`
appends a fourth name to `done`.

Existing unversioned and version 1 objects and version 2 unframed JSON Lines
journals remain readable. The next required write migrates the complete
current record. Loading a valid record alone leaves the file unchanged.

## Durability and recovery

A worker's `commit(result)` records state changes and result in the same frame.
`saveState()` records state changes alone and `result(item)` adds only the
result. Each call waits for the owner to write and sync the file. Status and
progress checkpoints use the same log. Each journal instance must sync the
parent of the jobs directory once before accepting a checkpoint, even if
the directory already exists. A prior process may have died between creating
the directory and syncing its parent. A failed sync is retried on the next
write.

A failed write stops the worker. The owner attempts a failure
checkpoint. If this also fails, the owner tries to retire the old record.
Successful retirement preserves the bytes in quarantine and makes the job
unavailable for ordinary resume. The worker then gets time to clean up, and the
owner tries to save the terminal record once more, as
[ADR 0025](0025-let-a-cancelled-worker-roll-back.md) describes. If retirement also fails, an older active
checkpoint may remain eligible for replay. Neither outcome guarantees a
durable FAILED checkpoint. A pending directory sync after atomic replacement
has separate handling below.

Cancellation registers an in-memory intent synchronously. The scheduler
checks it before writing RUNNING and again when granting the worker a slot.
The returned `StateFlow<CancelStatus>` lets the UI show “Cancelling…” while
the request is CANCELLING. CANCELLED acknowledges a synced terminal frame.
A failed or inapplicable request returns NOT_CANCELLED. A running job first gets
a durable CANCELLED frame marked `cancelling`, and its terminal frame follows when
the worker has cleaned up. [ADR 0025](0025-let-a-cancelled-worker-roll-back.md)
describes that phase.

There is a crash window between tapping Cancel and the cancellation becoming
durable. If the process dies in that window and leaves the previous active
checkpoint intact, an otherwise auto-recoverable job replays on restart.
A torn cancellation instead triggers the confirmation rule below. The Jobs page
shows “Cancelling…” until the request is acknowledged, and says so if the job
was not cancelled.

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
logs the invalid tail and marks the verified prefix uncertain. A read IO
error leaves the file in place for retry.

The first write after uncertain recovery always stages and syncs a complete
snapshot, atomically renames it over the damaged file, then syncs the jobs
directory. In particular, retrying Cancel leaves the damaged file intact
until the terminal snapshot replaces it. A crash sees either the torn tail
requiring confirmation or the replacement. A staging failure cannot fall
back to truncation or append. If even the FAILED replacement cannot be
staged, the uncertain file stays in place for confirmation on restart.

An unfinished job with an uncertain prefix, and every unfinished delete,
comes back PAUSED in memory with a confirmation message. This includes a
RUNNING admission checkpoint whose worker may never have started. The file
stays untouched until explicit Resume or Cancel. Finished jobs stay finished.
Other unambiguous interrupted jobs recover automatically per ADR-0004,
while persisted pauses remain paused. A foreground refusal, missing data
sync service type or timeout persists PAUSED. Resuming after a timeout uses
the worker's checkpoints without displaying a process restart in the UI.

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

A transfer keeps one receipt per item until the job ends. The commit that
records a file as DONE also removes the parts of its receipt that no later
step reads, such as the stage and backup observations. A move keeps the
proof its source removal needs, the published entry and its hash, and
whether a file was replaced, which decides if the source is kept. If the
source is kept because an SFTP server could not guarantee a free name
([ADR 0013](0013-publish-siblings-without-overwriting.md)), the receipt says so.
A document destination keeps the address and name of the published entry,
which every restart looks up again. Full receipts from earlier versions stay
valid. A receipt with only some of the removable parts is damaged.

After appended frames reach the larger of 1 MiB and the last snapshot's
byte length, the next checkpoint replaces the file with one full snapshot
including that checkpoint. Scaling the threshold with retained data avoids
frequent rewrites of large, growing result histories. Creation, migration
and compaction all sync a unique sibling temporary file, atomically rename
it over the destination, then sync the directory.

A full snapshot is first measured without encoding it. The count is a lower
bound, so it rejects only snapshots that cannot fit the payload limit. They
fail as an oversized encoding does, without the memory to build one.

Before rename the old log is authoritative. If a compaction fails at this
stage, the owner frees the staging space, appends and syncs the pending delta
in the existing log, and defers another compaction attempt for one more
threshold of log growth. An append failure follows normal checkpoint failure
handling. This fallback applies only to ordinary compaction. Creation,
migration and uncertain recovery always require a replacement.

After rename the replacement is authoritative. The owner resets the offset
to the new snapshot length and clears the staged delta before directory
sync. If that sync fails, the worker stops. What the terminal failure
checkpoint does next depends on the path that renamed:

- After ordinary compaction, it appends at the new offset and retries the
  directory sync.
- After uncertain recovery, `recoveryUncertain` stays set until a directory
  sync succeeds, so it stages and renames a second full snapshot, then
  retries the sync. If staging that second snapshot fails, the first
  replacement stays visible and no directory sync is reached. That
  replacement holds the checkpoint the user confirmed (Resume or Cancel),
  so a restart never runs unconfirmed work. A power loss can still undo
  the unsynced rename. The damaged log then reappears and is again
  recovered as uncertain, paused for confirmation.

Persistent sync failure is reported as uncertain durability and leaves the
replacement in place.

Uncertain recovery always writes a full snapshot, and that snapshot must fit
the 32 MiB payload cap. Each appended delta is capped on its own, so a v3 log
can hold state whose full snapshot is larger than the cap: ordinary compaction
falls back to appending when the snapshot can't be written. If such a log
later has a torn tail, Resume or Cancel needs a full snapshot larger than the
cap, and both writes fail, even on healthy storage. In that process the job
then shows FAILED with "Could not replace the damaged journal. Recovery still
requires confirmation." The verified prefix stays on disk untouched, so on
the next launch the record is recovered as uncertain again and paused for
confirmation. This is an accepted residual.

At startup, before any writer runs, the owner removes stale regular files
named `<canonical-job-uuid>-<decimal-suffix>.tmp` and syncs the directory.
Other files and symbolic links are left alone. A cleanup failure is logged
without blocking recovery of the published records.
