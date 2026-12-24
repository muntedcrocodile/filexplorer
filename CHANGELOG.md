# Changelog

Changes that a user of FileXplorer would notice. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

"Document folder" below means a folder you grant through Android's folder picker.

## [Unreleased]

Everything since `main-103801`, the last build given to collaborators.

### Upgrading from main-103801

The update installs over `main-103801` and keeps tabs, bookmarks, presets, view
settings, saved connections and drafts.

**If a move was interrupted or paused, update before you open the old build again, and do
not resume the move there.** The old build restarts interrupted moves when it opens, and
can then delete originals that were not copied. The new build keeps them.

These things behave differently after the update:

- **Remote tabs and bookmarks** each ask you to confirm the server address once, with
  **Rebind**. Opening a server from the Connections screen needs no confirmation.
- **Saved passwords and keys** are kept and re-encrypted. If that fails, for example
  because the device is locked, the app says so and you may have to enter them again.
- **Unfinished copies and moves** can still finish. A move does not delete originals that the
  old build had already copied, because the copy cannot be verified now. Compare the files
  at the destination, then delete the originals yourself.
- **Copies to a server or document folder that stopped early** may have left an incomplete file
  under its normal name. If the app says that file already exists, choose **Keep both**, not
  **Skip**, then delete the incomplete file. On the phone, the old build's leftovers are
  hidden files with `.fxpart-` in the name. Delete them once no job is unfinished.
- **Unfinished jobs on a server** stay paused. Use **Rebind for a new plan**, start the
  operation again, then cancel the old job.
- **Unfinished deletions** do not continue. Select the items and delete them again.
- **Unfinished archive jobs** that had already written files stop with an error. Check
  the output, then start again.
- **Drafts of files on a server** are no longer offered when you open the file. Find
  them under **Locations & access → Recovery drafts**.

### Added

- Grid view with four columns and large thumbnails. Switch with the icon beside Search;
  each tab remembers its choice. Hold a tile to select it, then drag to select a range.
  TalkBack can select, open and show details without dragging.
- Thumbnails in the grid and in list rows for images, videos, PDFs, APKs, text files and
  audio cover art. The status line counts thumbnails that are loading or failed, and
  Refresh retries the failed ones.
- Thumbnails for images, videos and PDFs up to 25 MB on SFTP, SMB and WebDAV servers.
  They use a sign-in you have already given, never ask for one, and wait while a job
  uses the same connection.
- Sizes and Clear buttons in View for the thumbnail cache and for archive copies. After
  clearing archive copies, start paused extractions again.
- Recovery of interrupted saves: **Recovery drafts** can retry the save, restore the
  backup, or save the draft as a new file.
- **Save as…** when a file cannot be replaced safely, or when it changed elsewhere and is
  too large to check.
- A password prompt when an extraction needs its password again, and when you open or
  share a protected file inside an archive.
- A banner with **Cancel** while a folder change waits for the shell prompt.
- The licence text of every bundled library, under **About & licences**.

### Changed

- Copies, extractions and saves write to a temporary file first and check its size. A copy's
  contents are compared too when you choose Verify, replace a file, or copy to a server or
  document folder. When you replace a file, the old one is kept as a backup until the new
  one is in place. An interruption can leave files named `.fx-stage-…`, `.fx-edit-…`,
  `.fxpart-…` or `.fx-backup-…`; the job result or recovery screen names the ones to check.
- Saving over an existing file asks for confirmation once each time you open the editor.
- Every move that copies a file compares SHA-256 before deleting the original.
- Moving items within one server or one document folder copies each file through the phone
  and checks it. Before, it was usually a quick move, so it is now slower and uses more
  data. **Rename** still happens in place.
- Moving a folder that is in a document folder or on a WebDAV server moves the files but
  leaves the empty source folders, and says so.
- After a restart, a deletion waits for you to choose **Resume**. So does any job whose
  progress is uncertain.
- When Android stops background work, running jobs pause and ask you to resume them.
- Deleting checks every item, including folder contents, before you can confirm.
- Archive passwords entered for browsing are kept in memory for five minutes, for that
  tab only. Before, they were kept until the app closed.
- Files opened in or shared with another app are sent as temporary copies, which may
  expire after one hour. The app now asks before it copies a file on the phone over 20 MB,
  as it did for servers and archives. Files from document folders are still passed on
  directly.
- Changing a connection's address, port, account, share or server folder clears its
  password, key and trusted host key or certificate. Tabs, bookmarks and paused jobs that
  use it need **Rebind**.
- Text files that need too much memory (on many phones, from a few MiB), or have a line
  longer than 65,536 characters, open read-only even below the edit limit.
- Back at the start of a tab's history closes the app.
- Copy and move suggest the other visible pane as the destination.
- Opening Jobs for the first time asks for permission to show notifications.

### Fixed

**Files and jobs**

- Recovering an interrupted move could delete originals that had been skipped, had failed
  to copy or had changed.
- Copying or moving an item onto itself through a second route, such as a document folder
  or another connection to the same server, is now detected.
- A cancelled job could stay queued or start again.
- One damaged job record no longer affects the other jobs.
- Progress is saved step by step, so large jobs no longer rewrite their whole history.

**Browsing and search**

- A slow folder listing could replace the contents of a folder opened later.
- The list keeps its position when you close Search, About or Recovery drafts, and stays on
  screen while it refreshes or sorts.
- Opening a search result scrolls to the file and selects it.
- Content search missed matches in very long lines and in accented or non-Latin text that
  crossed a read boundary.
- A slow search pattern no longer blocks the search. Skipped files are counted, and Stop
  works at once.
- Tabs and bookmarks are saved more reliably. If the saved workspace cannot be read, the
  app says so and keeps a copy.
- Whole rows in View can be tapped, and switching to tab-only settings no longer moves the
  controls.
- The status and navigation bar icons were almost invisible when the phone used the light
  theme.

**Editor and viewers**

- Closing after a save could lose text typed while the save was running.
- Keyboard suggestions, paste, replace and undo stay within safe memory limits.
- The hex viewer reaches the end of files whose size is not reported.
- Large text files in multi-byte encodings page correctly.

**Archives**

- ZIP files with old DOS-encoded names show the right names.
- Damaged ZIP entries are detected and reported.
- An interrupted extraction checks what it already wrote before it continues, and names
  anything it cannot confirm.

**Terminal**

- Closing a tab also stops programs that its shell started.
- A shell that cannot start in the chosen folder reports the error instead of starting in
  `/`.
- The local shell no longer shows a stray `%` or a second prompt at start.
- A folder change waits until the shell is idle and nothing is typed. If the shell refuses
  it, the tab stays where it was.
- SSH terminals follow screen size changes, keep output in order, and start correctly in
  folders with spaces or quotes. Closing the tab cancels a connection in progress.
- Text being composed on the keyboard is not sent to another session.

**Servers**

- A lost connection or an unsupported second sign-in step no longer discards a saved SSH
  password.
- Connections can be cancelled while they sign in or transfer.
- WebDAV reports partial failures and incomplete listings instead of treating them as
  success.

### Security

- Saved passwords and keys are sent only to the server address and account they were saved
  for. A trusted host key or certificate also counts only for that connection.
- SSH connections use current algorithms only.
- Extraction applies stricter checks to names, links, sizes and memory, for every format.
- Other apps can read only the files you open with them or share. Copies made for them
  expire.
- Local shells start without access to the app's other open files.
- Server replies are checked more strictly, and changes on WebDAV do not follow redirects.
- Updated the SSH and ZIP libraries.

### Removed

These now stop with a message, because they could not be done safely:

- Replacing or saving over a file in a document folder. Choose **Keep both** or
  **Save as…**.
- Replacing a file with a folder of the same name. Choose **Keep both**.
- Copying, moving or extracting to, or saving on, SFTP servers without the OpenSSH
  `posix-rename` extension.
- Writing or deleting files on WebDAV servers that do not send strong ETags.
- SSH servers that offer only SHA-1 key exchange or signatures, DSA keys, CBC ciphers or
  SHA-1 message authentication.
- Opening a symbolic link to a file over SFTP. Open the target instead.
- Extracting symbolic links to a server, and hard-linked files in TAR archives to shared
  storage, document folders or servers. Both are skipped and reported. Check the job result
  before you delete the archive.
- Opening links, or files in the app's private storage, in another app.
- Opening in, or sharing with, other apps more than 512 MiB within an hour. This includes a
  single larger file. Files from document folders are not limited.
- TAR archives with sparse files.
- Search patterns that use `(?x)` or repeat counts above 1,000.

## Collaborator builds up to main-103801 (November 2026)

Thirteen signed builds, `main-101001` to `main-103801`, went to collaborators only. The app
was rebuilt during this series, first released as `main-103701`. `main-103801` then fixed a
terminal that did not start, a crash when opening text files, listings that did not refresh
and unreadable labels.

[Unreleased]: https://github.com/muntedcrocodile/filexplorer/compare/main-103801...main
