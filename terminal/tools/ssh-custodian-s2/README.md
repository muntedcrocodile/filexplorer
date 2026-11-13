# Custodian S2: asynchronous metadata owner (host checkpoint)

This separate source revision preserves S1 source, binaries and evidence unchanged.
Authored Apache-2.0; no new external library. It is not yet selected by the App or
admitted as `CUSTODIAN_V2`.

A captured metadata-child holder precedes socket/fork acquisition. The single-thread
standalone daemon forks the writer before listener/source/bridge creation. The child
keeps only its actual private IPC endpoint and inherited store descriptors; no PTY,
source-control or bridge endpoint enters it. The parent retains its original POSIX
owner descriptor (no duplicate close releases that lock). Each IPC datagram requires
actual original fork PID+UID credentials, bounded type/length/contiguous ID, no rights.
Hostile same-UID/admin/kernel or sourced-parent code remains outside the isolation
claim. Correlation and CRC are not attestation.

START/INPUT_MAY_OCCUR epoch and new control-ID reservation records are forced only
by this actual child. The actor never waits on fsync or a child acknowledgement.
Source start waits for the actual epoch acknowledgement before fork/earliest input.
A live source's builtin read/raw input/native observation/output pumps keep running
while a control admission is pending. IDs are returned only after the durable child
acknowledgement. Writer loss poisons new admissions; pending results stay UNKNOWN,
known delivered outcomes stay known, and the existing genuine raw source remains.

Writer queue32 and source control reservations16 are fixed non-evicting arrays;
unknown/pending cannot be consumed or evicted. Control records have a conservative
lifetime maximum64; compaction/recovery is not inferred from queue retirement. An
exact live-session duplicate returns the same native ID with no second mutation.
No requests are replayed on writer/bridge/service loss. No raw keystrokes or output
are journaled. Disk failure, state corruption and missing initialization fail closed.

Current additional host proof: actual writer32cap/stop-resume/known-final-after-loss;
actual stopped writer during builtin-read admission with original input live, ID
only after ACK, writer death -> UNKNOWN then original variables/input still live.
Four retained S1 cases execute against this revision separately; old S1 results are
not rewritten. Every captured fixture PID/start/session is explicitly terminated and
reaped/absent before private-root removal; this is test teardown, not production
source disposal. No network/sshd/Docker/device or deployment occurs.

Native7 CD dispatch/finals/consume and attachment handoff/query/recovery are the next
required implementation in this directory, not supported by the present checkpoint.
Namespace/current route/every-client anchor and App owner/journal composition remain
independent requirements; no mapped lease/Available/tab commit comes from these
frames. Server ABI build/source/license closure, immutable manual policy/service
supervision and actual SSH/Android acceptance remain required.

Run `python3 terminal/tools/ssh-custodian-s2/build_host.py --shell /exact/host/zsh`.
The script records exact compiler/source/ELF/input/data fingerprints and executes
host artifacts only. It does not claim host glibc ABI is the pinned server ABI.
