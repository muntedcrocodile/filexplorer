# Agreed FileXplorer functionality

The [architecture decisions](adr/README.md) record the main technical choices behind these requirements.
The [v1 specification](specifications/filexplorer-v1.md#implementation-status)
tracks differences between the agreement and the [ADR-0012 rebuild](adr/0012-rebuild-the-application-layer.md).
Full implementation and device acceptance remain open.

## Product and access

- A technical Android file explorer for official unrooted GrapheneOS, distributed as a signed APK for sideloading.
- Request all-files access, respect Storage Scopes and actual filesystem permissions, and surface access limitations. Root/Shizuku support is deferred.
- Browse local/attached storage, SFTP, SMB 3, HTTPS WebDAV, and Android document providers.
- Show complete exact location identity: the absolute navigation path for local locations, resolved symlink path separately, endpoint/share-qualified server path for remote locations, clearly labeled exact document URI for providers, and archive container plus member path for archive entries. No fabricated filesystem paths.

## Tabs and listings

- Independent open directory contexts are **tabs**, each owning both an explorer view and a terminal, with a shared current location, navigation history, and selection.
- Directory changes in either the terminal or explorer change the current directory for both. Explorer requests wait at the last confirmed shared location until shell integration acknowledges a safe boundary. Show pending navigation, never interrupt work automatically, offer interruption only as an explicit user action, and leave both views unchanged if the change fails. Shell reports update the explorer; unrelated child-process cwd does not redefine the parent shell's cwd.
- Support multiple tabs, bookmarks, explicit refresh, and more than one visible directory. Use the selected [Wrap layout](ui-examples/wrap-terminal/index.html).
- Browse in list view by default; each tab can switch to the thumbnail grid below. In both views hidden entries are included, `.` is omitted, and `..` is an explicit parent-navigation entry. The first design review introduced `..` in place of the back button, superseding the earlier decision to omit both dot entries.
- Keep tabs, navigation history, bookmarks, settings, recovery drafts and job receipts on the device, with clear controls.
- Show control characters in names in a reversible escaped form. Operations and copied addresses use the original name.
- Expose `ls -al` information: file type/mode, link count, owner/group, exact byte size, modification time, symbolic-link targets, and block totals where supplied by the backend.
- Resolve owner/group names where possible while making numeric IDs available. Identify missing and synthetic metadata rather than inventing values or implying universal POSIX support.
- An SFTP or SMB folder can be listed up to 200,000 entries, or 32 MB of names, paths and link targets (about 16 million characters outside ASCII). A larger one shows an error instead of part of its contents, and cannot be searched, copied, moved, deleted or compressed as a whole. Its subfolders still open through a bookmark or as a connection's start folder.
- Inspect inode, device, allocated blocks, and timestamps where available. Offer chmod, chown, symbolic-link creation, and hard-link creation only where supported and authorized.
- Each listing column has a clickable header that sorts ascending/descending by that column.
- One Settings page holds all settings in groups that open and close: View, Editor, Copy and move, Cache, Remote, About and Storage access. Only View is open after a fresh start. Storage access has all-files access, adding a document folder, and the granted folders with their revocation.
- View settings configure included fields and listing behavior, including size format, timezone, timestamp format, and grouping/sorting. Persist global defaults, per-tab overrides, and named saved view presets, with reset/inherit controls. View mode (list or grid) is a per-tab override: the default is list, reset returns to list, and presets do not carry it. Sorting uses underlying values rather than formatted strings, and optional column choices never remove the exact location address.
- Default size format: decimal kB/MB/GB at two significant figures. Allow binary KiB/MiB/GiB and exact bytes; properties retain exact bytes. For example, 1,500,000 bytes displays as 1.5 MB by default, but sorts by 1,500,000.
- Default timestamp format: `%d/%m/%Y - %H:%M:%S`, converted to local time. Allow calendar time in UTC, validated custom strftime strings, presets that assign a format string, a sample output, and a generator link. Unsupported or invalid format codes produce a clear error rather than being silently reinterpreted. Unix epoch output is not required.
- Sorting supports all entries together or directories/files separately, with either group first. Default: sort groups separately with directories first.

## Selected UI direction and requested refinements

The current explorer shows a toolbar with Back and Forward before the path.
The agreed layout below still calls for the path first and no Back button.

- The [Wrap prototype](ui-examples/wrap-terminal/README.md) is the selected UI direction, including its dark/green colours.
- Prioritize information density: reduce row spacing and compact column content/widths so the list fits without horizontal table scrolling.
- The first content at the very top of the app is the exact full location path/address. Each path segment is a clickable navigation control; endpoint/provider identity must stay truthful and complete.
- Remove the back button; use the `..` list entry for parent navigation instead.
- Use bottom navigation with Tabs as the far-left button, opening a left-side drawer containing all tabs. Do not use a persistent top tab strip.
- The drawer has one list: Places, Bookmarks, then Tabs, with New tab last. Each tab is in it once: under the first place, otherwise the first bookmark, with exactly its location, otherwise under Tabs. The headings Places and Bookmarks open and close, and a closed one says how many tabs it hides. The list opens with the active tab in view. If a closed heading or list hides that tab, it stays closed, comes into view and says that the active tab is inside.
- A tap on a place or bookmark opens a tab there, goes to its only tab, or opens and closes the list of its tabs if it has several. Its plus button adds a tab. Holding it opens a menu, which is also available as accessibility actions: show beside the active tab, info, connection settings (servers), use the current connection (a bookmark whose saved address no longer fits), and remove (bookmarks).
- Holding a tab shows it beside the active one. "Split view" is also in the folder's three-dots menu.
- With enlarged text in a low window or pane, the header (address, status and sort row) scrolls away with the files. Text at 200 % is not supported and may not fit.
- Reduce other top chrome so directory contents get substantially more vertical space. Use Wrap's compact layout with fuller metadata values on wrapping lines.
- The terminal is a directly typed live shell surface, with no separate command field or Send button. If a real shell is unavailable for the selected location, grey out and disable Terminal.
- The Wrap prototype, with its direct terminal and extra keys, is the approved template for the native implementation. Preserve its structure and interaction.

## Grid view and thumbnails

The grid design was approved on 2026-12-21. Its values are fixed, not user settings. ADR-0020 records the thumbnail cache and remote fetch policy.

- A path-bar icon immediately after Search switches the current tab between list and grid.
- The grid has 4 columns with 2 dp gaps and square tiles. Photos and video frames crop to fill; folders show the folder glyph.
- Names sit below the tile in up to 2 lines at 10 sp, middle-truncated with the extension kept, followed by size · date for files and the date alone for folders. Symlinks keep the list's warning colour and show their target instead.
- Hold starts selection, then taps toggle; hold-and-drag extends the selection with edge autoscroll. Checkboxes show only while selecting. The bar below the files, a ⋮ details button on each tile and a full-width `..` work as in the list. TalkBack actions cover select, open and details without dragging.
- List rows show a small thumbnail in place of the type glyph.
- Thumbnails come from local images, video frames, PDF first pages, APK icons, text heads and audio art; document providers' own thumbnails with a local fallback; and remote images, video and PDFs up to 25 MB (always on, every read capped at 25 MB; the implementation uses 25 MiB, 26,214,400 bytes). Archive members show icons.
- Remote fetches run at most 2 at once and jobs always come first. They use separate prompt-free sessions bound to the connection's exact identity, never ask for credentials, host keys or consent, and make no further login attempt after an authentication refusal until the credentials or endpoint change.
- Thumbnails decode within a pixel budget, without hardware bitmaps, and load only for visible items. Failed thumbnails show "!" and retry on Refresh; the status line counts loading and failed ones.
- Thumbnails stay in bounded app-private memory and disk caches (64 MiB on disk) with hashed names. Clear cache in Settings wipes them; deleting or re-pointing a connection wipes its thumbnails.

## Operations and search

The [ADR-0012 rebuild](adr/0012-rebuild-the-application-layer.md) retired the
separate observed-path, SFTP path-resolution and WebDAV parent-time modes
(ADRs 0008, 0009 and 0011). ADR-0012 was accepted on 2026-12-21, so
those modes are not required. The direct backends must still
meet the agreed safety requirements below, with identity binding and re-checks
as refined by [ADR-0018](adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md). See [outstanding gaps](specifications/filexplorer-v1.md#implementation-status).

- Multiple selection, copy, move, rename, confirmed permanent deletion, file/directory creation, checksums, opening, and sharing.
- Queue inspectable jobs with progress, cancellation, recorded failures, and exact reporting of completed/partial work.
- Resolve conflicts explicitly with replace (merge for two directories), skip, or keep both, or decide later: the job keeps waiting and Jobs in the bottom bar asks again. Never silently replace an existing file.
- Cross-backend moves read back the destination and compare SHA-256 before deleting source items. Retain the source on mismatch or if it changed during copying. Ordinary copies check completion and byte count, with optional hash verification.
- One bar below the files, the same for list and grid, is always visible: Selection n, Copy, Cut, Paste, Delete, More, Info. The first shows text, the others icons with spoken names. One row is 24 dp high at the normal text size and grows with larger text (200 % is not supported and may not fit); a second row appears only when one is too narrow. A button that can't be used is grey, does nothing, and is announced as disabled. With two folders on screen the bar belongs to the active one, and touching a folder makes it active without moving it.
- Copy and Cut note the selection and clear it, without a dialog. Cut items look faded until they are pasted. Items inside an archive can only be copied.
- A line above the bar names what waits, and why it can't be pasted into the folder on screen. After the first paste a number on Paste takes its place. Tapping the line or holding Paste, also while it is grey, opens the list, with the three copy and move settings for these items only and a way to cancel. For TalkBack both are also actions of Paste. Back clears a selection but never the waiting items.
- Paste starts one job for the folder on screen. If items were changed, are gone, or can't be read, it names them with the reason and asks once. Items that can't be read are left out, and after Cut they stay where they are. If no job could be started, it says why and the items still wait.
- Selection n lists what is selected, with checkboxes and Deselect all. Info opens the details of exactly one item. More has the other actions, Extract first inside an archive, and Select all also when nothing is selected.
- Settings hold what a copy or move starts with: keep modification times where supported (on), keep permissions where possible (on), and verify copies by SHA-256 read-back (off). A move always verifies what it copies.
- Attempt to preserve modification time and POSIX mode where supported, report metadata losses, and do not change ownership automatically. Offer SHA-256 and SHA-512 checksum actions.
- Jobs have durable per-item checkpoints and phase journals, pause/resume controls, and automatic recovery of previously running work after restart, reboot, or network loss when Android permits execution and credentials are available.
- Revalidate the source, destination, and retained bytes before recovering; resume at verified offsets where supported ([not implemented yet](specifications/filexplorer-v1.md#implementation-status)), otherwise restart only the unfinished item. Completed items remain complete and paused jobs remain paused.
- Reconcile verification, publication, and source-deletion phases after crashes. Stop for changed files, new conflicts, or ambiguous outcomes; automatic move-source deletion retains its required identity, verification and durability checks. Trash and rollback of already completed items remain outside the accepted scope.
- Bind operations to identity wherever the backend gives evidence (inode or file ID, ETag, endpoint identity). Otherwise act on the chosen address after the strongest available re-check (type, size, modification time or ETag) immediately before the effect. Never silently overwrite. On SFTP, refuse known symlinks and non-regular files at the pre-check and disclose that a path component can change between the re-check and the open. Use every available check, never invent identity/durability or silently downgrade after a failed strong check. Moves retain their sources when required durability proof is missing; unknown outcomes are not replayed.
- Some SFTP servers replace an existing file even when asked not to. FileXplorer tries this on each server with its own empty files. Where the server cannot guarantee that a new name is free, a move from a server or document provider copies the file, keeps the source and says why. Where the server refuses nothing, as `rclone serve sftp` does, FileXplorer does not create, copy, save or rename files on it, and says that no file was changed ([ADR-0013](adr/0013-publish-siblings-without-overwriting.md#sftp-servers-and-occupied-names)).
- Preserve symbolic links as links during recursive copies rather than following them; fail explicitly when the destination cannot represent them. Normally copy hard-linked files independently unless explicitly creating a hard link.
- Search recursively by filename, including hidden entries, with literal/glob/regex matching, metadata filters, optional text-content search, cancellation, streamed results, and complete location addresses. Do not follow links or recursively search archive contents by default; disclose remote-content download costs. Inside an open archive, content search cannot read encrypted files. Extract them and search the copies, or use Find for a file that is small enough to open in the editor.
- Say which places a search could not read, and how many files were searched only in their first 8 MiB. List the first 5,000 matches and count the rest.
- Keep each tab's last search, in memory only, until a new search in that tab, the tab closes or its connection changes. Across all tabs, drop the oldest searches once they hold more than 10,000 matches.

## Archives

- Browse and extract ZIP, 7z, TAR, TAR.GZ, TAR.XZ, and TAR.BZ2.
- Create ZIP, TAR, TAR.GZ, and TAR.XZ (not TAR.BZ2), read/write encrypted ZIP, and extract encrypted 7z.
- Explicitly account for temporary downloads needed for remote/seek-dependent archive access.
- Reject archive paths escaping the destination, including escapes through links. Do not create device/socket/FIFO entries. Count each omitted entry as a failure unless the user chose to skip a conflict. A job with failures ends as completed with problems. List up to 400 failures and 97 chosen skips by name and count the rest in the summary. Extract a hard link as a copy of the file where the destination cannot link. Enforce configurable expansion/count limits. Nested archives may be opened explicitly without automatic recursive extraction.
- RAR, multipart archives, direct modification of existing archives, and encrypted 7z creation are outside the agreed v1 scope.

## Editor

- Code/config editor with line numbers, syntax highlighting, literal/regex find and replace, go-to-line, undo/redo, encoding/newline controls, and explicit Save.
- Edit local, provider-backed, and remote files; preserve encoding/newlines, retain recovery drafts, detect external changes, and never silently overwrite newer external edits.
- Stage replacement and use atomic replacement where supported. Explicitly disclose backend limitations when saving cannot be atomic.
- Binary files are read-only. The edit limit starts at 16 MiB and can be changed in Settings. Larger text files open in a read-only viewer. Smaller files can also open read-only if memory is limited, a line is too long or there are too many lines.
- Default to UTF-8; support UTF-16/BOM and a legacy-encoding selector. Preserve BOM, encoding, and newline style without automatic lossy decoding or normalization.

## Terminal

The [current terminal](../terminal/README.md) supports local directory synchronization
and SSH PTY sessions. The [synchronized SSH helper](adr/0010-use-an-explicit-ssh-helper-with-a-real-inner-pty.md)
and encrypted history/transcripts remain outstanding.

- A real interactive packaged FOSS fish shell, in Android or in a small packaged Linux system, with native synchronization integration, connected to a PTY and terminal emulator, plus PTY-backed interactive SSH shell sessions. Each tab retains its own session; do not implement the terminal as repeated one-command execution or a command-and-send form.
- Deliver keystrokes, input-method composition, paste, control characters, cursor/navigation keys, and resize events to the live terminal session. Support terminal output/escape sequences, scrollback, password entry without forced echo, and interaction with foreground terminal programs.
- Follow the Termux key layout with a compact two-row extra-key strip above the software keyboard: first row ESC, /, -, HOME, Up, END, PGUP; second row TAB, CTRL, ALT, Left, Down, Right, PGDN. Keep it inside the terminal workspace and usable while foreground programs run. Ctrl/Alt are stateful modifiers with visible active state and next-key behavior; all keys use the terminal's mode-aware input encoding rather than textual command substitution.
- If the window is wider than high and the open keyboard leaves less than 240 dp of height, put the extra keys beside the text instead: two rows of five keys, 48 dp wide, on the right or, by a setting, on the left. On the right: ESC, CTRL, ALT, Up, •••; then TAB, `>_`, Left, Down, Right. On the left: •••, Up, ESC, CTRL, ALT; then Left, Down, Right, TAB, `>_`. ••• exchanges ESC, TAB, Up, Down, Left and Right for /, -, PGUP, PGDN, HOME and END. A terminal without a choice of shells leaves the place of `>_` empty. Keep the keys out of the system's Back area. Use the strip if two rows of keys at least as high as those of the strip, or 40 characters of text beside them, do not fit. One row of the strip then stays even above a single line of large text.
- If the window is wider than high, lay the terminal out for where the keyboard will stop, so that the shell gets one new size per change.
- User input continues to reach running foreground programs. Only explorer-originated automatic directory requests wait for a safe shell boundary; do not freeze ordinary terminal input while a command runs.
- On a hardware keyboard, Ctrl+Shift+1 to 5 open the five bottom-bar items from left to right, on every page, exactly as a tap would. A program in the terminal does not receive these five combinations. They do nothing where the bar cannot be tapped, such as behind the editor, search, a dialog or the open tabs drawer. The number pad does not count. Android's keyboard shortcut list shows them.
- Support ordinary shell features available in the chosen genuine shell, including pipes, redirection, scripts, history/completion, job control, and interactive programs. A terminal emulator does not itself supply extra command binaries.
- Local sessions start in the active accessible filesystem directory when applicable. A remote URL or document URI is not a local working directory.
- Local processes use FileXplorer's actual app identity and permissions; SSH uses the authenticated server identity. Terminal commands run directly with those privileges: file-job conflict checks and confirmations do not cover them, and they cannot be undone from the app.
- A small Alpine Linux with its package manager runs in the terminal without root, see [ADR-0029](adr/0029-package-fish-atuin-and-a-small-linux.md). A full desktop Linux is deferred.
- Use the packaged FOSS fish shell under the Android app identity for local locations, with an immutable installer-managed executable and applicable source/notices. Use SSH for SFTP locations when shell access is separately allowed and the filesystem path mapping is valid. In Android it supplies only a shell and Android's own commands. Programs are installed only inside the Linux system. The app itself does not download executables or silently substitute an unrelated shell.
- Where a real local/SSH shell is unavailable or cannot represent the location faithfully—including ordinary SMB/WebDAV/document/archive locations and SFTP-only servers—grey out and disable Terminal and make the reason discoverable. Explorer operations remain available according to backend capabilities. Do not provide a substitute command interpreter, fabricated mount, or unrelated local shell for that location.
- Each tab pairs its terminal with the explorer and synchronizes the current location in both directions under the confirmed-boundary rules above.
- Closing a tab ends its shells. Ask first while one of them is running; a tab without a running shell closes at once.
- Retain and reattach still-live sessions across UI restarts while Android permits. Restore each tab's location and offer encrypted, opt-in shell history/transcript persistence, separate from diagnostics because terminal content may contain sensitive data.
- If a local shell process dies, create a replacement shell without replaying arbitrary commands. Optionally reattach server-side tmux sessions over SSH when installed and permitted; do not install remote software automatically or claim survival of a server reboot.

## Opening and temporary storage

- Use the internal text viewer/editor and external Android apps for non-text formats via temporary URI grants.
- Stage remote/archive/provider content when local bytes are needed, provide a clearable configurable cache, and obtain consent before large downloads. Measure and tune cache thresholds.
- Delete a copy taken out of an encrypted archive when no tab, reader, job or noted item uses it, and leftovers at the next start. Delete the copies of a connection's archives with the connection. Clear the local shells' temporary folders only while none of their programs runs, and never through a link.
- Bulk offline synchronization and a bundled media/PDF player are outside v1.

## Remote trust and privacy

- SFTP password and passphrase-protected key authentication with verified host keys.
- SMB username/password/domain with signing and encryption where supported.
- HTTPS WebDAV credentials using normal TLS validation and explicitly trusted private CAs. A refused certificate gets a message that says why (expired, not valid yet, other address, unknown authority, signed by itself, or missing from the public logs that Android requires) and what to do. There is no way to go on without a valid one.
- Opening or testing a connection can be cancelled at any time: its sockets are closed, a late result is dropped, and nothing is saved after the cancel. Leaving the connection editor with unsaved changes asks first.
- On Android 17 and later, ask for local network access only right after a tap that needs it: opening or testing a connection in Connections, its bookmark, Retry in its tab, or Resume on a job that waits for it. The last three ask only if the address is on the network that the phone uses at that moment. Restored tabs, running jobs and terminals never ask: they explain what is missing. A job of any kind pauses at the blocked connection, before it sends anything there, and goes on from that point after Resume. If the app ended meanwhile, it goes on from its last saved step as after any restart. An extraction that was still copying the archive into the app can't: each approval is for one copy, so the job says to cancel it and start a new extraction. Thumbnails never ask either, and show only the mark for a failed thumbnail.
- Optional encrypted credential saving. No secrets in exported location addresses or logs.
- No telemetry or unrelated background networking. Other authentication mechanisms are outside v1.

## Compatibility and verification

- Native Android application without Google Play dependencies; Android 15+ ARM64 baseline, hardware-keyboard support, and accessibility support. Text at 200 % is not supported and may not fit.
- Verify app-visible storage/job behavior through a shared application-facing contract against local, document-provider, SFTP, SMB, and WebDAV fixtures, plus Android UI tests.
- Cover 10,000-entry directories (list and grid), long paths, files over 4 GiB, interruption, concurrent external edits, and large-file viewing; keep blocking work off the UI thread. Do not load a whole huge file or directory in work the UI waits for, and set performance budgets from measurements.
- Follow the [device testing rules](../AGENTS.md#device-testing) when testing on a phone.
- Successful verification on one Android phone that does not run GrapheneOS is sufficient for initial delivery. Testing on GrapheneOS is separate. It is not a condition of the first release and must not be claimed.
- Keep a stable APK signing identity, with the private key outside Git.
- Grid and thumbnail acceptance covers the per-tab toggle across restart, the 4-column grid at 360 dp, each thumbnail kind including SAF and remote sources during a running transfer, selection gestures, a TalkBack pass, and cache wiping.
- Terminal acceptance covers real PTY input/output and resize, control keys, password echo behavior, a foreground interactive program, and directory synchronization while work is running; a simulated browser command form does not satisfy these tests.
- Verify every on-screen extra key against a real terminal program, including Ctrl+C, Ctrl+D, Ctrl+Z, Ctrl+L, Alt combinations, Tab completion, Home/End, arrows, and PageUp/PageDown. Tapping an extra key must preserve terminal focus and keep the software keyboard/session active.
