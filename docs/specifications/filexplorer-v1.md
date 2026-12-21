## Problem Statement

Technical Android users need a file explorer that exposes exact locations, detailed filesystem information, and powerful operations without sacrificing control to simplified mobile navigation. On GrapheneOS, storage permissions and provider abstractions also make it easy for an explorer to imply access, paths, or Unix metadata that it does not actually have. A terminal presented as a command submission form does not provide the interactive shell behavior these users need.

## Solution

Build FileXplorer as a private, native Android application for unrooted GrapheneOS and Android 15+ ARM64. Use the selected dense Atlas Wrap interface with Ledger's dark/green treatment: an exact clickable path first, wrapping technical listings, parent navigation through `..`, and bottom workspace navigation with a left tab drawer.

Each tab owns an explorer and, where genuinely available, a directly typed interactive local or SSH terminal in the same location. Support local and attached storage, Android document providers, SFTP, SMB 3, HTTPS WebDAV, archives, code/config editing, technical metadata/actions, and recoverable file-operation jobs. Grey out Terminal when the location cannot provide a genuine shell. Preserve platform restrictions and show backend limitations truthfully.

## User Stories

1. As a technical Android user, I want a native application that works without Google Play services, so that I can use it on official unrooted GrapheneOS.
2. As a technical Android user, I want a privately distributed signed APK, so that I can install and update it on my devices using one stable application identity.
3. As a technical Android user, I want the full exact location at the very top, so that a friendly label never obscures where I am working.
4. As a technical Android user, I want each meaningful path segment to navigate to its parent location, so that I can traverse a hierarchy directly.
5. As a technical Android user, I want a `..` listing entry with explicit root and grant boundaries, so that parent navigation does not need a separate back button or imply unavailable parents.
6. As a technical Android user, I want a dense wrapping list without horizontal table scrolling at phone width, so that scarce screen space is devoted to useful file information.
7. As a technical Android user, I want Ledger's dark/green treatment and the selected Wrap arrangement, so that the application feels like the technical tool I chose.
8. As a technical Android user, I want bottom navigation for Tabs, Explore, Terminal, Jobs, and View, so that the workspace controls remain predictable.
9. As a technical Android user, I want the far-left Tabs control to open a left drawer, so that the open-tab list does not permanently consume the top of the screen.
10. As a technical Android user, I want independent tabs with their own location, history, selection, terminal, and view settings, so that switching tasks preserves context.
11. As a technical Android user, I want bookmarks, refresh, and a two-directory workspace, so that I can repeatedly navigate and operate between locations efficiently.
12. As a technical Android user, I want hidden entries visible and the redundant `.` entry omitted, so that the listing is complete without unnecessary navigation clutter.
13. As a technical Android user, I want file type, mode, link count, owner, group, size, modification time, symlink targets, and block totals where available, so that browsing exposes the useful information in `ls -al`.
14. As a technical Android user, I want unresolved owners/groups to retain numeric identifiers, so that missing names do not erase useful identity information.
15. As a technical Android user, I want absent and synthesized metadata identified, so that I can distinguish backend reports from unavailable underlying filesystem facts.
16. As a technical Android user, I want full entry details including inode, device, allocated blocks, and timestamps where supported, so that compact rows do not lose inspectable technical information.
17. As a technical Android user, I want reversible handling of unusual names and control characters, so that display formatting does not change the entry on which an operation acts.
18. As a technical Android user, I want clickable headers to sort displayed columns in either direction, so that I can inspect entries using the field that matters to my task.
19. As a technical Android user, I want merged or separate directory/file sorting with either group first, so that the listing can follow my preferred ordering.
20. As a technical Android user, I want simplified decimal sizes at two significant figures by default and optional binary units or exact bytes, so that readability does not prevent precise inspection.
21. As a technical Android user, I want sorting to use underlying values, so that rounded sizes and formatted times do not distort order.
22. As a technical Android user, I want local timestamps by default and a UTC option, so that the same stored time can be inspected in the appropriate timezone.
23. As a technical Android user, I want validated strftime strings, presets, a sample, and a generator link, so that timestamp presentation is under my control.
24. As a technical Android user, I want global defaults, per-tab overrides, named view presets, and reset/inherit actions, so that customized views are reusable and predictable.
25. As a technical Android user, I want all-files access and document grants handled explicitly, so that I can use the access available to the app without misleading promises about protected locations.
26. As a GrapheneOS user, I want Storage Scopes and denied access respected, so that restricted visibility is not mistaken for an exhaustive filesystem view.
27. As a technical Android user, I want document URIs labeled exactly as document URIs, so that provider locations are usable without fabricated filesystem paths.
28. As a technical Android user, I want SFTP, SMB 3, and HTTPS WebDAV connections, so that local and remote files are available in one explorer.
29. As a technical Android user, I want protocol-specific authentication and server trust checks, so that saved connections retain the correct identity and security properties.
30. As a technical Android user, I want optional encrypted credential storage and addresses/logs without secrets, so that convenience does not require leaking credentials.
31. As a technical Android user, I want no telemetry or unrelated background networking, so that networking serves the operations I requested.
32. As a technical Android user, I want multiple selection, copy, move, rename, create, and confirmed permanent deletion, so that I can perform complete everyday file management.
33. As a technical Android user, I want inspectable queued jobs with progress, cancellation, pause/resume, and retained results, so that long operations remain understandable and controllable.
34. As a technical Android user, I want explicit replace, skip, and keep-both conflict choices, so that existing files are never silently overwritten.
35. As a technical Android user, I want cross-backend moves verified by destination read-back SHA-256 before deleting a source, so that a successful-looking transfer is not enough to discard my original.
36. As a technical Android user, I want source changes and metadata-preservation failures reported, so that operations do not silently change meaning during execution.
37. As a technical Android user, I want durable per-item checkpoints and automatic recovery of running jobs when possible, so that interruption does not force all completed work to start again.
38. As a technical Android user, I want partial bytes and object identities revalidated before resuming, so that stale or unrelated partial files are not trusted.
39. As a technical Android user, I want only unfinished items restarted when offset resume is unavailable, so that every supported backend has an honest recovery path.
40. As a technical Android user, I want ambiguous publication/deletion outcomes reconciled before retry, so that recovery cannot delete a different file that reused the same pathname.
41. As a technical Android user, I want completed items and paused states preserved, so that recovery respects both prior progress and my decisions.
42. As a technical Android user, I want symlinks copied as links by default with unsupported destinations identified, so that recursive operations do not unexpectedly traverse other locations.
43. As a technical Android user, I want chmod, chown, and symbolic/hard-link creation only where supported and authorized, so that technical actions expose real backend capabilities.
44. As a technical Android user, I want SHA-256 and SHA-512 checksum actions, so that I can inspect and compare file contents directly.
45. As a technical Android user, I want recursive filename search with literal, glob, regex, metadata filters, and optional content search, so that I can find entries without leaving the explorer.
46. As a technical Android user, I want streamed cancellable search results with complete addresses and disclosed remote-content costs, so that broad searches remain useful on mobile connections.
47. As a technical Android user, I want archive browsing/extraction for ZIP, 7z, TAR, TAR.GZ, and TAR.XZ, so that common archives can be inspected as locations.
48. As a technical Android user, I want ZIP/TAR creation, encrypted ZIP read/write, and encrypted 7z extraction, so that common packaging workflows are available without another app.
49. As a technical Android user, I want bounded extraction that cannot escape its destination, so that archive members do not overwrite unrelated locations or create unsupported special files.
50. As a technical Android user, I want nested archives opened explicitly and staging downloads disclosed, so that archive navigation does not trigger uncontrolled recursive work or hidden transfers.
51. As a technical Android user, I want a code/config editor with line numbers, highlighting, find/replace, regex, go-to-line, undo/redo, and explicit Save, so that file inspection can lead directly to useful edits.
52. As a technical Android user, I want local, provider, and remote editing with recovery drafts and external-change detection, so that interrupted or concurrent editing does not silently discard work.
53. As a technical Android user, I want encoding, BOM, and newline style preserved, so that editing a file does not unintentionally rewrite its format.
54. As a technical Android user, I want staged saves and atomic replacement where supported, with limitations disclosed, so that saving does not pretend every backend offers the same guarantees.
55. As a technical Android user, I want a configurable initial 16 MiB editing limit and streamed viewing above it, so that large files remain inspectable without exhausting the app.
56. As a technical Android user, I want binary files treated as read-only and enormous lines handled in bounded portions, so that viewing cannot turn into accidental corruption or an unresponsive screen.
57. As a technical Android user, I want non-text files opened/shared through appropriate Android apps using temporary URI grants, so that the explorer can cooperate with existing viewers.
58. As a technical Android user, I want explicit staging, a clearable configurable cache, and consent before large downloads, so that remote viewing does not hide its storage or network costs.
59. As a technical Android user, I want a genuine local interactive shell attached to a PTY, so that shell state, line discipline, signals, and foreground programs behave normally.
60. As a technical Android user, I want a genuine persistent SSH shell with a real remote PTY, either through standard raw SSH PTY/shell requests or the explicitly configured authenticated helper mode with a real inner PTY, so that remote interaction is not implemented as one command request at a time.
61. As a technical Android user, I want typing directly into the terminal surface, so that a separate command field or Send action never stands between my keyboard and the shell.
62. As a technical Android user, I want correct hardware-keyboard, software-keyboard, composition, paste, and Unicode input, so that normal mobile text entry remains reliable inside a terminal.
63. As a technical Android user, I want control characters, cursor keys, alternate screens, scrollback, and window resizing supported, so that interactive terminal programs can function.
64. As a technical Android user, I want password echo to be controlled by the terminal program, so that hidden input is not re-echoed or captured by the application.
65. As a technical Android user, I want the two-row Termux-style extra-key strip I supplied, so that Escape, Tab, modifiers, arrows, Home/End, and page keys are usable from a phone keyboard.
66. As a technical Android user, I want Ctrl/Alt modifier state to be visible and the terminal focus retained after extra-key taps, so that shortcuts reach the intended program without dismissing the keyboard.
67. As a technical Android user, I want foreground programs to keep receiving input while explorer navigation waits, so that synchronized browsing cannot freeze an editor, password prompt, or running command.
68. As a technical Android user, I want shell and explorer directory changes acknowledged at safe boundaries, so that automatic navigation cannot inject commands into unrelated programs or misreport the current location.
69. As a technical Android user, I want Terminal greyed out where a genuine mapped shell is unavailable, so that no substitute interpreter or unrelated local directory is presented as a real shell.
70. As a technical Android user, I want surviving terminal sessions reattached after UI restarts and context restored after process death without command replay, so that recovery does not execute commands I did not re-enter.
71. As a technical Android user, I want optional server-side tmux reattachment, so that supported SSH sessions can keep remote work alive across disconnections.
72. As a technical Android user, I want opt-in encrypted terminal history/transcripts separate from diagnostics, so that recovery records do not become accidental plaintext logs.
73. As a technical Android user, I want responsive large-directory, long-path, and large-file behavior with keyboard/accessibility support, so that information density does not make the tool unusable.
74. As the initial recipient, I want verification on the shared Android device and a downloadable signed APK, so that I can then perform GrapheneOS-specific testing on my own device.

## Implementation status

The stories and acceptance criteria describe the agreed scope. The Android app
has been rebuilt around [ADR-0012](../adr/0012-rebuild-the-application-layer.md).
The [app](../../app/) uses Compose, direct `FileSystem` backends and a JSON job
journal. The [terminal](../../terminal/README.md) and [shell runtime](../../shell-runtime/)
supply the emulator, PTY bridge and packaged zsh. See the
[build guide](../development.md) for the toolchain and modules.

Known differences from the agreement include the following.

- The [explorer](../../app/src/main/kotlin/dev/muntedcrocodile/filexplorer/ui/Explorer.kt)
  places a toolbar with Back and Forward above the path. The approved Wrap design
  still requires the address first and `..` for parent navigation without a Back button.
- [Packaged zsh](../adr/0007-package-foss-zsh-for-native-synchronization.md)
  uses standard hooks and a private channel for local directory changes.
  SSH requests a remote PTY and can start a shell or attach to tmux. Choosing a
  start directory does not synchronize later navigation. The synchronized
  [ADR-0010 helper](../adr/0010-use-an-explicit-ssh-helper-with-a-real-inner-pty.md)
  remains outstanding. Local shell history is in memory. Encrypted, opt-in
  history and transcripts remain requirements.
- Cross-storage move verification is not yet met (see issue #3,
  B-8). For regular files, [TransferJob.copyFile](../../app/src/main/kotlin/dev/muntedcrocodile/filexplorer/ops/Operations.kt)
  checks the SHA-256 digest of the written bytes by read-back when verification
  is requested or a move crosses `FileSystem` instances. Different local mounts,
  document providers or remote connections can share an instance. In those
  cases a copy-and-delete move can delete the source without read-back.
- The direct backends are not yet verified against the [ADR-0018](../adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md)
  identity and re-check rules. For example, the
  [SFTP backend](../../app/src/main/kotlin/dev/muntedcrocodile/filexplorer/remote/SftpSession.kt)
  now refuses known symlinks before opening a file and re-checks the opened
  handle, but this has not been audited across every backend operation.
- [ADR-0012](../adr/0012-rebuild-the-application-layer.md) retired the separate
  [observed-path](../adr/0008-offer-explicit-observed-path-operations.md),
  [SFTP path-resolution](../adr/0009-permit-explicit-sftp-path-resolution-risk.md)
  and [WebDAV parent creation-time](../adr/0011-confirm-operation-scoped-webdav-parent-creation-time-risk.md)
  modes in the rebuild. The owner accepted ADR-0012 on 2026-12-21 (see
  issue #1 record), so this specification no longer requires those modes.
  The direct backends must still enforce the same safety requirements, including
  [directory identity binding](../adr/0006-bind-output-to-chosen-directory-identity.md)
  where the backend supplies directory identity ([ADR-0018](../adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md)).
  A selected address grants no additional consent. See issue #3
  for safety fixes and the feature-completion milestone for unmet requirements.

## Implementation Decisions

- **Application shape:** native Android, minimum Android 15, ARM64 initial delivery, no Google Play dependency. Separate location/storage capabilities, tab state, file jobs/recovery, editor/archive services, and terminal session ownership behind application-facing behavior contracts. Select and pin compatible Android/JVM/native toolchain versions and dependencies using primary documentation and actual builds.
- **Selected interface:** Atlas B Wrap with Ledger dark/green colors. Exact location segments are the first app content; minimize other top chrome. Wrap rows and compact content to fit phone width without horizontal table scrolling. Full exact values remain inspectable. Keep bottom navigation with Tabs at the far left opening a left drawer. Preserve accessibility and keyboard access despite compact presentation.
- **Navigation model:** each Tab owns confirmed location, history, selection, settings, and genuine terminal state when available. Support multiple tabs and a representative two-visible-directory workspace. `..` is navigation only, never selected or passed into file jobs; `.` is omitted. Roots, provider grants, server roots, and archive boundaries cannot invent parents. Keep absolute navigation and resolved symlink paths distinct.
- **Location identity:** support app-visible local filesystem paths, endpoint/share-qualified remote paths, exact labeled document URIs, and explicit archive container/member addresses. Provider document IDs are opaque; do not construct fake filesystem paths from them. Preserve operation identity through display escaping and URI/path conversion.
- **Storage access:** request all-files access for shared local storage and persist explicitly granted provider access where available. Respect Android protected locations, revocation, Storage Scopes, and provider limitations. Permission success does not prove complete visibility. Errors must distinguish empty content, partial enumeration, denied access, disconnected backends, and unavailable metadata.
- **Metadata:** preserve raw values and provenance separately from formatted presentation. Expose type/mode, link count, owner/group names and IDs, size, modification time, link target, and block totals when supplied, plus detailed inode/device/allocated-block/timestamp information. Unknown is not zero. Android synthetic permissions do not imply an editable underlying POSIX mode. Remote capabilities differ by protocol.
- **Sorting and view settings:** displayed columns have ascending/descending header sorting; wrapping metadata fields remain sortable through compact field controls. Sort using raw values. Default directory/file groups are sorted separately with directories first; support files-first and merged ordering. Hidden entries start visible. Persist global defaults, per-tab overrides, named presets, and reset/inherit behavior.
- **Size/time formatting:** default to decimal kB/MB/GB at two significant figures and local time using `%d/%m/%Y - %H:%M:%S`. Offer exact bytes, binary units, UTC, validated documented strftime directives, presets that set the format, one real preview formatter, and the requested generator link. Unsupported or malformed strings produce an error and retain the last valid actual format. Compact prototype representations are not permission to silently override selected settings.
- **Remote access:** SFTP, SMB 3, HTTPS WebDAV. Implement protocol-specific capability discovery, cancellation, errors, and object/version evidence. Support SFTP password and passphrase-protected key authentication with host-key verification, SMB username/password/domain with signing/encryption where supported, and WebDAV credentials with normal TLS validation plus explicit private-CA trust. Store credentials only through opt-in encrypted storage; redact secrets from addresses and diagnostics.
- **Operation contract:** multiple selection, copy/move/rename/create/delete/checksums/open/share. Queue inspectable jobs with progress, pause/resume, cancellation, per-item outcomes, and retained failures. Existing destinations require explicit replace/skip/keep-both decisions. Permanent deletion is clearly confirmed; completed items need not roll back. Cancellation is not successful completion.
- **Identity binding:** backends do the safest thing they can ([ADR-0018](../adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md)). Bind to identity wherever the backend gives evidence (inode or file ID, ETag, endpoint identity). Otherwise act on the chosen address with the strongest re-check available (type, size, modification time or ETag) immediately before the effect. Never silently overwrite. Never invent identity/durability, bypass permissions/capabilities, or silently fall back after a strong check fails. Automatic move-source deletion keeps its required proof gates, including source retention without destination durability; ambiguous mutations are not blindly replayed.
- **SFTP path resolution:** retain every available original expectation. Refuse known symlinks and non-regular files at the pre-check. SFTP cannot guarantee no-follow, so disclose that a path component can change between the re-check and the open ([ADR-0018](../adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md)).
- **Superseded consent modes:** the owner accepted [ADR-0012](../adr/0012-rebuild-the-application-layer.md) on 2026-12-21 (issue #1 record). The explicit observed-path ([ADR-0008](../adr/0008-offer-explicit-observed-path-operations.md)), SFTP path-resolution ([ADR-0009](../adr/0009-permit-explicit-sftp-path-resolution-risk.md)) and WebDAV parent creation-time ([ADR-0011](../adr/0011-confirm-operation-scoped-webdav-parent-creation-time-risk.md)) consent modes are superseded and not required. Their removal grants no additional consent.
- **Transfers and links:** cross-backend moves read back destination bytes and compare SHA-256 before deleting the source. Recheck source identity/version and retain changed originals. Ordinary copies check completion/byte count with optional hashing. Attempt supported mode/mtime preservation and report losses; do not change ownership by default. Preserve symlinks as links without recursive traversal; fail explicitly if a destination cannot represent them. Normally copy hard-linked files independently. Expose explicit capability-aware chmod/chown and link creation.
- **Durable recovery:** persist per-item identities, validated partial progress, conflict decisions, pause state, and copy/verify/publish/delete phases. Resume verified offsets where supported; otherwise restart only unfinished items. Recover previously running jobs when Android execution and credentials permit, retaining completed work. Stop for changed objects, conflicts, or ambiguous crash outcomes. Reconcile publication and source deletion instead of blindly replaying a pathname operation. Remote durable handles or acknowledged writes do not replace the app journal.
- **Search:** cancellable streamed recursive filename search with literal/glob/regex matching, metadata filters, optional text-content search, and complete result addresses. Do not follow symlinks or recursively search archives by default. Disclose remote content-download costs. Bound processing for large files, long lines, and expensive searches.
- **Archives:** browse/extract ZIP, 7z, TAR, TAR.GZ, TAR.XZ; create ZIP and TAR variants; encrypted ZIP read/write and encrypted 7z extraction. Stage remote/seek-dependent inputs explicitly. Reject traversal and link-based destination escapes; do not create device/socket/FIFO entries. Bound expanded size/count and report unsupported members. Open nested containers explicitly without automatic recursive extraction.
- **Editing:** code/config editing with highlighting, line numbers, literal/regex find/replace, go-to-line, undo/redo, and explicit Save. Preserve encoding/BOM/newlines, default UTF-8, support UTF-16 and a legacy-encoding choice, and prohibit silent lossy conversion. Initial configurable edit limit is 16 MiB; larger text uses a streamed viewer and binary files remain read-only. Keep recovery drafts, detect external changes, stage/atomically replace when supported, and disclose weaker backend save guarantees.
- **Opening/cache:** internal text viewing/editing and external non-text apps through temporary URI grants. Explicitly stage bytes when necessary; use a clearable configurable cache and consent before large downloads. Determine resource thresholds through measurement. Do not silently expand into bulk offline synchronization.
- **Local terminal:** run the user-selected packaged FOSS zsh shell with reviewed native synchronization integration under the app identity, using a real PTY master/slave, session/controlling-terminal setup, process groups, and shared session ownership outside the activity. A pipe-backed process or repeated command execution is insufficient. Use an immutable installer-managed executable with exact source/data/license notices and Android-compatible native packaging; no downloading executables into writable app-home storage, unrelated shell fallback, Linux distribution or package manager. The shell choice does not waive actual Android/runtime, input, job-control or safe-synchronization acceptance.
- **SSH terminal:** raw SSH independently verifies usable shell and PTY access and maintains a persistent PTY request, interactive shell request, streaming data, and window-change messages. For synchronized SSH, the user-approved explicit helper mode may instead use an authenticated SSH subsystem whose manually installed FOSS helper allocates a real inner PTY and runs the integrated zsh; propagate actual input/output and resize to that PTY. No automatic helper installation, raw-channel upgrade, repeated `exec` emulation, or capability inference from SFTP success. Verify actual prepared-account/route authority and the shell/SFTP namespace mapping before sharing a tab location. Helper trust, durable ownership/recovery, server custody, safe input ordering and Android/runtime acceptance remain required (ADR0010).
- **Direct terminal interaction:** the terminal emulator renders the live screen and encodes input directly, including committed IME text, composition, Unicode, paste, control and navigation keys. Enter sends terminal input rather than dispatching an application command form. Implement the supported VT/xterm behavior honestly, including cursor modes, erase, attributes, scrolling/alternate screens, and resize. Advertise only a terminal type the engine supports.
- **Extra keys:** reproduce the user's Termux control reference as two rows: ESC, /, -, HOME, Up, END, PGUP; then TAB, CTRL, ALT, Left, Down, Right, PGDN. Position the strip above the software keyboard in the terminal workspace. Ctrl/Alt show active state and modify the next key. Maintain focus and IME visibility on taps; encode keys for the terminal's current mode. Neither labels nor shell command strings substitute for control-key events.
- **Foreground input and synchronized navigation:** user input keeps reaching a running foreground program. Only automatic explorer directory requests queue until a shell-managed safe boundary acknowledges the change and actual cwd. Never force a boundary by injecting newline, `cd`, or Ctrl+C. Silence, an apparent prompt, OSC 7, or process-group inspection alone is insufficient. Failed changes keep the last confirmed shared location. Quote paths as data and do not claim synchronization when integration fails.
- **Unavailable terminal:** grey out and disable Terminal where a real shell cannot serve the selected location, including document providers, SMB/WebDAV, archive members, rejected PTY/shell requests, and unmapped/SFTP-only servers. Make the reason discoverable. Provide no backend command mode, fabricated mount, or unrelated local shell. Switching to an unavailable tab must not show a stale active interpreter or silently kill another session.
- **Terminal recovery/privacy:** reattach surviving sessions; after actual local-process death restore context with a replacement shell and never replay arbitrary commands. Offer optional server-installed tmux reattachment without automatic server software installation or reboot-survival promises. History/transcript persistence is opt-in and encrypted. Hidden/password input must not be echoed or captured by app-generated key logging or command history.
- **Persistence/networking/distribution:** preserve tabs/history/bookmarks/settings/drafts/job receipts with clear controls. No telemetry or unrelated networking. Keep a stable signing identity and secrets outside Git; include applicable third-party notices and honor exact component licensing. Private source hosting does not authorize copying an entire differently licensed application. Provide a signed APK, checksum, and clear validation results.

## Testing Decisions

- The user already accepted the proposed seam: prefer one shared application-facing storage/operation contract, exercised across local, document-provider, SFTP, SMB, and WebDAV fixtures, with Android UI scenarios for the selected user interactions. Add process/PTY tests at the real external OS boundary because mocked command execution cannot establish terminal behavior.
- Test observable results: entries and raw/formatted values, actual bytes and metadata after operations, exact addresses and capability errors, conflict/recovery outcomes, saved files/drafts, terminal input/output, and UI focus. Do not test private implementation structure or duplicate behavior with low-value helper tests.
- Extend the [app tests](../../app/src/test/), [terminal tests](../../terminal/src/test/) and [controlled protocol fixtures](../../test-fixtures/protocols/README.md). Existing HTML examples are design evidence, not storage, shell, or device-validation prior art. Build fixture providers and controlled protocol servers so unsupported capabilities, rejected authentication, and interruption can be exercised deterministically.
- Cover hidden/long/unusual names, symlinks and cycles, unknown/synthetic metadata, grants/revocation, Storage Scopes-compatible restrictions, disconnected providers, safe archive boundaries, unsupported writes, and same-named objects that change during a job. Verify directories/files grouping and raw-value sorting with rounded displays.
- Cover cross-backend move read-back verification and source-change retention; crash/restart at copy, verification, publication, and deletion boundaries; partial-output revalidation; no-offset-resume fallback; paused versus running recovery; retained per-item results; and explicit conflict choices.
- Cover code/config editing, encodings/BOM/newlines, malformed format strings, external modifications, interrupted and non-atomic saves, recovery drafts, binary read-only behavior, oversized files, long lines, and cache/download decisions.
- Real local terminal acceptance includes `test -t` on standard descriptors, usable controlling terminal, persistent shell state, job control, shell completion/history, control keys, raw-mode input, echo-disabled input, foreground interaction, and resize/redraw. SSH tests must separately exercise PTY/shell rejection, SFTP-only service, mapping failure, live session data, and optional tmux reattachment.
- Exercise every extra key and modifier through a real terminal program, including Ctrl+C/D/Z/L, Alt combinations, arrows, Home/End, Tab, PageUp/PageDown, normal/application cursor modes, software/hardware keyboards, composition/paste, and keyboard/rotation resizing. Verify a foreground program remains interactive while explorer navigation is pending and that no automatic command injection occurs.
- Android UI acceptance covers path-first clickable navigation, `..` boundaries, drawer tab state, wrapping lists without horizontal table scrolling at 360-pixel phone width, bottom navigation, disabled unavailable terminals, multiple visible directories, view presets, accessibility, and keyboard focus. Test the actual application rather than treating the HTML prototype as implementation.
- Performance scenarios include at least 10,000 directory entries, long paths, files larger than 4 GiB where supported, streaming text viewing, large lines, cancellation, and concurrent external edits. Measure budgets and keep blocking work off the UI thread; unsupported filesystem limits must produce accurate errors.
- The user authorized the shared non-GrapheneOS Android phone as sufficient initial device acceptance. Follow the [device testing rules](../../AGENTS.md) for every phone operation, including read-only checks. Release before waiting for user input. Tests use controlled fixtures rather than destructive operations on the user's files. Record the APK identity, scenarios and results. Report tested device/OS and actual checks without claiming GrapheneOS testing; the user will perform that testing personally.

## Out of Scope

- Root/Shizuku support, bypassing GrapheneOS/Android storage protections, or promises of universal filesystem visibility.
- Backend command mode, fake shell execution, fabricated provider filesystem paths, and unrelated local-shell fallbacks.
- A packaged Linux distribution, package manager, arbitrary compiler/runtime bundle, or guaranteed availability of every desktop terminal program.
- RAR, multipart archives, direct modification of existing archives, encrypted 7z creation, and automatic recursive archive search/extraction.
- Hex/binary editing, unrestricted editing of arbitrarily large files, bundled media/PDF playback, bulk offline synchronization, trash/recycle support, and rollback of already completed job items.
- Additional unrequested remote protocols/authentication schemes, store distribution, public source publishing, telemetry, and unrelated background network activity.
- Guaranteed resurrection of killed local commands, automatic replay of shell commands, or guaranteed remote-process survival across server reboot.
- Automated GrapheneOS certification as an initial release gate; the shared Android phone is the agreed initial device test target.

## Further Notes

- This specification synthesizes the six functionality interview rounds and the subsequent Atlas/Wrap selections and live-terminal/Termux-control corrections. Later user corrections take precedence over historical prototype behavior and the superseded backend-command decision.
- The shared glossary, accepted ADRs, source-linked platform research, selected Wrap prototype, and user-supplied Termux screenshot provide context. The screenshot is an interaction reference; it is not permission to bundle the Termux application or replace the user's software keyboard.
- The native implementation must prove PTY/device behavior. Browser prototypes remain explicitly simulated, even when direct input and extra keys are demonstrated interactively.
- Keep the repository and initial distribution private under `muntedcrocodile/filexplorer`. Deliver the complete agreed scope; do not silently substitute a mock backend, disabled promised feature, or smaller feature set for an unimplemented requirement.
