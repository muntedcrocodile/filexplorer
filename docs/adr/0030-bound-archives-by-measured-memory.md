# 30. Bound archives by measured memory

Date: 2026-12-28

Status: accepted on 2026-12-29

## Context

An archive says itself how many entries it has, how long their names are and how large
their contents are. A hostile one must not use up the app's memory, or the phone's storage
without a question. Until 1.0.0 a fixed limit of 16 MiB for the index did the first, with
rough charges for each entry. An entry was charged two to three times what it takes, so
about 3,000 files in a ZIP were too many. A fixed limit of 8 GiB applied to extraction and
also to a look into the archive, which writes nothing.

The app does not ask for a large heap. Android gives it 128 to 512 MB, usually 256 MB.

Measured with 10,000 entries and paths of 45 characters, in bytes for each entry:

| | Library tables, while the archive is read | Index that stays |
|---|---|---|
| ZIP | 670 to 1,450 | 920 |
| 7z | 520 | 770 |
| TAR | none | 840 |

A job that extracts also keeps a record of every file, once in the worker and once in the
job queue ([ADR 0014](0014-incremental-job-journal.md)). That is about 4 KB for each file,
more than everything else together.

## Decision

- Charge what each structure was measured to take, rounded up. A test measures them again
  and fails when one takes more than its charge. The charge covers names, link targets and
  extra fields.
- Give back a reader's charge when it is closed. The index is built after that.
- The index may take a quarter of the heap, at least 16 and at most 64 MiB. All cached
  indexes together may take no more than that, except that the newest always stays.
- The records of all running extractions share as much again. A job reserves its part
  before it writes anything. It waits while another job has the memory, and refuses an
  archive that could never fit, with the advice to extract it in parts.
- The limit on size belongs to extraction only. The dialog still starts at 8 GiB, and a
  larger archive needs a higher number from the user. A look into an archive has no limit on
  size. The compression ratio of at most 512 and the decoder time still bound it.
- Decoder time is five minutes plus one second for every 8 MiB of output, so that large
  archives can finish and a decoder that delivers little still stops.
- Because an archive may now be read for longer, Cancel must work during all of it. The
  coroutine that started the work is known to the code that reads the archive, which looks
  between small pieces whether it was cancelled. That covers making the index, reading and
  passing over contents, and checking a password, in a job, a tab, a dialog and a search.
  Leaving the folder or closing the tab stops an opening in the same way. A cancelled job
  still closes and deletes its partial file, which takes as long as the storage needs. Publishing a
  finished file is not stopped ([ADR 0025](0025-let-a-cancelled-worker-roll-back.md)).
- Extraction saves only the parts of its state that changed. Comparing all records for every
  save took 51 seconds for 1,000 files and 216 seconds for 2,000 on a computer. Now 10,000 take
  about 25 seconds.
- Creating an archive that this app could not open again is allowed, because other apps can
  open it. The job's result says so.

## Consequences

The number of files depends on the phone and on the length of the paths. With 256 MB, a ZIP
of about 25,000 files and a 7z or TAR of about 50,000 can be opened, and about 14,000 files can
be extracted in one job. With 128 MB it is half of that.

A new version of Commons Compress or zip4j can need more memory for an entry. The test then
fails, and the charge has to follow.

The limit for the index holds for each archive, not for two very large ones that are opened or
extracted at the same time.
