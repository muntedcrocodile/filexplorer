# Changelog

Changes that a user of FileXplorer would notice. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

"Document folder" below means a folder you add through Android's folder picker, for example
from another storage app.

## [0.2.1]

This version fixes two security weaknesses in 0.2.0, and several ways to lose or miss files.
Please update.

### Security

Both weaknesses are in 0.2.0.

- On SFTP servers, changing permissions, owner or modification time followed symbolic links.
  Someone else who can write to the same folder on the server could use a link to redirect the
  change to another file that your account may change. This also affected the permissions and
  time that FileXplorer sets after copying, extracting or saving a file. FileXplorer now
  refuses to make these changes to a link and says so. On servers that lack the OpenSSH
  `lsetstat` extension or cannot use it, a link put there between this check and the change is
  still followed.
- A file name could contain hidden characters that change the direction of text, so that an app
  looked like a picture, for example. FileXplorer now shows these characters as codes such as
  `\u202e` in lists, questions and messages, and in the titles of "Open with" and "Share". The
  name itself is not changed.

### Fixed

- Extracting or compressing now ends as **Completed with problems** when something was left out,
  such as a link that the destination cannot store, a link that cannot be read, or a special
  file. The job's results name what is missing. Before, the job could say **Completed**. Items
  that you chose to skip do not count as problems.
- Extracting a selected folder now also names the items in it that were left out because of an
  unsafe name.
- In the text editor, **Find** no longer hangs on a regular expression with a very wide character
  range, such as `[À-힣]`, or on a few rare Cyrillic letters. It asks you to turn on
  **Match case** instead.
- **Find** in the text editor refuses regular expressions that are too large, such as
  `((a{1000}){1000}){1000}`, instead of running out of memory. Plain text to find is limited to
  8192 characters.
- On SFTP servers that replace an existing file even when asked not to, copying, moving, saving
  or renaming a file could overwrite one that FileXplorer didn't show. FileXplorer now tries out
  what the server refuses, with its own empty files, and uses only requests that protect
  existing files.
- If storage runs out while a file is being replaced, FileXplorer now puts the original back, or
  tells you the name and folder of its backup, even after a restart.
- With very large text and the phone held sideways, the question about a file that already exists
  showed only its title and buttons. The rest can now be scrolled into view.
- Copy and checksums work again for files in an opened archive that has a password, or that is
  on a server or in a document folder. If a job needs the archive's password and doesn't have
  it, for example after the app restarted, it asks for it. If the archive has changed or its
  copy is gone, the job says so and doesn't mix two versions.
- Extracting an archive to a server or a document folder takes less time per file, most of all
  on a slow connection and in deep folders.
- Extracting to, and creating an archive on, a WebDAV server that doesn't return an ETag after an
  upload, such as Apache, now works. Before, the job stopped with "Cannot verify staged upload".
- A finished extraction no longer shows fewer items than its total, such as "400/409 items",
  when nothing is missing.
- A folder no longer says "Empty folder" when it was listed only in part or needs all-files
  access. A folder that cannot be listed offers a way on, such as **Retry** or its connection
  settings.
- Search could end early at a folder it could not read. It now goes on, lists the places it could
  not search, and says when it searched only the first 8 MiB of a large file. A size it does not
  understand is refused instead of ignored.
- The second tap of a double tap on a question no longer reaches the file list behind it, where
  it could open a file.
- While loading thumbnails, FileXplorer could send a wrong WebDAV password twice. It now sends it
  once, so an account is not locked sooner than necessary.
- A broken picture or video on a server is now marked with "!" and counted as failed, as on the
  phone. Before, it showed a plain icon.
- Scrolling quickly through a folder with thousands of files no longer fills the memory with
  thumbnails that wait to be stored.
- Leaving a large document folder now stops reading it.

### Changed

- Search keeps its results when you open one of them, until you start a new search, close the
  tab or change its connection. If all tabs together hold more than 10,000 matches, the oldest
  searches are dropped. It lists the first 5,000 matches and counts the rest.
- **Jobs** lists failed and skipped items first, and has an **Answer…** button on a job that waits
  for your choice.
- FileXplorer asks before it revokes access to a folder, replaces or deletes a preset, or clears
  finished jobs that hold failures or checksums.
- **Compress** is now called **Create archive**. In an opened archive, actions that cannot work
  there are no longer offered.
- Screen readers get names for the actions of a list row, headings on pages, and the result of a
  search. The path and the selection bar stay usable with large text.
- Hard-linked files in TAR archives are now extracted as separate copies to shared storage,
  document folders and servers. Before, they were left out.
- Some SFTP servers, such as rclone's, give FileXplorer no safe way to claim a file name. It no
  longer creates, copies, saves or renames files there, and says that no file was changed.
- If an SFTP server can't guarantee that a new name is free, a move to it from a server or a
  document folder copies the file and keeps the original. The job's results say why.
- Copying or moving to, or saving on, SFTP servers no longer needs the OpenSSH `posix-rename`
  extension.

### Known problems

- On SFTP servers without usable hard links, a file that another program saves under the same
  name at the same moment can still be overwritten. Where a rename replaces files, as on
  SFTPGo, FileXplorer first claims the name with an empty file, and another program can replace
  that file just before the rename. OpenSSH can miss a name taken between its own check and its
  rename.
- If your account on an SFTP server may not delete files, FileXplorer's empty test files stay
  there. Their names start with `.fx-probe-`.
- Extracting an archive with many files to an SFTP server or a document folder can still take
  several seconds per file.
- The problems and limits listed under 0.2.0 still apply, except those named above as fixed or
  changed.

## [0.2.0]

First public release: a file manager and terminal for Android 15 and later on 64-bit ARM
devices. It needs no root.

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

### Known problems

- Hard-linked files in TAR archives are not extracted to shared storage, document folders or
  servers. The job can still say **Completed**. Open its results and look for skipped items
  before you delete the archive.
- If replacing a file is cancelled or interrupted, the original can be left under a hidden
  name starting with `.fx-backup-`, or a copy under `.fx-stage-` or `.fxpart-`. Once the job
  has ended, its failed items name them. Check them before you delete anything, because one
  may be the only copy.
- If storage runs out while a file is being replaced, the original can be left under a hidden
  name. The job then fails with "Could not save the job checkpoint" and does not tell you
  about that file. To get it back, free some space, turn on **Show hidden entries** in
  **View**, and look in the destination folder for a name starting with `.fx-backup-`. Check
  that it is your file, then rename it to its old name. If a file with the old name is already
  there, compare the two before you delete either.
- Android doesn't always report read errors from a failing SD card or USB drive. A copy
  or archive can then say it completed while files are missing, so check the copy before you
  erase the card.
- If a server or storage app returns an old version of a file, a move can delete a newer
  version. Copy instead of moving when something else may be changing the files.
- After a move to a WebDAV server, or to some SFTP servers and document folders, the copy may
  not be fully written to the drive yet. Eject a USB drive or SD card before you unplug it.
- A file that changes while it is being archived can be stored with old and new parts mixed,
  without an error. The job fails only if the file's size changes.
- On some SFTP servers, including rclone's, copying, moving, saving or renaming a file can
  overwrite an existing file with the same name, even one that FileXplorer didn't show. Check
  the destination folder in another program first, and keep a backup of important files. On
  other servers, such as SFTPGo, renaming a file can overwrite one that another program
  creates at the same moment.
- Items cannot be copied out of an archive that has a password, is on a server, or is in a
  document folder. The copy fails with "… is password protected" or "Copy … to app storage
  before opening it", and **Retry** does not help. Use **Extract** instead. It writes into the
  folder that holds the archive, by default into a new folder. If the archive has no password,
  you can also copy it to the phone and open it there. Archives without a password on WebDAV
  servers that supply strong ETags are not affected.
- Extracting an archive is slow on an SFTP server or in a document folder. In tests it took
  about 10 seconds per file, so 400 files took more than an hour. All files were complete.
- In the text editor, **Find** can hang on a regular expression with a very wide character
  range, such as `[À-힣]`, unless **Match case** is on.
- With very large text (2x) and the phone held sideways, the question about a file that
  already exists shows only its title and buttons. The details of the two files, the path and
  **Do this for all conflicts in this job** cannot be scrolled into view. Turn the phone
  upright before you answer.

### Known limits

- There is no trash. Deleting is permanent. Deleting a folder on a WebDAV server or in a
  document folder can also remove files that are not listed, or that are added while the
  delete runs.
- Without root, Android hides other apps' private files and some system folders. Without
  all-files access it also hides other files in shared storage, and copies and archives leave
  them out.
- Files in document folders cannot be replaced or saved in place. The app offers to keep both
  or save a new file.
- If you choose **Replace** while moving a file from a server or a document folder, the file is
  copied and the original stays where it was. The job's results say so. Delete the original
  yourself once you have checked the copy.
- Moving files within one server or one document folder copies them through the phone.
  Moving folders that are in a document folder or on a WebDAV server leaves the empty source
  folders.
- An interrupted copy starts the unfinished file again. A paused copy can fail if the server
  closes the connection in the meantime.
- Android limits how long jobs may run in the background. A long job can pause until you open
  the app and resume it.
- You can open in, or share with, other apps up to 512 MiB of files in an hour. Files in
  document folders do not count.
- Copying or moving to, or saving on, SFTP servers needs the OpenSSH `posix-rename` extension. Writing
  and deleting files over WebDAV needs strong ETags.
- SMB 1 and 2, SMB guest access, WebDAV over plain HTTP, and SSH sign-in with a second factor
  are not supported.
- Thumbnails for images, videos and PDFs up to 25 MiB on servers cannot be turned off. They
  download part or all of each file you scroll past, on mobile data too.
- Archives cannot be changed once created. RAR and multi-part archives are not supported.
- SSH terminals do not follow the file list, and Android may end them in the background. The
  local shell does not save its history.

[Unreleased]: https://github.com/muntedcrocodile/filexplorer/compare/v0.2.0...main
[0.2.0]: https://github.com/muntedcrocodile/filexplorer/releases/tag/v0.2.0
