# Full device acceptance

Every check needed to accept the completed app on a real phone. It follows the
[v1 specification](../specifications/filexplorer-v1.md), and adds checks that belong
to single changes. Run it with the [device procedure](procedure.md), after the
[smoke test](smoke-test-build.md) passes. Split it into several short sessions, one or two
sections each.

| Group | Scenarios | Needs |
|---|---|---|
| Local (L) | 118 | The local fixtures |
| Remote (R) | 50 | The remote fixture route |
| Moving data, updates, recovery and lifetime (U) | 22 | The local fixtures; the route for two rows |

IDs are never reused. A new scenario gets the next free number, so the tables aren't always in
order.

The plan matches the screens of FileXplorer 1.0.0. It is a plan, not a record: it doesn't say which
scenarios have run, or how they ended. Keep results outside the repository until they are cleaned.

## Fixture requirements

- **Local tree** at `<fixture-root>` (`/sdcard/FileXplorerFixtures/`), built from
  [test-fixtures/device](../../test-fixtures/device/README.md) and checked against its manifest.
  File names in this plan refer to that tree. Change files only in `<fixture-root>/test-work/`.
- **Made on the phone** with adb in `test-work/`: 3,000 and 10,000 small files; text over 16 MiB;
  CRLF, Latin-1, UTF-16, BOM and mixed-newline text; a file with one very long line; a binary
  file; a plain TAR; a file over 4 GiB if space allows; the filler for low-storage checks.
- **Made in the app's terminal** in `$HOME/phone-test`, because shared storage can't hold them:
  links, FIFOs, names with control characters or invalid UTF-8, read-only folders. Delete
  `$HOME/phone-test` at the end.
- **The test APK** itself, for the APK thumbnail.
- **Remote servers** from [test-fixtures/protocols](../../test-fixtures/protocols/README.md),
  reached through the [remote fixture route](procedure.md#remote-fixture-route) on
  `FX_PORT_SSH`, `FX_PORT_SFTP`, `FX_PORT_SMB`, `FX_PORT_WEBDAV`, `FX_PORT_SFTPGO` and `FX_PORT_RCLONE`.
- **Not available yet.** Rows marked "Fixture gap" can't run fully until these exist: HEIC, AVIF
  and BMP images; MP4, MKV, MOV and 3GP video; audio with cover art; an encrypted and an empty
  PDF; an encrypted 7z; hostile archives; and SSH or WebDAV servers with tmux, one-time codes, a
  forced password change, `MaxAuthTries 1`, or no folder ETags. Run the part that the available
  fixtures allow and list the rest as not run.

## How to read the tables

- **Source:** "US" is a user story number in the specification. "Dec" and "Testing" are its
  implementation and testing decisions. An ADR is a [decision record](../adr/). "Regression" is a
  check that belongs to a single change, and that no user story names.
- **Needs:**
  - "Approval": the row changes a setting of the phone or the app. Whoever runs the session has to
    approve it. Record the old value first and restore it afterwards, as in
    [Changes that need approval first](procedure.md#changes-that-need-approval-first).
  - "Owner": only the phone's owner can provide or allow it.
  - "Uninstall": the row uninstalls the app. Make the
    [data copy](procedure.md#copy-the-apps-data-first) first.
- **Evidence for every row:** a screenshot of the result, the job result if there is one, and
  sizes and hashes from adb for files that changed. Capture the log for each section and run
  `crash-scan.sh`. A crash or ANR is always a FAIL.
- **Data loss:** in any row about files, a file whose contents disappear is the most important
  thing to report. Stop, change nothing and save the hashes from both sides.
- **Result:** pass, fail, unclear or not run.

Rows to plan ahead for:

- Rows that need the phone owner's approval: L73, L83, L84, U22.
- Rows that need approval: L04, L22, L28, L82, L93, L107, R27, R28, U11, U12,
  U13, U14, U15, U17, U18.
- Rows with a fixture gap: L23, L57, L58, R10, R19, R28, R32, R36, R39.
- Rows that uninstall the app: L109, U24.
- Row that needs a server on the local network: R50.

## Local

### Launch, location and tabs

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L01 | Cold-launch from the launcher after a force-stop. | The workspace loads with no crash. No Google Play prompt or dependency. | US 1, 2; Dec: Application shape |  |  |
| L02 | Open `Workspace/deep` down to `level-8`. Tap a middle path segment. Use **Go to local path…** and **Copy address**. | The full exact path is shown and wraps. Each segment opens its folder. The copied address is exact. | US 3, 4; Dec: Location identity |  |  |
| L03 | Tap `..` up to `/storage/emulated/0`, then higher. Open `/`, `/system/bin` and `/data`. | `..` stops at the root. A folder Android won't list shows an access error, never an empty folder. The readable parts still open. | US 5, 25; Dec: Storage access |  |  |
| L04 | List `Documents` and `Unusual names` at normal width and at 360 dp. | Rows wrap, nothing needs sideways scrolling, and the 250-byte name can be read in full in Details. | US 6, 73; Testing: UI | Approval |  |
| L05 | Look at every page and dialog, including disabled buttons and warnings. | Ledger dark and green colours. Every label is readable, with no black-on-dark text and no clipping. | US 7, 8; Dec: Selected interface |  |  |
| L06 | Open three tabs. Give each its own folder, history, selection and view override. Switch between them in the **Tabs** list, then close one. | Each tab keeps its own state. The list opens from the far-left **Tabs** button. Closing a tab leaves the others alone. | US 9, 10 |  |  |
| L07 | Open split view with two folders. Close the partner tab. Then hold a place or bookmark in the **Tabs** list and choose **Show beside the active tab**. | Two folders are visible. The same tab is never shown twice, and the active pane is marked. | US 11; Dec: Navigation model |  |  |
| L08 | In split view, select a file in the pane that wasn't active and tap **Copy**. Tap the other pane, then **Paste**. | The file is copied into the folder of the pane in which you tapped **Paste**. No question about the destination comes. | US 11 |  |  |
| L09 | Add and remove a bookmark. Change a folder through adb, then tap **Refresh**. | The bookmark works, and Refresh shows the change. | US 11 |  |  |
| L10 | Use the system Back button on Jobs, in Settings, with a dialog open, with a selection, in a subfolder and at the start of the tab's history. | Jobs and Settings return to Explore. A dialog or selection closes first. Then Back follows the tab's history and finally closes the app. | Regression |  |  |

### Listing details and view settings

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L11 | List `Unusual names`, then turn hidden entries off and on. | `.hidden note.txt` shows by default. There is never a `.` entry. | US 12 |  |  |
| L12 | Compare rows and Details with `ls -lan` and `stat` for a file and a folder. | Type, mode, links, owner, group, size, time, inode, device and blocks match. Unknown values are shown as unknown, not 0, and numeric IDs are kept. | US 13, 14, 15, 16; Dec: Metadata |  |  |
| L13 | In the app's terminal, in `$HOME/phone-test`: make a link to a file, a broken link and a link to its own folder. List them. | Each link shows its target. The broken link is marked and the loop isn't followed. | US 13, 42 |  |  |
| L14 | Open, rename and copy each file in a copy of `Unusual names`. In `$HOME/phone-test`, also use a name that contains a newline. | Each action hits exactly the chosen file. Control characters are shown in a safe form. | US 17 |  |  |
| L15 | Sort by every column in both directions. Include two files whose rounded sizes look equal. | The order uses exact values and matches `ls`. | US 18, 21; Dec: Sorting |  |  |
| L16 | Switch between directories first, files first and mixed. | The order follows the setting. | US 19 |  |  |
| L17 | Switch between decimal, binary and exact sizes, and between local time and UTC. | The values are right for a known file. Sizes use two significant figures by default. | US 20, 22 |  |  |
| L18 | Try each time preset, a custom format, an invalid one such as `%Q`, and the reference link. | The sample is right. An invalid format shows an error and the last valid one stays in use. The link opens in a browser. | US 23; Dec: Size/time formatting |  |  |
| L19 | Change a setting for one tab, save a preset, apply it to another tab, then reset. Record and restore the global defaults. | The override affects one tab only. The preset applies fully. Reset goes back to the defaults. | US 24 |  |  |
| L20 | Open and close every group in Settings, and toggle every row. Clear each cache, once with a large staging cache. | Nothing on the page shifts. **Apply format** is readable when disabled. Clear doesn't stall the app. | Regression |  |  |
| L103 | List a folder in `$HOME/phone-test` whose file names decode to the same text. See [Names that look the same](#names-that-look-the-same). Force-stop and relaunch with that tab open. | No crash. The list shows `ok.txt` and one of the others, "partial listing" and "2 entries could not be read". The app starts with that tab open. | US 17 |  |  |
| L107 | Put the phone in light mode. Look at the status bar on every main screen: file list, search, editor, terminal, Tabs, Connections, Jobs and Settings. Repeat after a cold start, with gesture and with 3-button navigation, and when switching the mode while the app is open. | The clock and icons are light and readable on the app's dark background each time. | US 7; Dec: Selected interface | Approval |  |

### Grid and thumbnails

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L21 | Switch one tab to grid, force-stop and relaunch. Then use **Reset tab to defaults** and apply a preset. | The grid is kept for that tab only. Reset returns to list. A preset doesn't change list or grid. | US 75; Dec: Sorting, Grid view |  |  |
| L22 | View `Pictures` and the fixture root in the grid at 360 dp. | 4 square columns with small gaps. Photos fill their tiles. Long names are cut in the middle and keep the extension. Size and date show below. Folders keep the folder icon. | US 76; Dec: Grid view | Approval |  |
| L23 | View images, video, PDF, APK, text and audio with and without cover art, in grid and list. Include CRLF text, an empty file and a binary file named `.txt`. | Each supported file shows its own content, turned the right way up. The rest show an icon. List rows show small thumbnails without shifting. | US 77; Dec: Thumbnails | Fixture gap: HEIC, AVIF, BMP, MP4, MKV, MOV, 3GP, cover art, encrypted and empty PDF |  |
| L24 | Truncate a copied JPEG so that it can't be decoded, then view its folder. Replace it with the good file and tap **Refresh**. | The bad file shows its icon with "!" and is counted in the status line. Refresh loads the good one. | US 77 |  |  |
| L25 | In `$HOME/phone-test`, list many pictures in the grid. Before some scroll into view, use the terminal to replace them with a FIFO, a link and a link to `/dev/zero`. | These tiles show an icon. The app doesn't hang or use up memory. | Regression |  |  |
| L26 | Hold a tile, then tap others. Hold and drag forward, back past the start, and to the edge. Use ⋮ and each action in the selection bar. | Taps toggle. The drag selects one continuous range and scrolls at the edge. ⋮ opens Details, and all actions work on the right files. | US 76; Dec: Grid view |  |  |
| L27 | In the grid: use `..`, reach the root, open an encrypted archive, an empty folder and an unreadable one. Reveal a search result. Open a folder and go back. | All states show at full width. Reveal lands on the right tile. Scroll positions return, separately for list and grid. | US 5, 76 |  |  |
| L28 | With TalkBack on, move through the grid and the list. Use the Select, Open and Details actions. | Name, type, selected state and position are read. All three actions work. List thumbnails stay silent. | US 73; Dec: Grid view | Approval |  |
| L29 | Create 10,000 small files in `test-work/many`, plus a folder of 10,000 picture copies if space allows. Scroll both in list and grid. | Listing and scrolling stay smooth, with no crash or out-of-memory error. Record load time, `dumpsys gfxinfo` and `dumpsys meminfo`. | US 73; Testing: Performance |  |  |
| L30 | View pictures, relaunch and view them again. In the app's terminal run `ls -ln` and `du` on `$HOME/../../cache/thumbs`. Then tap **Clear** for thumbnails. | They return quickly after the relaunch. The folder holds only hashed names and stays under 64 MiB. Clear brings the size to about 0. | US 79; Dec: Thumbnail caches; ADR-0020 |  |  |

### File operations and jobs

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L31 | Create a folder and an empty file, rename both, then try an existing name and a name with `/`. | The listing updates by itself. Bad names are refused with a reason and nothing is overwritten. | US 32, 34 |  |  |
| L32 | Copy a folder onto one with the same file names. Try **Replace**, **Skip**, **Keep both** and **Cancel job**, then **Do this for all conflicts in this job**. | The files on disk match each choice. Nothing is replaced without a choice. | US 34; Dec: Operation contract |  |  |
| L33 | Copy with **Keep modification times**, **Keep permissions** and **Verify copies** on. Repeat with `$HOME/phone-test` as the source and shared storage as the destination. | Hashes match and times are kept. Anything that can't be kept is reported. | US 36; Dec: Transfers and links |  |  |
| L34 | Delete a folder with content. Cancel the first time, confirm the second. | The question names what will be deleted. Cancel changes nothing. Confirm removes only that folder. | US 32; Dec: Operation contract |  |  |
| L35 | Run a long copy and two more jobs. Pause, resume and cancel. Open the results, copy one, remove one job. | Progress moves. A paused job copies nothing. **Cancelling…** shows until the cancel is saved. Results stay until removed. Relaunch never shows a false empty list. | US 33, 41 |  |  |
| L36 | Start two operations that each ask a question at the same time. | Both questions are shown, one after the other, and each answer goes to its own job. | Regression |  |  |
| L37 | Copy the links folder within `$HOME`, then to shared storage. | Links are copied as links. Shared storage can't hold them, so each one is reported by name. | US 42; Dec: Transfers and links |  |  |
| L38 | In `$HOME/phone-test`: change permissions, create a symbolic and a hard link, and try to change the owner. Try the same on shared storage. | Results match `ls -li`, and the listing updates. What isn't allowed fails with a clear reason. | US 43 |  |  |
| L39 | Compute SHA-256 and SHA-512 for one file and for several. | Values equal `sha256sum` and `sha512sum`. The job's item count is right, not "0/1". | US 44 |  |  |
| L40 | Move a folder from `$HOME/phone-test` to shared storage and back. | The copy is read back and compared before the source is deleted. Hashes match. | US 35; ADR-0004 |  |  |
| L41 | Start a long move between the two storages. Change a source file through the terminal after it was copied but before the job ends. | The changed source is kept and reported. The rest completes. | US 35, 36 |  |  |
| L42 | During a long copy, create a file through adb with the name of a file still to be copied. | The app asks or reports a conflict. The new file is never overwritten. | US 34, 40; ADR-0013 |  |  |
| L43 | In `$HOME/phone-test`, make a folder read-only with `chmod 555`. Copy into it, delete from it and move it. | Each fails or is reported per item. No source is lost and no temporary files are left. | Regression |  |  |
| L44 | Create a file over 4 GiB in `test-work` if at least 10 GB is free. Copy it, pause and resume. | Size and hash match. Resume goes on from where it stopped. | US 37; Testing: Performance |  |  |
| L102 | Run one Move with **Replace** that would overwrite files the same job still has to move. See [A Move that overwrites its own later items](#a-move-that-overwrites-its-own-later-items), local layout. | All 24 texts still exist. At least one item says "The file to replace may be …, which this job has not moved yet. Both files were kept." No `.fx-stage-` or `.fx-backup-` file is left. | US 34, 40; ADR-0013 |  |  |
| L111 | Copy a file of about 800 MB onto a small text file of the same name with **Replace**, and tap **Cancel** while it copies. Repeat with Move. Delete the big files afterwards. | The older text and the source are intact both times. Every `.fx-` file that is left is named in a failed item. | US 33, 40; ADR-0013; ADR-0025 |  |  |
| L105 | Copy nine files onto nine others with the same names and different contents. At each question wait 2 s, then [double tap](procedure.md#double-taps): **Skip** with the shortest gap you can reach and with about 100, 200 and 300 ms, then **Replace** with the same four gaps. Answer the ninth with one tap. | Each pair answers exactly one file, and the next question stays open for at least 3 s. Every file's hash matches the answer given. Record whether a second tap reaches the list behind the question. | US 34 |  |  |
| L106 | Double tap in the same way, at about 100, 200 and 300 ms, on **Delete permanently**, on **Discard** in the editor and on **Discard** in Recovery drafts. | Only one answer is taken. The second tap answers no other question. Record whether it reaches the screen behind. | US 32, 52 |  |  |
| L113 | Tap **Copy** for four files. Then, through adb, edit one, put another file of the same size and time in the place of one, and delete one. Tap **Paste** in another folder, choose **Cancel**, then paste again. Repeat with **Cut**. | The app names all three and says what happens to each. Cancel changes nothing, and the files still wait. Then the present versions are pasted, and the deleted file is left out. | ADR-0028 |  |  |
| L114 | Tap **Copy** for one file, delete it through adb, and tap **Paste**. | The app says that the item no longer exists. No job starts, and nothing waits any more. | ADR-0028 |  |  |
| L115 | Tap **Cut** for two files. Force-stop the app and open it again. | Nothing waits to be pasted, and no file moved. | ADR-0028 |  |  |
| L116 | Tap **Copy**, open the list of the waiting items and change an option. Paste, then copy the same file again without changing anything. | The option counts for the first paste only. Settings and the second paste have the default. | ADR-0028 |  |  |
| L117 | Pause a move of a large file and two small ones to a server in the middle of the large one. Turn all-files access off, and **Resume**. | The files that Android hides now fail. Every original is still on the phone. A part that stays on the server is named. | US 35; ADR-0028 |  |  |

### Opening, sharing and search

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L45 | Open an image, the PDF and a WAV file with **Open with…**. Share a file to a second app and check that it arrives. | The other app shows the content through a temporary grant. A share is only a pass when the content arrived. | US 57; Dec: Opening/cache |  |  |
| L46 | Open an archive member in another app, then clear **Copies made for other apps** while it is open. | The other app keeps working or shows a clear error. FileXplorer doesn't crash. | US 58 |  |  |
| L47 | From `<fixture-root>`, search **Containing text** for `eight folders down` with no name. Then repeat with **Match case** and different capitals. Capture the crash buffer straight after. | No crash. The first search finds only `End of the path.txt` in `level-8`. The second finds nothing. **A crash is a FAIL.** | US 45; Dec: Search; smoke test S23 |  |  |
| L48 | From `<fixture-root>`, search with **Glob** for `*.webp`, then for `reading-00?.txt`. Capture the crash buffer straight after. | No crash. Exactly `Coral waves.webp` and `Desert dunes.webp`, then `reading-001.txt` to `reading-009.txt`. **A crash is a FAIL.** | US 45; Dec: Search; smoke test S24 |  |  |
| L49 | Search names with **Contains** and **Regex**, with and without **Match case**. Add type, hidden, size and date filters. | Results equal those of `find` with the same conditions. Links and archives aren't followed. | US 45; Dec: Search |  |  |
| L50 | Search a large tree. Scroll while it runs, then tap **Stop**. Tap a result, go back, and close Search. | Results arrive while searching, with full addresses. Stop stays reachable and acts at once. A result scrolls to its file and selects it. Closing keeps the list position. | US 46 |  |  |
| L51 | With **Regex**, search for `(?x)a{2, 3}`, then `[\Q[\E]a{2000}`. In a folder with a very long file name, search for `.*.*.*.*.*.*=` and run it again with **Stop**. | The first two show "Search failed: …". The third finishes and reports "N skipped (search timed out)". Stop ends it at once. | US 46 |  |  |
| L52 | Create a file whose name is 200 letters "a". Search with **Glob** for `*a*a*a*a*a*a*a*a*b`. | The search finishes and reports the file as skipped. | US 46 |  |  |

### Archives

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L53 | Browse `photos.zip`, `project.7z`, `notes.tar.gz`, `readings.tar.xz` and a plain TAR. Open a text member. Use the path bar and `..` to leave. | Listings match the content. The member opens read-only with no crash. The path bar reaches folders outside the archive. | US 47; Dec: Archives; ADR-0012 |  |  |
| L54 | Extract each one into a new directory, and one directly into a folder with a conflicting file. | Hashes match the originals. The conflict asks. The listing updates and the selection clears. | US 47, 49 |  |  |
| L55 | Create ZIP, TAR, TAR.GZ and TAR.XZ from the same folder. Test each with another tool on the coordinating machine. | The other tool reads all four, with equal hashes. | US 48 |  |  |
| L56 | Create a ZIP with a password. Open it and `private.zip` with a wrong password, then the right one. The password for `private.zip` is `fixture-password`. | The wrong password is rejected clearly and nothing is extracted. The right one works. No password appears in the log. | US 48 |  |  |
| L57 | Extract an encrypted 7z with a wrong password and the right one. | As above. | US 48 | Fixture gap: encrypted 7z |  |
| L58 | Extract archives with `../` paths, absolute paths, links that point outside, and device or FIFO entries. | Nothing is written outside the destination. Bad entries are reported by name. | US 49; Dec: Archives | Fixture gap: hostile archives |  |
| L59 | Extract `readings.tar.xz` with the item limit below 500. Then make a [TAR over 1 GiB](#an-archive-over-the-size-limit) and extract it with the size limit at 1 GiB, the smallest one the app takes. | Both stop with a message that names the limit on items or on size. No unfinished file looks complete. | US 49 |  |  |
| L60 | Open `travel-bundle.zip`, then the ZIP inside it. | The app asks before it copies the inner archive out. It never opens nested archives by itself. | US 50 |  |  |
| L61 | Open and extract `photos-incomplete.zip`. | A clear error and no crash. No partial file looks complete. | US 49 |  |  |
| L62 | Start an extraction that waits for a question. Meanwhile clear **Archive copies for browsing and jobs**. Then answer. | The job finishes or fails clearly. Copies in use aren't deleted. The size shown stays within its limit. | US 58 |  |  |
| L108 | Create an archive in the open folder with **Create archive…**, then extract it there with **Extract…** into a new directory. Don't tap **Refresh**. | The archive and then the new folder show in the listing by themselves when each job ends. | US 47, 48 |  |  |

### Editor and viewers

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L63 | Edit a copy of `settings.yaml`: check line numbers, highlighting, undo, redo, **Go to line…** and **Save**. | All work, and the file on disk has exactly the change. | US 51; Dec: Editing |  |  |
| L64 | Find and replace with plain text and with a regular expression that uses a group. Try an invalid one. | Counts and results are right. An invalid expression shows an error. | US 51 |  |  |
| L65 | Edit and save UTF-8 with BOM, UTF-16, Latin-1, CRLF and mixed-newline files. Then type a character that Latin-1 can't hold. | Only the edited text changes: BOM, encoding and newlines stay. The app never loses characters silently. | US 53; Dec: Editing |  |  |
| L66 | Open a file, change it through adb, then save in the editor. Try **Cancel**, **Reload** and **Overwrite**. | **File changed elsewhere** appears. Nothing is overwritten without that choice. | US 52, 54 |  |  |
| L67 | Leave an edit unsaved, force-stop and reopen. Try **Restore**, **Not now** and **Discard**. Repeat after replacing the file with a folder or binary file of the same name. | The draft survives and each choice does what it says. With a changed file type the draft can still be saved as a new file. | US 52 |  |  |
| L68 | Type, save straight away, and repeat ten times. Then open Recovery drafts. | The last text is on disk. No old draft is left. | Regression |  |  |
| L104 | Make an unsaved draft in two text files, with a force-stop after each. Open the first file and answer **Not now**; look in Recovery drafts. Open it again and answer **Discard**. Make its draft again and tap **Discard** in Recovery drafts. Then restore the second. | **Not now** keeps the draft in the list. Each **Discard** removes only that one draft. The second draft survives all this and is restored exactly. Both files on disk stay unchanged until you save. | US 52 |  |  |
| L69 | Open a text file over 16 MiB, then raise and lower **Edit limit (MiB, up to 100)**. Restore the old limit. | Over the limit, a read-only viewer opens quickly and scrolls. Under it, the editor opens. | US 55; Dec: Editing |  |  |
| L70 | Open a binary file, a large UTF-16 file and a file with a very long line. Use **Go to offset…**, **Go to position…** and another encoding. | Binary files are read-only. Large files stay responsive. Multi-byte characters aren't broken at page edges. | US 56 |  |  |
| L71 | In the editor: type with suggestions, use Backspace with a selection, paste more than the limit allows. | The text is exactly what was typed. A paste that is too large is refused with a message. | US 62 |  |  |
| L72 | Put the caret in the middle of a word and tap a keyboard suggestion. Repeat near the size limit. Use Gboard if it is installed, otherwise the installed keyboard, and record its name. | The word is replaced once, with no doubled or lost letters. Near the limit the text stays intact. | Regression |  |  |
| L73 | Repeat the last check with a second keyboard app. | As above. | Regression | Owner: a second keyboard app |  |

### Document folders

Grant the test folder `test-work/saf` through the system picker. Never grant any other folder.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L74 | **Add document folder…** → `test-work/saf`. Browse, create, rename, copy in and out, and delete. | The address is labelled as a document URI, with no made-up path. Results match adb. The listing updates after each change. `..` stops at the grant. Terminal is greyed out with a reason. | US 5, 27, 69; ADR-0001 |  |  |
| L75 | Cancel the picker once. Then remove the grant with **Revoke** and open the old tab. | Cancel changes nothing. After Revoke the tab shows a clear error, not an empty folder. | US 25 |  |  |
| L76 | Move a folder out of the document folder. Copy with **Keep modification times** on. | Where the app can't prove the copy, it keeps the source and says so. A time that can't be set is reported. | US 35, 36 |  |  |
| L77 | Edit a file in the document folder and save. Repeat after changing it through adb. | The save works, or the limits are explained. The outside change is detected. | US 52, 54 |  |  |
| L78 | View pictures through the document folder and scroll fast. | Thumbnails show, and fast scrolling doesn't stall. | US 77 |  |  |
| L112 | Copy a file of about 500 MB into the document folder and tap **Cancel** while it copies. | The source is intact. A partial file that is left in the folder is named in a failed item. | US 27, 33; ADR-0025 |  |  |
| L118 | Cut a large and a small file in the document folder and paste them on a server. Pause in the large file, put another file of the same size and time in the place of the small one, and **Resume**. | The small file fails as changed, and the new one stays in the document folder. | US 35, 36; ADR-0028 |  |  |
| L79 | Pause a folder copy after the first file. Delete a waiting source file through adb, then **Resume**. Repeat as a move. | Only that file fails and the rest completes. With the move, the source folder is kept. | Regression |  |  |
| L80 | As above, but move the waiting file into a sibling folder. | The job pauses as recovery uncertain. | Regression |  |  |
| L81 | Interrupt a folder delete with a force-stop. Delete one remaining child through adb, relaunch and **Resume**. | That child fails and the parent folder is kept. | Regression |  |  |
| L82 | Copy a large file into the document folder while a filler file leaves too little space. | The job fails clearly and names the `.fx-stage-…` document, which is still there. Delete it and the filler. | Regression | Approval |  |
| L83 | Copy into a provider that refuses the write before any bytes. | No temporary document is left and none is mentioned. | Regression | Owner: a suitable provider |  |
| L84 | Repeat browsing, copying and thumbnails on an SD card and a cloud provider, including one without thumbnails and one that only streams. | As for internal storage. Without thumbnails the icon shows. | US 27, 77 | Owner: SD card and cloud account; the phone's owner makes the picker grant |  |

### Local terminal

Start a log per scenario, and run `app-processes.sh` where it says so.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L85 | Open Terminal in `Documents`. Run `test -t 0 && test -t 1 && test -t 2 && tty`, `pwd` and `id -u`, typing straight into the terminal. | Exactly one prompt, with no stray `%`. All three are terminals. The folder and the uid are right. The shell doesn't hang at the start. | US 59, 61; Dec: Direct terminal interaction; ADR-0005 |  |  |
| L86 | Set a variable, run a pipe and a script. Use Tab completion, history, Ctrl+Z, `fg` and `bg`. | State lasts between commands, and job control works. | US 59; Testing: Terminal |  |  |
| L87 | Run `cat -v` and tap every key in both rows of the key strip, also with CTRL and ALT. Repeat Ctrl+C, D, Z and L at the prompt, and the arrows inside `vi`. | Each key sends the right code for the current mode. The active modifier is visible. The keyboard and focus stay. | US 65, 66; Dec: Extra keys |  |  |
| L88 | Compose text with the software keyboard. Leave the field or switch tabs in the middle. Compose, then tap CTRL or ALT, then a strip key. | Nothing is lost or doubled, and the modifier applies to the next key only. | US 62 |  |  |
| L89 | With a hardware keyboard, or injected key events (`adb shell input keyevent`) if none is attached: Enter while CTRL is latched, then Ctrl+J. | Enter behaves as Enter. Ctrl+J sends a line feed. Record which input was used. | US 62 |  |  |
| L90 | Paste several lines, and text with accents and emoji. | The shell gets the exact text. Lines don't run early where the shell supports safe paste. | US 62 |  |  |
| L91 | Run `read -s x` and type a test word. Then check the screen, the history and the log. | The word isn't shown and appears in none of them. | US 64; Dec: Terminal recovery/privacy |  |  |
| L92 | Run `vi` and `top`, print colours and 2,000 lines, then scroll back. | The full-screen programs draw and exit cleanly. Scrollback works. | US 63 |  |  |
| L93 | Rotate and open or close the keyboard while `vi` runs. Check `stty size`. | The size follows and the program redraws. The session stays the same. | US 63, 70 | Approval |  |
| L94 | Change folders in the explorer, then with `cd` in the shell. Repeat with fish's vi keys (`fish_vi_key_bindings`) and during a Ctrl+R search. | Both sides follow, and no command text is typed into the shell. An unfinished command line is kept. | US 68; ADR-0003; ADR-0029 |  |  |
| L95 | Run `sleep 60`, then open another folder in the explorer. Tap **Cancel**. Do it again and wait. Do it once more and type `cd` in the shell first. Finally choose a folder that is deleted while waiting. | **Waiting for the shell prompt to open …** shows and typing still reaches the program. Cancel keeps the folder. A typed `cd` is followed. A refused change leaves the tab and its history alone. | US 67, 68 |  |  |
| L96 | Run `ls -l /proc/$$/fd`, and `ls -l /proc/self/fd` as a child. | No app files or sockets are visible. Descriptors 3 and 4 exist only in the shell and only with folder sync on. | Dec: Terminal recovery/privacy |  |  |
| L97 | Type `exit`, then **Restart**. Type `exit`, open **Explore**, go to another folder and open **Terminal** again; do the same with another tab, another app and Linux. Type `sleep 20; exit`, go to another app at once and come back after 30 s. Type `exit`, turn the phone, and change the font size with its quick settings tile (200 % is not supported and may not fit), without leaving the app. Close the tab with a command running. Start two sessions and use **End local shells** in the notification. Run `app-processes.sh` with `app-only` at once and 30 s after each. | Restart gives a new shell. A terminal that comes back on screen has a new shell in the folder of the file list, without a banner. In Linux, a folder that only Android shows gives the last folder of the shell. It also has one if the shell ended while the app was in the background, and the old output is still there. While it stays on screen the banner stays, also after the phone was turned or the font size changed. After each close only the app is left, and nothing uses CPU. | US 70; ADR-0002 |  |  |
| L98 | Go to an archive and a document folder and look at **Terminal**. Then return to a local tab. | It is greyed out with a reason and never shows another tab's shell. The local session is still running. | US 69; Dec: Unavailable terminal |  |  |

### Whole app

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| L99 | Settings → About → **About & licences** → **Open-source licences**. Open every entry. | Each one is readable, Back returns to the list, and rows are at least 48 dp high. | Dec: Persistence/networking |  |  |
| L110 | In the same list, look at the Bouncy Castle entry and open its texts. | The entry says that it is modified, and a text says which parts were left out. | Dec: Persistence/networking |  |  |
| L100 | Note the app's traffic in `dumpsys netstats detail`, do only local work for 10 minutes, and check again. | No traffic for the app's uid. If Android doesn't show per-uid data, record unclear. | US 31 |  |  |
| L101 | Scan every log capture of the run. Search the logs for the test passwords and the text typed in the terminal. | No crash or ANR. No password, typed text or visited folder is logged. | US 30, 64; Testing: Performance |  |  |
| L109 | Force a wait in the automatic test to time out. See [Forced timeout of the automatic test](#forced-timeout-of-the-automatic-test). | The test fails and leaves three things: the message, a picture and a text file. None of them has anything from another app. | Testing: UI | Uninstall; a special test APK |  |

## Remote

### Connections and trust

Precondition for every row: the route is up and `remote-route-check.sh up` passes.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| R01 | Connect with a password. Compare the fingerprint, choose **Don't connect** once, then **Trust and connect**. | The fingerprint equals `fixture.sh endpoints`. Refusing connects nowhere. The next connection doesn't ask about trust again. | US 28, 29 |  |  |
| R02 | Sign in with the encrypted key and its passphrase, then with a wrong passphrase. | The right one works. The wrong one fails with a clear message. | US 29; Dec: Remote access |  |  |
| R03 | SFTP. On the coordinating machine run `fixture.sh stop`, `cleanup`, `init`, `up` so the server gets a new key. Connect again, then use **Forget this server key**, connect and enter the new password. Do this last in the remote group: `cleanup` and `init` also replace the password, the client keys and the CA, and delete everything the run put on the servers. | The connection is refused with a warning and no password is sent. It works only after the key is forgotten and trusted again, with the new password. | US 29 |  |  |
| R04 | SMB. Connect with signing and encryption required. Then try a wrong share and a wrong password. | The right details work. Each error says what is wrong. | US 28, 29 |  |  |
| R05 | WebDAV. Connect without the CA, with the CA, and with the CA through a server name that isn't in the certificate. | Only the correct name with the CA works. | US 28, 29 |  |  |
| R06 | Pick the CA file through the system file picker. | It loads and the connection works. | Regression |  |  |
| R07 | Save one connection with **Remember** on and one with it off. Relaunch and connect both. Look at addresses, copied addresses and the log. | Only the first connects without asking. No secret appears anywhere. | US 30 |  |  |
| R08 | With a tab, bookmark, SSH terminal and paused job on one connection, change its host or user. Then **Rebind**. | All become unavailable, the terminal closes and **Resume** is refused. The old secret isn't sent to the new address until it is entered again or explicitly reused. Check the server log. | US 29 |  |  |
| R09 | Cancel at the trust prompt, at the password prompt and during a long transfer. Cancel a WebDAV move, then relaunch. | Each cancel takes effect quickly. After the WebDAV move, both sides are checked and nothing is lost. | US 33, 40 |  |  |
| R10 | Connect to an SSH server that wants a password and a one-time code. | A clear message explains the problem, and the saved password is kept. | Regression | Fixture gap: one-time code server |  |
| R48 | On a first connection, [double tap](procedure.md#double-taps) **Trust and connect** at about 100, 200 and 300 ms. Use **Forget this server key** in between. | The server is trusted once. The second tap answers no other question, such as the password. | US 29 |  |  |
| R50 | No route needed. Put the phone on the same local network as a server. Connect to the server's local address **once**, with a made-up user name and password. Then close the tab and delete the connection. Make at most two sign-in attempts in all, a minute apart, so that the server doesn't block the phone. Record `uname -r` and the app's target SDK (`dumpsys package`). | The server answers: with its host key, or by refusing the sign-in. "… did not respond in time." is a FAIL. Android asks for no permission. A pass alone doesn't show that the lower target SDK made the difference. | US 28 | A server on the local network whose owner agrees |  |

### Remote files

Precondition for every row: the route is up and `remote-route-check.sh up` passes. Repeat for SFTP, SMB and WebDAV unless a row names one.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| R11 | List the fixture root and `space dir`. Open Details for a file and a folder. | Names match, including Unicode. Values the server doesn't give are shown as unknown. | US 15, 28; Dec: Metadata |  |  |
| R12 | Create, rename, copy in and out, and delete files and folders. On WebDAV, also delete an empty folder. | The results match the server's data folder, with equal hashes. | US 28, 32 |  |  |
| R13 | Copy `conflicts/source.txt` onto `destination.txt` with **Replace**, **Skip** and **Keep both**. | The files on the server match each choice. | US 34 |  |  |
| R14 | Move files between local storage, a document folder and each protocol. | The copy is read back and compared before the source goes. Where proof isn't possible, the source is kept and reported. | US 35 |  |  |
| R15 | Pause a transfer of `changes/object.txt` or the payload. Run `fixture.sh scenario mutate`, then once `replace`. **Resume**. | The changed source is kept and reported. The old partial copy isn't trusted. | US 36, 38; Dec: Durable recovery |  |  |
| R16 | During the 16 MiB transfer run `fixture.sh disconnect <service>`, wait, `reconnect`, then **Resume**. | The job stops with a clear reason. After Resume the hashes match and finished items aren't copied again. | US 37, 39, 41 |  |  |
| R17 | Interrupt a **Replace** on the server with a force-stop or `disconnect`, then relaunch, and let the app go on. | The old or the new file is complete under its name, and the result says what happened to the backup. After a lost connection the name may be missing only if the connection dropped between moving the old file aside and publishing the new one. Then both files are complete on the server by SHA-256, and the result gives both full names, says which is the old and which the new file, that they are hidden, and how to show and rename them. | US 40; ADR-0013 |  |  |
| R18 | On SFTP, open `link-file`, `broken-link` and `cycle`. Copy and delete the folder that holds them. | Links are shown as links and never followed in a job. | US 42; ADR-0018 |  |  |
| R19 | Delete a folder on a WebDAV server that gives no ETags for folders. | The delete works or stops with a clear reason. Nothing unexpected is deleted. | Regression | Fixture gap: server without folder ETags |  |
| R20 | Run `fixture.sh scenario large-directory` and, if space allows, `scenario sparse`. List the first and copy the second. | 10,000 entries list without freezing the app. The large file's size and hash match, or the limit is explained. | US 73; Testing: Performance |  |  |
| R21 | Search a remote folder by name, then by text. | The download cost is stated before the text search. Results are right and Stop works. | US 46; Dec: Search |  |  |
| R22 | Copy an archive to the server. Browse it there, extract it, and extract one with a password. | The app says that it must download first. Hashes match. | US 47, 50, 58 |  |  |
| R23 | Edit and save a remote text file. Repeat after `scenario replace` or a change on the server. | The save works and any weaker guarantee is stated. The outside change is detected. | US 52, 54 |  |  |
| R24 | Open a remote image in another app. Then open the large payload. | The image opens. The app asks before the large download. | US 57, 58 |  |  |
| R40 | SFTP. [Replace through a link](#replace-through-a-link), folder `control`: Move `real/photos/photo-a.txt` to `other/photos` with **Replace**. | The older text in `other/photos` is replaced. Over SFTP the source may stay: "Replaced. Source kept, because it may be the same file under another address". | US 34, 35; ADR-0013 |  |  |
| R41 | SFTP. Folder `move-file`: Move `real/photos/photo-a.txt` to `link/photos` with **Replace**. Folder `copy-file`: Copy it in the same way. | The item fails with "Source and destination refer to the same item. Choose a different folder." Every file on the server keeps its contents, and no `.fx-` file is left. | US 34, 35; ADR-0013; ADR-0018 |  |  |
| R42 | SFTP. Folder `move-folder`: Move the folder `real/box/album` to `link`, then to `link/box` with **Replace** for all. Folder `copy-folder`: Copy it in the same way. | `link` itself is refused before any job: "Choose a folder, not a link to a folder". With `link/box`, each item fails or is skipped with a reason. Every file on the server keeps its contents. No file is empty or missing, and no `.fx-` file is left. | US 34, 35; ADR-0013; ADR-0018 |  |  |
| R43 | SFTP. As L102, with the [remote layout](#a-move-that-overwrites-its-own-later-items). | As L102. | US 34, 40; ADR-0013 |  |  |
| R44 | SFTP. [Cancel while the server is stalled](#cancel-while-the-server-is-stalled), layout `a`: during the copy. | The job ends without the server, within about 40 s. The older text on the phone and the source on the server are intact. Every `.fx-` file that is left is named in a failed item. Afterwards a small copy over the same connection works. | US 33, 40; ADR-0013; ADR-0025 |  |  |
| R45 | SFTP. The same, layout `b`: while the original is out of its place. | As R44. The failed item says "The original is back in place.", and it is. | US 33, 40; ADR-0013; ADR-0025 |  |  |
| R46 | SFTP. The same, layout `c`: with the server as the target. | As R44, with the older text on the server and the source on the phone. | US 33, 40; ADR-0013; ADR-0025 |  |  |
| R47 | SFTP. List a folder whose file names decode to the same text. See [Names that look the same](#names-that-look-the-same). Force-stop and relaunch with that tab open. | No crash. The list shows `ok.txt` and one of the others, "partial listing" and "Some entries have the same address and are shown once." The app starts with that tab open. | US 17 |  |  |

### SSH terminal

Precondition for every row: the route is up and `remote-route-check.sh up` passes.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| R25 | Open Terminal from an SFTP tab. Run `tty`, `echo $$` twice, `vi` and Ctrl+C. | One lasting shell with a real terminal, clearly labelled as remote and not synchronised. | US 60; ADR-0005 |  |  |
| R26 | Create folders on the server whose names have spaces, `'` and `"`. Open Terminal in each. | The shell starts in exactly that folder, and nothing in the name is run as a command. | Regression |  |  |
| R27 | Rotate during `vi`. Check `stty size`. | The remote size follows. | US 63 | Approval |  |
| R28 | Set a tmux session in the connection. Disconnect, reconnect, and rotate inside tmux. | The same session returns and resizes. | US 71 | Fixture gap: tmux; Approval for rotation |  |
| R29 | Close the tab during connect, during sign-in and after the shell exits. Check processes on the phone and sessions in the server's container. | No remote shell starts after a close. No session, process or connection is left on either side. | Regression |  |  |
| R30 | Run `fixture.sh disconnect ssh`, `reconnect ssh`, then **Reconnect**. | The app says it is disconnected. A new shell starts and no earlier command runs again. | US 70 |  |  |
| R31 | Open Terminal on the SFTP-only port and as user `nopty`. Look at **Terminal** on SMB and WebDAV. | No fake shell. Each gives a reason, and file browsing still works where the account allows it. | US 69 |  |  |
| R32 | Connect to a server that demands a password change. | A clear message, no hang and no wrong password saved. | Regression | Fixture gap: password-change server |  |
| R49 | With only an SSH terminal open, start a command that prints the time every minute. Go to the home screen, switch the screen off and leave the phone alone for 15 minutes. Record whether it was charging. | Open question: record whether the shell is still connected and the command went on. If not, the app says "Disconnected" and offers **Reconnect**, as in R30. | US 70 |  |  |

### Remote thumbnails

Precondition for every row: the route is up and `remote-route-check.sh up` passes. First copy `Pictures`, the PDF and the video to each server through the app.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| R33 | View them over all three protocols with saved credentials, then with credentials typed in this session. | Images, video and PDF show. Text, APK and audio show icons. | US 77; Dec: Thumbnails |  |  |
| R34 | View them with no saved secret after a relaunch. Repeat on SFTP after **Forget this server key**. | Icons show and no prompt appears because of thumbnails. | US 78; ADR-0020 |  |  |
| R35 | Save a wrong password, open the grid and scroll fast. Count failed logins with `fixture.sh logs`. | One failed login for thumbnails, not one per tile. Refresh doesn't cause another. | US 78 |  |  |
| R36 | Repeat with a server set to `MaxAuthTries 1`. | Exactly one failed login in the server log, even while scrolling fast. | US 78 | Fixture gap: `MaxAuthTries 1` server |  |
| R37 | Start a long transfer, then scroll the grid on the same connection. | Thumbnails wait and continue afterwards. The job isn't slowed or broken, and its hashes match. | US 78; Testing: Thumbnail |  |  |
| R38 | Change the connection's host or user, or delete it. Repeat with a force-stop straight after. List `cache/thumbs` before and after in the app's terminal. | That connection's thumbnails are gone in every case, and the old secret isn't sent to the new address. | US 79 |  |  |
| R39 | View `Mountain portrait.jpg`, a video whose index is at the end, a PDF and a file over 25 MB. Scroll fast through many pictures. | The portrait is upright. The large file shows an icon. No temporary PDF is left. Scrolling away stops downloads. | US 78; Dec: Thumbnails | Fixture gap: MP4 with its index at the end |  |

## Moving data, updates, recovery and lifetime

### Moving data and updates

The numbers U01 to U03 aren't used. Android refuses an update between builds with different signing keys, so data moves over with
a backup and a restore.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| U04 | Take `app-state.sh snapshot before`. Install a newer release over an older one that has the same signing key, with `adb install -r`. Take `snapshot after`, run `app-state.sh compare before after` and open the app. | The install prints `Success`, and the comparison passes. Everything in U25 is still there, and so are saved passwords and keys, permissions and document folders. A paused job doesn't start by itself. | US 2, 41 | Two releases signed with the same key |  |
| U23 | Give the app something of everything in U25, and one file in `$HOME/phone-test` with `chmod 000`. Then follow [Save](#save) with the build that is installed. | The first save names the unreadable file, ends with `tar: had errors` and saves the rest. After `chmod 600`, the second save prints nothing. The list has `./files/workspace.json`, `./no_backup/remote-connections-v2.json` and the files under `./files/home/`. | US 2 | Remote route, for a connection with a trusted host key |  |
| U24 | Follow [Uninstall and install](#uninstall-and-install) and [Restore](#restore), by tapping and typing on the phone only. | Every step works as written. The restore prints nothing. After the force-stop, `app-processes.sh` with `none` passes. | US 2 | Uninstall |  |
| U25 | Open the app and compare it with the notes from U23. Close it with the app switcher and open it again. | Everything under [What comes back](#what-comes-back) is there, both times. Only what is listed there as lost is missing. | US 2, 37, 41, 52 |  |  |

### Jobs after interruption

"Kill" means `am force-stop`, unless a row says otherwise. Always compare hashes and look for leftover temporary files.

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| U05 | Kill the app during a copy of many files and a copy of one large file. Relaunch. | The job goes on from its last saved point. Finished files aren't copied again, and the hashes match. | US 37, 38, 41; ADR-0004 |  |  |
| U06 | Kill the app at different times in a move between storages: while copying, while verifying and while deleting. Repeat at least five times. | Every file exists complete on at least one side at all times. An uncertain result pauses the job with an explanation. | US 40; ADR-0004; ADR-0014 |  |  |
| U07 | Interrupt and resume a move that has one successful, one skipped, one failed and one changed file. | Only the successful source is deleted. The other three stay and are reported. | US 35, 36, 41 |  |  |
| U08 | Pause a job whose recovery is uncertain, then relaunch twice. | Nothing starts until **Resume**. A paused job stays paused. | US 41 |  |  |
| U09 | Kill the app while it creates and while it extracts an archive, to local storage and to a document folder. Relaunch. | The job recovers or says what is unfinished. No partial file looks complete. | US 37, 49 |  |  |
| U10 | Kill the app during a transfer and an extraction on each protocol. Relaunch and resume. | As for local jobs. If a password is needed, the job waits for it. | US 37, 39 | Remote route |  |
| U11 | With the app stopped, add one invalid job file with a new name to `files/jobs` through the app's own terminal. Relaunch. | No crash. The bad record is moved aside with a message, and all other jobs are intact. | ADR-0014 | Approval |  |
| U12 | Shorten Android's data-sync time limit, then run a longer copy. | The job pauses with the message about Android's limit, and works after **Resume**. | Regression | Approval |  |
| U13 | Make Android refuse foreground work, then start or recover a job. | The job says Android refused it. After the setting is restored, **Resume** works. | Regression | Approval |  |
| U14 | Deny notifications in Terminal, then open Jobs. Repeat the other way round, with a relaunch between. | Jobs and Terminal both work without the permission, and the app doesn't keep asking. | Regression | Approval |  |
| U15 | Fill the storage except for a small margin. Copy, save in the editor and extract. Delete the filler at once. | Each fails clearly. The original files are intact, and the jobs can be resumed. | US 36, 54; Testing: recovery | Approval |  |

### App and terminal after interruption

| ID | Do | Expect | Source | Needs | Result |
|---|---|---|---|---|---|
| U16 | Change tabs, history, split view, bookmarks and settings, then kill the app within 2 seconds. Relaunch. | The last changes are there. At worst the newest one is missing. Nothing older is lost. | Dec: Persistence |  |  |
| U17 | Back up `workspace.json` in the app's terminal. Replace it with one that has `"tabs": {}` and relaunch. Restore the backup afterwards. Do this last. | A notice shows and a home tab opens. The old file is kept as `workspace.json.unreadable-<ms>`. | Regression | Approval |  |
| U18 | Rotate with an unsaved edit, a selection, an open dialog, a running search and a live shell. | Nothing is lost, and the shell is the same process. | US 70; Testing: UI | Approval |  |
| U19 | Open the document folder picker, then run `am kill` on the app in the background. Choose the folder. | The app comes back with the new folder. A failed grant is reported. | Regression |  |  |
| U20 | Kill the app while it saves a large text file. Repeat several times. | The file is complete in its old or new version, and the draft is still offered if the save didn't finish. | US 54 |  |  |
| U21 | Force-stop with a running command that writes to a file. Run `app-processes.sh` with `none` at once and after 30 s. Relaunch and open Terminal. | No process survives and none uses CPU. A new shell starts in the tab's folder, and the command doesn't run again. | US 70 |  |  |
| U22 | Reboot during a copy, with a second job paused and an unsaved draft. Repeat once during an editor save. | The running job recovers, the paused one stays paused, and the draft and the file are intact. | US 37, 52 | Owner: reboot |  |

## Detailed steps

Layouts and steps for the rows that link here. Local layouts go in `<fixture-root>/test-work/`. Remote
layouts go in the data folder of the SSH server on the coordinating machine,
`test-fixtures/protocols/.state/data/ssh/`, and the app sees them under `/data/phone-test`:

```bash
cd test-fixtures/protocols/.state/data/ssh && mkdir phone-test && cd phone-test
```

Hash every file on the server or the disk **before and after** each row, including hidden files:

```bash
find . -type f -print0 | sort -z | xargs -0 sha256sum
```

To copy or move, select the items, tap **Copy** or **Cut**, open the destination and tap **Paste**. Leave the options as they are.
Never repair or seed a layout again and repeat a test that lost data.

### Replace through a link

For R40 to R42. Each test has its own folder:

```bash
for t in control move-file copy-file move-folder copy-folder; do
  mkdir -p "$t/real/photos" "$t/real/box/album" "$t/other/photos"; ln -s real "$t/link"
  for n in a b c; do
    echo "$t photo $n" > "$t/real/photos/photo-$n.txt"
    echo "$t album item $n" > "$t/real/box/album/item-$n.txt"
  done
done
echo "older text, to be replaced" > control/other/photos/photo-a.txt
```

`link` is the same folder as `real`, so `link/photos/photo-a.txt` **is** the file being moved or
copied. If the dialog shows `real` where you chose `link`, the test doesn't apply.

### A Move that overwrites its own later items

For L102 and R43. Leave the checkboxes as they are. At the first question, about the folder `x`,
tick **Do this for all conflicts in this job** and tap **Replace**.

**Local layout**, on the phone in `test-work`:

```bash
mkdir -p overlap/a/x/x/x
i=1; while [ $i -le 12 ]; do
  echo "outer $i" > overlap/a/x/x/f$i; echo "inner $i, longer" > overlap/a/x/x/x/f$i; i=$((i+1)); done
ls -U overlap/a/x/x
```

The last command shows the order on disk. It has to list `x` before some of the files and after
others. If it doesn't, add more files. Then open `overlap/a/x`, select the folder `x`, tap **Cut**,
open `overlap/a` and tap **Paste**.

**Remote layout**, on the server:

```bash
mkdir -p overlap/a/x/sub/x; ln -s a overlap/link
for n in $(seq 12); do
  echo "first $n" > "overlap/a/x/f$n"; echo "second $n, longer" > "overlap/a/x/sub/x/f$n"
done
```

Open `/data/phone-test/overlap/a`, select the folder `x`, tap **Cut**, open
`/data/phone-test/overlap/link/x/sub` and tap **Paste**. If the address shows `a` instead of `link`, the test doesn't apply.

**Pass, for both:** all 24 texts still exist somewhere below `overlap`. The mix of done and failed
items can differ, and folders may fail because they aren't empty.

### An archive over the size limit

For L59. On the phone, in `test-work`, with about 2.5 GB free:

```bash
truncate -s 1100000000 big.bin && tar -cf over-1gib.tar big.bin && rm big.bin
ls -l over-1gib.tar
```

The TAR must be larger than 1,100,000,000 bytes. Don't compress it: zeros shrink so well that the
app's limit on the compression ratio would stop it first. Delete the TAR afterwards.

### Cancel while the server is stalled

For R44 to R46. How to stall the server, and how to catch the moment for layout `b`, is in
[Stall a connection](procedure.md#stall-a-connection). On the server:

```bash
mkdir -p stall/src stall/many stall/dst
head -c 150000000 /dev/urandom > stall/src/big.bin
for n in $(seq 10); do echo "newer server $n" > "stall/many/m$n.txt"; done
echo "older server text, must survive" > stall/dst/big.bin
```

On the phone, in `test-work`:

```bash
mkdir -p stall/a stall/b stall/c
echo "older phone text, must survive" > stall/a/big.bin
i=1; while [ $i -le 10 ]; do echo "older phone $i, must survive" > stall/b/m$i.txt; i=$((i+1)); done
head -c 150000000 /dev/urandom > stall/c/big.bin
```

| Layout | Do |
|---|---|
| `a` | Move `stall/src/big.bin` from the server to `stall/a` with **Replace**. While it copies, stall, wait 5 s and tap **Cancel**. |
| `b` | Move the ten files of `stall/many` to `stall/b` with **Replace** for all. Stall as soon as a `.fx-backup-` file appears in `stall/b`, then tap **Cancel**. If the stall came too late, end it, let the job finish and try again with new files, at most three times. Then record "moment not reached". |
| `c` | Copy `stall/c/big.bin` from the phone to `stall/dst` with **Replace**. While it uploads, stall, wait 5 s and tap **Cancel**. |

Time how long each job takes to end **while the server is still stalled**. Then end the stall and
compare both sides. Delete the big files and the leftovers that the job named.

### Names that look the same

For L103 and R47. Three of the names differ on disk but decode to the same text, because two are
not valid UTF-8.

- **L103**, in the app's terminal:
  `mkdir -p ~/phone-test/same && cd ~/phone-test/same && touch ok.txt $'a\xff' $'a\xfe' $'a\xef\xbf\xbd'`. Check the
  names with `ls | od -c`. Then open the folder in a new tab. Do this row last in its session: if the
  app no longer starts, leave it as it is and report.
- **R47**, on the server:

  ```bash
  mkdir same-names && cd same-names && echo ok > ok.txt
  echo 1 > $'a\xff.txt'; echo 2 > $'a\xfe.txt'; echo 3 > $'a\xef\xbf\xbd.txt'
  ```

### Forced timeout of the automatic test

For L109. When a wait in the [automatic test](smoke-test-build.md#part-b-automatic-tests) times
out, the test has to leave enough to see why, and nothing from other apps.

1. In a separate checkout, add this line at the end of `listOpenSearchAndStartShell` in
   `MinifiedSmokeTest.java`, and build the [smoke APKs](procedure.md#build-the-smoke-apks). Don't
   commit it:

   ```java
   await("No such label (timeout check)", true);
   ```

2. Install both APKs fresh, as in S04 of the smoke test. Don't open the app. Stop every UI
   automation helper on the phone. Switch the screen on and unlock it. Take a screenshot of the
   status bar, to know which notification icons are there.
3. Write a line to the log that isn't from the app. Do it just before the run, and again about 10 s
   into it: `adb -s "$ANDROID_SERIAL" shell log -t OtherApp marker-from-another-app`.
4. Run that one test, once:

   ```bash
   adb -s "$ANDROID_SERIAL" shell am instrument -w -r \
     -e class dev.muntedcrocodile.filexplorer.MinifiedSmokeTest#listOpenSearchAndStartShell \
     dev.muntedcrocodile.filexplorer.test/androidx.test.runner.AndroidJUnitRunner \
     > "$EVIDENCE_DIR/L109-instrument.txt"
   ```

5. Pull everything in `/sdcard/Android/media/dev.muntedcrocodile.filexplorer/` before any uninstall,
   which deletes it.

The test must fail after about 30 s with "Timed out waiting for No such label (timeout check)". Check
the three outputs:

- **The message** names the missing label. It has the text on screen, a `Terminal:` part with the
  shell's real prompt and folder, the main thread's stack and the end of the app's log.
- **The picture**, a PNG at the path that the message gives, is readable and shows the app at the
  time of the timeout.
- **The text file** beside it has the same report, with up to 3,000 lines of the app's log.

Then check what must not be there:

- Neither marker line is in the message or the text file, although both are in the phone's full log.
  Every log line has the process ID of the app or of its own shell.
- The text on screen is only from FileXplorer and system dialogs. Other windows show at most their
  package name.
- No password, key or server address.
- The picture includes the status bar, so it can show another app's notification icon. That is a
  FAIL. Cut the picture before it goes anywhere public. The check
  only means something if another app had a notification at that time, so note whether one had.

A passing run of the normal test must leave no new file in that folder.

### Save and restore the app's data

For U23 to U25. This is what someone does who moves to a build with another signing key, with
only the phone. Record what the app holds before you start: tabs, bookmarks, view settings, presets,
edit limit, connections, drafts, jobs, and the names, sizes and hashes of the files in `$HOME`.
Finish or cancel jobs that matter, and save open files in the editor.

For the uninstall in a test, the [data copy](procedure.md#copy-the-apps-data-first) is needed as
well. The backup below is part of the test and doesn't replace it.

#### Save

In the old app, open **Terminal** in a tab that shows a folder on the phone, not a server. In a test,
check first that no file with this name exists:

```bash
cd ~/../.. && tar -cf /sdcard/Download/filexplorer-backup.tar .
```

If all went well, it prints nothing. For anything it couldn't save, it prints a line such as
`tar: can't open './files/some/file': Permission denied`, and `tar: had errors` at the end. The rest
is still saved. Lines about `cache` or `code_cache` don't matter. If a line names anything else, don't
uninstall. For "Permission denied" on a file of your own, enter `chmod 600` and the file's path, then
save again.

Then check the backup:

```bash
ls -l /sdcard/Download/filexplorer-backup.tar
tar -tf /sdcard/Download/filexplorer-backup.tar
```

The size must not be 0. The list must include `./files/workspace.json` and your own files under
`./files/home/`. If not, don't uninstall.

#### Uninstall and install

1. Uninstall FileXplorer. Remove its test package too, if it is there.
2. Install the new build and open it. Don't add tabs or servers yet: the restore replaces them.
3. Tap **Grant** in the yellow bar, turn on **Allow access to manage all files**, and go back.

#### Restore

Open **Terminal** in the new app and allow notifications if asked. Enter this as one line:

```bash
cd ~/../.. && export B=/sdcard/Download/filexplorer-backup.tar && tar -xpf $B ./files && tar -xpf $B ./shared_prefs && tar -xpf $B ./no_backup
```

If all went well, it prints nothing. The app stays open and still shows its old, empty state. If the
only complaint is that `./shared_prefs` is not in the archive, the old app had none; enter the line
again without that part. `./no_backup` holds the connections. If only that is missing, the old app had
none; go on. With any other error, nothing is lost: the backup is still there.

Then tap nothing else in the app. Go to Android's **Settings → Apps → FileXplorer**, tap **Force
stop**, then **OK**. The terminal can't do this, because it can't see the app's own processes. Open
the app again.

#### What comes back

| Comes back | Always lost |
|---|---|
| Tabs and their order. Server tabs say "Unavailable" until you connect. | Saved server passwords and private keys |
| Bookmarks | All-files access and the notification permission |
| Settings: view defaults, presets and the edit limit | Document folders that were granted |
| Connections, with trusted host keys and the WebDAV certificate | Terminal sessions that were open |
| Unsaved drafts | |
| Finished jobs, all of them. Scroll to the last one. | |
| Paused jobs. They stay paused. | |
| Files in `$HOME`, with their links, names, times and modes | |

The new app may rewrite some of its own files, such as `workspace.json` and the shell's startup file.
That isn't a loss.

If a connection had a saved password or key, the app says "Cannot unlock saved credentials". Edit the
connection, turn off **Remember password and key on this device (encrypted)**, save, and enter them
again.

Delete the backup when the comparison is done: `rm /sdcard/Download/filexplorer-backup.tar`. It isn't
encrypted, and any app with file access can read it.

## Not covered by a device scenario

These parts of the specification can't be accepted with this plan. Report them as open.

| Specification | Why |
|---|---|
| Synchronised SSH terminal through the helper (US 60 in part, 68 for SSH; ADR-0010) | Not implemented yet. |
| Opt-in encrypted terminal history and transcripts (US 72) | Not implemented yet. |
| Exact location as the very first content, with no Back button above it (US 3, 5 in part) | The current layout has a toolbar above the path. Record what is shown; it doesn't meet the wording. |
| Official GrapheneOS and Storage Scopes (US 1 in part, 26) | They need a phone that runs GrapheneOS. |
| SMB durable handles | They need a special SMB client. No screen in the app shows them. |
| Android kernels without no-replace rename | A phone has one kernel, so only the path it takes can be seen. |
| Real power loss at an exact moment | A force-stop and an approved reboot come close, but can't prove it. |
| Internal limits, such as the decoder size, the memory cache size and at most two remote fetches | Not visible on the phone. Unit tests cover them. |
