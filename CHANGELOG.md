# Changelog

Changes that a user of FileXplorer would notice. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

"Document folder" below means a folder you add through Android's folder picker, for example
from another storage app.

## [Unreleased]

### Fixed

- A job that was interrupted on a server that can't confirm its folders, such as an SFTP server, always lists all
  of them when you choose **Resume**, and continues after one confirmation. Before, each **Resume** confirmed at most
  five.

## [1.1.1] - 2027-01-02

Updating from an earlier version keeps your settings, connections, drafts and home folder. Linux in the
terminal is the same as in 1.0.0.

### Security

- In 1.1.0 and earlier, an APK file made for that purpose could probably crash the app when a folder showed its
  icon. An APK whose icon is nested extremely deeply now gets no preview.

### Changed

- The app has the complete licence texts of the programs in its terminal. The encryption methods Kalyna and BIKE,
  which it never used, are no longer in it.

### Fixed

- If the move of a file is interrupted just after the original was removed, the job now reads the copy again when it
  goes on. If the copy is incomplete or is another file, Jobs says so. Before, the file was reported as moved if
  anything had that name.
- A job that loses its server while it copies an archive says that the connection was lost and to start again, not
  "Broken transport; encountered EOF".
- The form for a connection keeps the password, key and certificate that you entered when you change the user name,
  the share, the domain or the folder. Typing the share name after the password removed the password before. If you
  change the server itself, they are still removed, and the form now says so.

## [1.1.0] - 2027-01-01

Updating from an earlier version keeps your settings, connections, drafts and home folder. Linux in the
terminal is the same as in 1.0.0.

### Security

- In 1.0.1 and earlier, a file or link whose name ends with a backslash was put into a new ZIP archive with a
  password without encryption. Such names can come from servers or from the app's home folder. Check such
  archives. If one holds a name like that, rename the file or link first, then make the archive again.

### Added

- With the phone on its side and the keyboard open, the extra keys of the terminal stand beside the
  text, in two rows of larger keys. The terminal shows more lines, with fewer characters in each.
  **•••** changes six of the keys to `/`, `-`, HOME, END, PGUP and PGDN, and back. The keys are on the
  right, and **Settings > Terminal** moves them to the left. If there is too little room, for example
  in a split screen, they stay below the text.

### Changed

- With the phone on its side, a program in the terminal hears of one new size when the keyboard opens
  or closes, not of many while it slides.
- After `exit` in an SSH terminal, opening the terminal again from another page or tab starts a new shell, as
  **Reconnect** does. If you only left the app and came back, or the connection failed or was lost,
  **Reconnect** still waits for you.
- After `exit` or **End local shells**, reopening the terminal starts a new shell in the folder
  shown in the file list. **Restart** does the same. If that folder is unavailable, the shell
  tries a previous folder or its home folder. **Restart** still appears if the shell ends while
  you are looking at it or cannot start.
- On Android 17 and later, FileXplorer asks for your permission before it connects to a server
  on your own network. It asks when you open or test such a connection in **Connections**, tap its
  bookmark, tap **Retry** in its tab or tap **Resume** on a job that waits for it, and never by itself.
  Without the permission, a job on such a server pauses and says why. After you allow it and tap
  **Resume**, the job goes on where it stopped. Only an extraction that was interrupted while it
  copied the archive into the app may have to be started again, and then says so. Terminal commands
  need the same permission to reach your own network, but do not ask for it.
- If a WebDAV server's certificate is refused, the message now says why and what to do: it has
  expired, is not valid yet, was made for another address, comes from an authority that the phone
  does not know, or was signed by the server itself. Before, most of these only said "not trusted".
- On Android 17 and later, Android refuses a WebDAV server whose public certificate is missing from
  the public logs of certificates, if the connection has no certificate authority of its own. The
  message says so.
- The Android shell now has the Android robot as its icon, and the Linux shell has Tux, the Linux penguin.

### Fixed

- On shared storage, renaming a file or folder so that only upper and lower case change, such as
  `Report.txt` to `report.txt`, works. Before, it was refused with "already exists". The item is called
  `report (renaming).txt` for a moment, and keeps that name if the app is stopped just then.
- After a connection loss, expand the paused job to see where the old file may be hidden.
  **Resume** can try to restore it.
- A message now says when a job has been added to Jobs, even if it is still waiting to start.
- After an interrupted replacement, Jobs explains which copies to keep while you check them.
- Opening a symbolic link over SFTP now suggests opening the file it points to.
- The connection form explains when FileXplorer asks for a password or key with **Remember** off.
- **Word** in the editor's search now says which characters count as part of a word: A to Z, 0 to 9 and _.
- Search inside an archive now says how to search encrypted files: extract them and search the copies, or use
  Find for a file that opens in the editor.
- Search now explains that a server can send more than the first 8 MiB checked in each file.
- The connection form keeps its settings when Android recreates the screen. Re-enter any unsaved
  password, private key or passphrase.
- Screen readers can announce “Connecting…” as the connection row changes.
- **Edit limit** no longer accepts 0 MiB. If you entered 0 before, Settings shows the 64 KiB limit in use.
- A failed server transfer now explains connection errors alongside any file names you need to check.
- A stalled download from a server that you cancel no longer counts as a failed item, unless a file stays
  behind. The result then names that file.
- When a document provider cannot finish saving a file, the message explains the storage problem.
- **Test connection** now gives a plain error message if the test fails unexpectedly.
- If a server folder disappears while you create an item, the message names the folder to check.
- A move that leaves the original in place after Replace now finishes with problems. If the
  server disconnects while the job checks whether it can remove a folder, the job says so.
- Content search reports files with invalid UTF-8 and no longer treats the size limit as the end
  of a line.
- Copy and Move say whether the link target could not be read or the destination cannot create
  links.
- Search names folders where it stopped at the depth limit.
- When a Windows share rejects a file name, Paste and Extract now say which name it rejected.
- If a job pauses for confirmation while the app restarts in the background, it now sends a
  notification.
- Content search names files it cannot search as UTF-8 text.
- Search lists files that were only searched up to the size limit.
- Search names files whose size or modification time it needs but cannot read.
- Extract shows the full number of skipped files even when there are too many to list.
- After an interruption, Delete and Move no longer treat a failed document lookup as proof that the
  file was deleted.
- A move that keeps a source folder now says why. This alone does not count as a problem.
- An incomplete folder listing now gives the reason when available and names up to five unreadable
  local entries.
- A copy that leaves out a special file now finishes with problems.
- When a folder is skipped or cannot be copied, its result says how many items in it were left out.
- A cancelled upload now names the empty file that may have reserved its name on an SFTP server.
- After an interrupted Replace on this device, the job no longer asks you to check a temporary file
  that has already been renamed.
- Extract counts a file only once when its upload fails and a partial file may still appear on the
  server.
- A copy or move waits for the source storage to reconnect if it goes away before the job has a
  plan.
- "Do this for all conflicts in this job" still holds when the job goes on after the app was closed or
  restarted. Before, the job asked again. It still asks again about the file of that question if the file
  has changed since. A job that was started in 1.0.1 asks once more.
- A job with many small files showed "0 items" for a long time, although files were already done. The
  count is now the number of finished items, also while the job waits for an answer, after a cancel and
  after a restart.
- While a copy or move checked a file, the job showed the size of that file as its total, such as
  "14 B of 14 B". It now keeps the total of the whole job.
- After saving a file in the editor, the file list shows its new size and time.
- **Extract** for an archive inside another archive now offers the folder of the outer archive. Before, it
  offered a folder inside the archive, where nothing can be written.
- A server without a saved password asks once when two parts of the app sign in at the same time,
  such as the file list and the terminal. Before, it asked twice, and the second one failed with
  "Credentials changed. Sign in again." Cancelling the question now ends both. A job that waited
  for it pauses, and **Resume** signs in. The question does not come back until you choose **Retry**
  or **Resume**, or open the folder again. A WebDAV server that lets anyone open its top folder can
  still ask twice.
- If you cancel the sign-in question of a copy, move, deletion, new archive or extraction, or don't answer
  it within 10 minutes, the job pauses and **Resume** asks again. Before, it failed or ended with problems.
  If that happens in the middle of an upload, or while a folder is created on the server, that item can
  still end as a problem after **Resume**. Its source is kept.
- A file, folder or link with a backslash in its name keeps that name in a new ZIP archive.
- A new ZIP archive with a password reports a file whose name ends with a backslash as not added.
- The editor never finished colouring an HTML or XML file with a slash in an unusual place inside a tag, such
  as `<a href=/page>`, and kept the processor busy. It now colours such files.

## [1.0.1] - 2026-12-29

Updating from 1.0.0 or 0.2.1 keeps your settings, connections, drafts and home folder. Linux in the terminal
is the same as in 1.0.0.

### Security

- A specially made archive could crash 1.0.0 when you opened it. No file is lost by that.

### Changed

- Extracting an archive with thousands of files is much faster. Each file took longer than the one
  before.
- When Compress makes an archive with so many files that the app may be unable to open it again, the
  job's result says so.
- If the connection to a server is lost while a copy or move replaces a file there, the job now
  reconnects and puts the old file back under its name where that is safe. It tries for about two
  minutes, then it pauses, and **Resume** tries again. Before, you had to rename a hidden file by hand.
- On servers that can replace files when they rename one, such as SFTPGo, the old file is no longer
  put back after a lost connection or a restart, because the new file could still arrive and replace
  it. Both files stay, and the job's result names them and says which is the old one.
- The app's fish is now built with its C files in a fixed order, so two builds of the same version
  give the same program. fish itself works as before.

### Fixed

- Archives with many files open and extract. Until now about 3,000 files in a ZIP, 4,500 in a 7z and
  5,500 in a TAR were safe. On most phones you can now open a ZIP with about 25,000 files and a 7z or
  TAR with about 50,000, and extract about 14,000 at once. For more, extract the archive in parts.
- Archives whose contents are larger than 8 GiB open, and extract after you raise the limit in the
  extract dialog. The message now says so.
- **Cancel** usually stops reading an archive within about a second, also while the app still makes the list of
  its files or passes over a large file. Leaving the folder, or closing or changing the
  tab, stops the opening of an archive. Before, the reading went on unseen until its end.
- A copy or move goes on after a restart of the phone. Before, it could refuse all remaining files
  with "Source changed before copying. Source kept.", or pause with "Recovery uncertain" after every
  **Resume**, although nobody had changed anything. This also works for jobs that 1.0.0 started, that
  still waited for their turn, or that use folders under `/sdcard`. If the destination folder really
  is another one or is missing, the job now says so and what to do.
- After a restart of the phone, **Recovery drafts** could refuse to put back the original of an
  interrupted save.
- In a tab with a shell, "Waiting for the shell prompt" could stay after you tapped a folder that you
  may not open. It now ends by itself, and a message says why the shell did not go there.
- Turning the phone or changing the font size could overwrite the last line of output in the terminal,
  or show the first line of a long command twice. In fish this no longer happens,
  but after several quick changes a line can still show twice.
- With a large font, the phone on its side and the keyboard open, the menu for Android and Linux hid
  its last line. What each shell does now stands beside its name there.
- The `>_` key is red while Linux is chosen, like the Terminal button. It was always green.

## [1.0.0] - 2026-12-28

Updating from 0.2.1 keeps your settings, connections, drafts and home folder.

### Security

These are weaknesses of 0.2.1.

- A program in the terminal, also on an SSH server, could change the clipboard unnoticed. The app
  now says when one does, and a terminal that is not on screen can't change it. A program that only
  asks for the clipboard no longer empties it.
- When you opened an archive inside an encrypted archive, a copy without that encryption could stay
  in the app's private storage for a long time. It is now deleted when nothing uses it any more.
  Going back into that archive makes the copy again.
- Deleting a connection left the copies of its archives in the app's private storage. They are now
  deleted with it, or as soon as no unfinished job or copied item needs them.
- Files that commands left in the terminal's temporary folder stayed there. The temporary folders,
  also `/tmp` in the Linux terminal, are now cleared when no local shell runs. Keep files that you
  still need in the home folder.

### Changed

- The page **View** is now **Settings** and holds all settings, in groups that open and close:
  View, Editor, Copy and move, Cache, Remote, About and Storage access. Only View is open at the
  start.
- **Tabs** now opens one list with your places, bookmarks and tabs. A tab is listed under the place
  or bookmark it is at. Tap one to open a tab there or go to its tab. If it has several tabs, a tap
  opens or closes their list. The plus button adds a tab.
- Hold a place or bookmark for a menu: show it beside the active tab, see its details, open the
  connection settings, or remove the bookmark.
- **Split view** moved from the tabs list to the three-dots menu of a folder.
- The screen **Locations & access** is gone. Places and bookmarks are in the tabs list, all-files
  access and document folders in **Settings → Storage access**, connections in **Settings →
  Remote**, and recovery drafts in **Settings → Editor**.
- Adding a document folder, or opening one or a server from Settings, shows it in Explore.
- **Copy to…** and **Move to…** are now **Copy**, **Cut** and **Paste**. Copy or cut what you
  selected, open the folder where it should go, and tap **Paste**. The dialog that asked for a
  destination is gone.
- The bar below the files is always there and the same for lists and grids: **Selection**, Copy,
  Cut, Paste, Delete, More and Info. A button you can't use is grey. With two folders on screen,
  the bar belongs to the active one, and touching a folder makes it active. The two folders now
  keep their places when you do that.
- Extracting an archive, or copying files out of an opened one, writes in larger pieces. This
  should cost less time when Android's shared storage is slow. Before, a small ZIP could then take
  minutes.
- The local shell is now fish instead of zsh. It suggests commands as you type. Your home folder is
  kept, with your `.zshrc`, but fish does not read that file: put settings in
  `~/.config/fish/config.fish`.
- Commands you type in a local terminal are now saved on the phone. Up or Ctrl-R searches them, and
  Enter puts the chosen one on the line without running it. Start a line with a space to keep it out.
  Until now the history was lost when the shell closed. If your own `.zshrc` saved one, run
  `HISTFILE=~/.zsh_history atuin import zsh` with the name of your file to take it over.
- **Pause** and **Cancel** take effect inside a file while you extract, and **Cancel** also while
  you create a TAR archive. On a server, Pause can still wait for up to 4 MB.
- A cancelled job shows **Cancelling…** until it has really stopped changing files. Before, it
  could show **Cancelled** after 35 seconds while it was still writing.

### Added

- A small Linux in the terminal, without root access. To choose it, tap **Terminal**
  again while a local terminal is open, or swipe left on the line with the folder. A swipe to the
  right goes back to Android. A robot or a penguin at the end of that line shows which one runs.
  It has the same home folder, history and shell. Install programs with `apk add`, or run
  `sh ~/recommended-install` for git, Python and Bun. An update of Linux keeps your home folder and
  replaces everything else in it. `restore-programs` then installs your programs from `apk` again.
- The app can now see which name servers the current network uses. Linux needs them.
- **Settings → Copy and move** sets what a copy or move starts with: keeping modification times,
  keeping permissions, and verifying copies by SHA-256.
- What you copied or cut waits in a line above the bar, and after the first paste as a number on
  **Paste**. Tap the line or hold Paste to see the items, change the three settings for them, or
  cancel. Copied items can be pasted more than once, cut items once. They are forgotten when the
  app is closed completely or Android ends it.
- Paste first checks every item. If some were changed or deleted, or can't be read, it names them
  and asks before it starts.
  If the destination folder is replaced after that check, nothing is pasted. SFTP and WebDAV
  servers don't tell such a folder from the old one, so there the paste goes on.
- Pasting copied items into the folder they are in makes a second copy under a new name.
- Tap **Selection** to see everything that is selected, untick items, or deselect all.

### Fixed

- On storage where a new file has to be copied to its final name, a job that was stopped could
  leave an empty file there without naming it in the result.
- A cancelled move that was stuck in its last step on shared storage could still replace a file
  that a later job had put under the same name. While it is stuck, other jobs now refuse that name,
  and so do saving in the editor and renaming.
- A move could remove a file that another app had edited at the last moment, if the storage reports
  times only to the second and the size stayed the same. Moving files from a server now takes at
  least 3 seconds. The same goes for files on the phone that were changed just before.
- A job that was stopped a second time while it put an original back could never go on.
- The result names the hidden `.fx-stage-` copy in more cases: when a file could not get its final
  name, also after a lost connection, and when the destination folder was renamed in the meantime.
- If the connection is lost just after a job was resumed, the result still names the hidden
  original of a file that was being replaced.
- When replacing a file stops halfway, for example because the connection is lost, the result now
  says which hidden file is the old one and which is the new one, how to show them, and that you
  can rename one of them if the file is missing. If the new file was never finished, it says that
  the old one was not replaced.
- In an open job, tap the error to copy it, as with a result.
- A new folder is named in the result if the app was closed before the job had recorded it.
- A folder on a WebDAV server that was listed within a second of a change in it can be deleted,
  copied or moved without **Refresh**.
- Before a move or delete removes a document on Android's own storage, it checks once more that no other
  file has taken its place.
- Opening unsaved changes from the list first settles a save that was interrupted, so you can
  save to the same file again. If that save did finish, the saved file opens.
- The unsaved changes you pick from the list are always the ones that open, also after another
  editor kept newer ones for the same file.
- When unsaved changes to a file change while it is being saved, the message says to save again
  instead of telling you to look for an interrupted save.
- Large files in encodings such as ISO-2022-JP can be saved in place. They were reported as
  changed elsewhere and too large to check.
- Files with long names keep their extension when shared or opened in another app, and long names
  in scripts such as Chinese or Japanese no longer fail.
- When two items in a folder have the same address, the row shows the details of the one that
  rename, delete and other actions reach.
- A thumbnail damaged by a power loss is made again instead of showing blank rows. Stored
  thumbnails from 0.2.1 are made again once.
- An APK no longer shows the icon of another APK with the same modification time.
- If a server drops the connection while an archive job is paused, the job goes on after you resume
  it: it extracts that file again, or starts the new archive again. It doesn't do this where the broken
  upload could still appear on the server, as on some WebDAV servers. The result then names the file
  to look for.
- If a source file changes in a pause while it is being added to an archive, the job stops and says
  so. Before, the archive could hold a mix of the old and the new file.
- If Android closed the app while a file that could not be replaced was being put back, the
  original stayed under a hidden `.fx-backup-` name. The job now puts it back when it goes on,
  unless another file has taken its name. The result also names the spare `.fx-stage-` copy.
- If a card was taken out during an interrupted delete or move, the job could report a file as
  deleted that is still on the card. It now pauses. Put the card back, then choose **Resume**.
- A copy or move from a server to the phone starts a file again if the server closed the
  connection during a pause. Before, that file failed.
- Deleting or moving a folder that holds two hard links to one file removes both.
- **Search** uses what is in the form when you tap it. A letter typed just before could be missed.
- **Connection settings…** in a folder on a server opens that server instead of the list.
- When an SFTP or SMB server stops answering, the message says so. Before, it said that the server
  had refused or the connection was lost.
- **Reset tab to defaults** also shows when the grid is all that differs.
- A binary file named `.txt` shows its icon instead of a thumbnail full of symbols.
- The files no longer move down and up again while thumbnails load.
- If all-files access is still off after **Grant**, the yellow bar says where to find it in Android's
  settings.
- Changing the certificate of a WebDAV connection no longer clears the password you typed.
- **Go to local path…** on a server says that it opens a folder on the phone.
- With the phone on its side and the keyboard open, the terminal keeps a few lines. The bottom bar, the
  folder line and, if needed, a row of keys are left out until the keyboard closes. What you type
  always goes to the terminal. Before, it could press the app's buttons.
- After the phone is turned, old lines in the terminal are in most cases no longer joined with lines
  they don't belong to. The line with the cursor keeps the text to the right of the cursor.
- With the phone on its side and large text, dialogs scroll as a whole, so that you can read every
  question and reach its buttons. Before, the text between title and buttons could be out of reach.
- With the phone on its side and the keyboard open, you can scroll to the buttons of a dialog such as
  **Rename**. Before, they were behind the keyboard.
- An archive inside a password-protected ZIP asks for the password when it needs it. Before, it said
  to enter the password first, and there was no way to do that.
- A screen reader says which format is chosen when you create an archive.
- The labels of the bottom bar no longer touch each other with large text.
- TalkBack reads each choice in the archive dialogs once, together with its name.
- When the same message appears twice in a row, you can see, and TalkBack reads, that it is a new one.

## [0.2.1]

First public release: a file manager and terminal for Android 15 and later on 64-bit ARM
devices. It needs no root.

**This is an alpha version.** It has been tested on few devices, and the full test on a phone has
not finished yet. Keep backups of files that matter.

### Browsing

- Lists with type and permissions, link count, owner, group, size, modification time and
  link target. You choose the fields, the sort order, and the size and time formats, and can
  save them as presets.
- A grid view for each tab, with four columns.
- Thumbnails for images, videos, PDFs, APKs, text files and audio cover art.
- Tabs, two folders side by side, bookmarks, and a full path in which you can tap any folder.
- Search by name, type, size, age and text inside files.
- File details, permissions, links, and SHA-256 and SHA-512 checksums.

### Storage

- Shared storage and document folders.
- SFTP, SMB 3 and WebDAV over HTTPS.
- ZIP, 7z, TAR, TAR.GZ, TAR.XZ and TAR.BZ2 archives open like folders, including
  password-protected ZIP and 7z. You can create ZIP, with AES-256 encryption if you want it,
  TAR, TAR.GZ and TAR.XZ.

### Copying, moving and deleting

- File operations run as jobs. You can pause, resume or cancel them and see the result for
  each item. Unfinished jobs are kept when the app stops.
- Nothing is replaced without asking. You choose to replace, skip or keep both.
- When a move has to copy a file, the copy is compared by SHA-256 before the original is
  deleted.

### Terminal

- zsh in the current folder. The shell and the file list follow each other.
- SSH terminals on SFTP connections, with tmux if you want it.
- Extra keys for Esc, Tab, Ctrl, Alt, the arrows and more.

### Editor

- Syntax highlighting, find and replace with regular expressions, go to line and undo.
- Keeps the encoding and line endings, saves drafts of unsaved work, and notices when the
  file changes elsewhere.
- Read-only viewers for large text files and binary files.

### Privacy

- No accounts, advertising, telemetry or crash reports. The app connects only to servers you
  add.
- Passwords and keys are saved only if you ask, and are encrypted on the device.

### Security

Two weaknesses were fixed before this release. They were in earlier source code and
development builds, never in a released version.

- Changing permissions, owner or modification time on an SFTP server followed symbolic links.
  Someone else who can write to the same folder on the server could use a link to redirect the
  change to another file that your account may change. This included the permissions and time
  that the app sets after copying, extracting or saving a file. The app now refuses to make
  these changes to a link and says so. On servers that lack the OpenSSH `lsetstat` extension
  or cannot use it, a link put there between this check and the change is still followed.
- A file name could contain hidden characters that change the direction of text, so that an
  app looked like a picture, for example. The app now shows these characters as codes such as
  `\u202e` in lists, questions and messages, and in the titles of "Open with" and "Share". The
  name itself is not changed.

### Known problems

- If another program changes a file while FileXplorer is moving or replacing it, that change
  can be lost without an error. Don't let anything else write to those files until the job has
  ended. Where file times are only exact to one or two seconds, such as on many SD cards and
  some servers, there is one more case: another program rewrites a file with the same size, in
  the same moment in which the file was last saved. If FileXplorer is replacing or moving that
  file just then, it may not notice, and the new contents are lost.
- If replacing a file is cancelled or interrupted, or storage runs out, the original can be
  left under a hidden name starting with `.fx-backup-`, or a copy under `.fx-stage-` or
  `.fxpart-`. Once the job has ended, its failed items name these files, with one exception:
  when a copy or move breaks off just as the new file gets its name, for example because the
  connection to a server is lost, a spare copy can stay under a `.fx-stage-` name that no
  message mentions. The file you copied or moved is then still in its place. Check every
  hidden file before you delete it. One that a failed item names may be the only copy.
- An interrupted save in the text editor can leave files starting with `.fx-backup-` and
  `.fx-edit-`. To recover it, open the file again, or open **Recovery drafts** under
  **Locations & access**.
- If a job that replaces a file is interrupted twice, for example because Android closes the
  app, and another program deletes the new file in between, the job stays paused with
  "Recovery uncertain. Check completed work before choosing Resume.", and resuming it does not
  help. Cancel it. Its failed items then name the hidden files and their folder. The original
  can be under a name starting with `.fx-backup-`, or already back under its own name, so some
  of the named files may no longer exist. Check them, then start a new job for the rest.
- Android doesn't always report read errors from a failing SD card or USB drive. A copy or
  archive can then say it completed while files are missing, so check the copy before you
  erase the card.
- If a server or storage app returns an old version of a file, a move can delete a newer
  version. Copy instead of moving when something else may be changing the files.
- After a move to a WebDAV server, or to some SFTP servers and document folders, the copy may
  not be fully written to the drive yet. Eject a USB drive or SD card before you unplug it.
- A file that changes while it is being archived can be stored with old and new parts mixed,
  without an error. The job fails only if the file's size changes.
- Without all-files access, Android can hide files in shared storage from the app. Copies and
  archives then leave them out, and the job does not say so. Grant the access before you copy
  or archive a folder that you mean to delete.
- On SFTP servers without usable hard links, a file that another program saves under the same
  name at the same moment can be overwritten. Where a rename replaces files, as on SFTPGo,
  FileXplorer first claims the name with an empty file, and another program can replace that
  file just before the rename. OpenSSH can miss a name taken between its own check and its
  rename. The same can happen when you rename or move a file within the phone's shared
  storage.
- If your account on an SFTP server may not delete files, FileXplorer's empty test files stay
  there. Their names start with `.fx-probe-`.
- Extracting an archive with many files to an SFTP server or a document folder can take
  several seconds per file.
- If the password of an SFTP connection is not saved, and a tab opens its folder and its
  terminal at the same time, the app can ask for the password twice. The terminal then says
  "Credentials changed. Sign in again." and "Could not connect". Tap **Reconnect**.
- On a WebDAV server such as Apache, the app can refuse to delete a folder that it listed
  within about a second of a change in it, for example a folder you just made or copied a file
  into. The message starts with "Nothing was deleted. Item changed." Nothing is lost.
  **Retry** doesn't help: close the message, tap **Refresh** and delete the folder again. A
  copy or move of a folder can also fail if you start it that soon. Start it again.
- If an SFTP server stops answering on an open connection, the app says "The server refused to
  do this" after a while. Check the server and the network, then try again.
- Turning the phone can overwrite the last line of output in the terminal. Run the command
  again to see it.
- In a tab with a shell, "Waiting for the shell prompt" can stay after you tap a folder that
  you may not open. Tap **Cancel**.

### Known limits

- There is no trash. Deleting is permanent. Deleting a folder on a WebDAV server or in a
  document folder can also remove files that are not listed, or that are added while the
  delete runs.
- Without root, Android hides other apps' private files and some system folders.
- Files in document folders cannot be replaced or saved in place. The app offers to keep both
  or save a new file.
- If you choose **Replace** while moving a file from a server or a document folder, the file is
  copied and the original stays where it was. The job's results say so. Delete the original
  yourself once you have checked the copy.
- Moving files within one server or one document folder copies them through the phone.
  Moving a folder that is in a document folder or on a WebDAV server leaves the source
  folders there. The job can still end as **Completed**, and its results say "Source folder
  kept". Files that were skipped or kept are still in those folders, so delete a folder
  yourself only after checking that it is empty.
- An interrupted copy cannot carry on from the middle of a file. The app starts that file
  again or reports it as failed, and keeps the original. A paused copy can fail if the server
  closes the connection in the meantime.
- Android limits how long jobs may run in the background. A long job can pause until you open
  the app and resume it.
- You can open in, or share with, other apps up to 512 MiB of files in an hour. Files in
  document folders do not count.
- Search lists the first 5,000 matches and counts the rest. It searches only the first 8 MiB
  of each file's contents.
- Some SFTP servers, such as rclone's, give FileXplorer no safe way to claim a file name. It
  does not create, copy, save or rename files there, and says that no file was changed.
- If an SFTP server can't guarantee that a new name is free, a move to it from a server or a
  document folder copies the file and keeps the original. The job's results say why.
- Writing and deleting files over WebDAV needs strong ETags.
- SMB 1 and 2, SMB guest access, WebDAV over plain HTTP, and SSH sign-in with a second factor
  are not supported.
- Thumbnails for images, videos and PDFs up to 25 MiB on servers cannot be turned off. They
  download part or all of each file you scroll past, on mobile data too.
- Symbolic links are not extracted to shared storage, document folders or servers. Links that
  point outside the destination folder and special files are never extracted. The job then
  ends as **Completed with problems**. Its results name up to 400 of the missing items and
  count the rest. Check them before you delete the archive. A hard-linked file in a TAR
  archive becomes a separate copy where hard links are not possible.
- Archives cannot be changed once created. RAR and multi-part archives are not supported.
- SSH terminals do not follow the file list, and Android may end them in the background. The
  local shell does not save its history.

[Unreleased]: https://github.com/muntedcrocodile/filexplorer/compare/v1.1.1...main
[1.1.1]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v1.1.1
[1.1.0]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v1.1.0
[1.0.1]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v1.0.1
[1.0.0]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v1.0.0
[0.2.1]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v0.2.1
