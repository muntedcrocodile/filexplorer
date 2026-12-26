# 25. Let a cancelled worker roll back before the job ends

Date: 2026-12-25

## Context

Cancel used to write the terminal frame of [ADR 0014](0014-incremental-job-journal.md)
at once and close the worker's connections. The worker could then save nothing. A
replacement (ADR 0013) that had moved the original to its backup name could not
record its rollback, so it did not start one, and no result named the backup.

## Decision

- Cancelling a running job first writes a durable intent: a frame with status
  CANCELLED and `"cancelling": true`. Versions that do not know the field load a
  cancelled job. No version resumes it.
- From then on `checkpoint()` throws. The worker may still save state and results.
  Its ordinary connections are closed. A connection that is publishing or replacing
  a file stays open, and cleanup may open new ones.
- A replacement checks for Cancel just before it moves the original and just before
  it installs the stage. The second check triggers the ordinary rollback.
- Once the new file is installed, a Cancel during its read-back keeps both versions.
  After the last block is read, the replacement completes and the backup is removed.
  A symbolic link and an archive job have no cancellable read-back, so they complete
  too. A completed transfer may then end without its own result.
- A check that runs while the original is away may look up its source on another
  server. Cancel closes such a lookup and refuses the next one, so the rollback
  never waits for that server.
- When the worker has exited, the terminal frame drops the field. The user sees
  “Cancelling…” until then, however long it takes.
- Before it exits, the worker looks up the names in its saved state. Each item with
  a remaining stage, backup or partial file gets one FAILED result that names them.
  A failed lookup counts as “may remain”, and so does a missing name in a folder
  that is itself missing or has been replaced by another one. An aborted remote write is always named, because it can
  still become visible later. The final name is listed only with a backup, or if it
  may be the job's own partial copy.
- Where local storage can only publish by copying, the new file is there before its
  receipt can be saved. The worker therefore saves that it is about to copy
  (`"copies": true`) first. From then on the final name may be a partial copy. The
  same goes for a direct move, which reserves its name with an empty file or folder,
  and for a new folder that was not saved yet.
- The worker has 30 seconds. Then all its connections are closed, and 5 seconds later
  the next job gets its slot. The cancelled job isn't over: a worker that is stuck in
  one storage call can still change files when the call returns. It then stops, names
  what remains and ends the job. An extracted file or a new archive that was still being
  written does not get its final name.
- If the process dies while cancelling, the next start ends the job from the saved
  state. It names every possible leftover without looking at storage, and runs no job
  code. A job cancelled while paused is handled in the same way.

A foreground timeout is not a Cancel. It still closes every connection at once,
refuses further writes and leaves the checkpoint for Resume.

### A job that can't be saved

When a save fails, usually because storage is full, the job must stop. It stops in the
same way:

- The worker gets the same time to put files back and look at what remains. After that
  the job ends without it, and the queue names every possible leftover from the saved
  state. A later save could fail too, so this doesn't wait for the worker. Its frame
  has status FAILED and `"cancelling": true`. If that can't be written either, the last
  good record is set aside as `<id>.bad` (ADR 0014), and results stay in memory.
- A pause, time limit or Cancel can fail to save while the worker is about to change a
  file. The worker saves before each such change, so its next save throws once. Later
  saves succeed in memory, so that cleanup can finish.
- A replacement restores the original even if it can't record that it is about to. The
  record then still says “publishing”. Resume and recovery handle that state: they find
  the original in place, and either publish again or name the files.
- When the worker has ended, the queue tries to save the job once more, because removing
  a stage may have freed space. A successful save replaces the record that was set aside.
  If it fails, the running app still shows the names.
- After a restart, a set-aside record that can still be read is shown as a failed job
  with its own title and names every possible leftover. It never runs. A record that
  can't be read keeps the “moved aside” message.
- A job without a worker, such as a paused one that can't be resumed, names its files
  from its saved state at once.

Every message that names a hidden backup also names its folder. For a document folder
that is its saved name, or its path on Android's own storage, because the queue must not
ask the provider.

## Consequences

Cancel can take up to 35 seconds to finish on a connection that does not answer. On
storage that never answers, the job shows “Cancelling…” until the app restarts, and only
then names its files. Until version 0.2.1 it ended after 35 seconds. The page then said
“Cancelled” while the worker could still be writing.

A worker that is stuck after its time no longer keeps the device awake or the
foreground service running. The job doesn't count as running in the notification, and
thumbnails from its server load again. A job that could not be saved can still end before its
worker. That worker can no longer write to the journal, but a local call already in
progress can still complete.

After a rollback the verified stage stays in the folder and is named. Names taken
from saved state alone can include files that are already gone.

The reader of saved names (`Leftovers`) lives with the queue, because it must work
when no worker can answer. It knows the receipt fields of transfers, deletes and
archive publications, so a change to those fields must update it.
