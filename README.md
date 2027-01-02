<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A file manager and terminal for Android. Browse the files on your phone, on your servers
and inside archives, and open a real shell in any local folder.

It is free software, has no ads or tracking, and does not need root. It runs on Android 15
or later, on 64-bit ARM phones and tablets. Get it with [Obtainium or as an APK](#install).

Keep backups of files that matter, and read the [known limits](#known-limits) first.

Version 1.0.0 was tested on one 64-bit ARM phone with its file jobs, archives, the editor, the
terminal and Linux. It ran Android 17, on a userdebug build of LineageOS, not the maker's own
system. Test servers: OpenSSH, Samba and Apache (WebDAV); for SFTPGo and rclone only connecting and
opening a file. The update from 0.2.1 was tested with builds signed with a test key. On GrapheneOS
only the terminal with fish and Linux was tried, with an earlier test build. Not tried: TalkBack and
other phones. The notes of [1.0.1](docs/releases/v1.0.1.md), [1.1.0](docs/releases/v1.1.0.md) and
[1.1.1](docs/releases/v1.1.1.md) say what was tested again for those versions.

<!--
Screenshots: remove this comment's markers once the files exist.

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01-list.png" width="200" alt="A folder in the list view, with permissions, owner, size and time for each item">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02-grid.png" width="200" alt="A folder of photos in the grid view">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/03-terminal.png" width="200" alt="The terminal, with two rows of extra keys">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/04-job.png" width="200" alt="A copy job showing its progress">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/05-editor.png" width="200" alt="A source file open in the editor">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/06-archive.png" width="200" alt="The contents of an archive shown as a folder">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/07-connections.png" width="200" alt="The list of saved server connections">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/08-search.png" width="200" alt="Search results">
</p>
-->

## Features

- **Terminal.** Each tab in a local folder can run the fish shell there, and the shell and the
  file list follow each other when you change directory. fish suggests commands as you type, and
  Up or Ctrl-R searches the saved history. Tap **Terminal** again and choose **Linux** for a small Linux
  system in which you can install programs such as git and Python, without root access. Extra keys give you Esc, Tab, Ctrl, Alt, the
  arrows and more. SFTP connections can open an SSH terminal on the server, optionally in
  tmux.
- **Browsing.** One list of places, bookmarks and open tabs, a split view of two folders, and a
  path bar where you can tap any parent folder. Lists can show permissions, owner, size, time and link target. Sort
  by name, size, time, type and more, and save your view settings as presets.
- **Grid and thumbnails.** Switch any tab to a grid. Images, videos, PDFs, APKs, text files
  and album art get thumbnails, in lists too. On servers, only images, videos and PDFs do.
- **Servers and other storage.** SFTP, SMB 3 and WebDAV over HTTPS, and folders from other
  apps through Android's folder picker.
- **Copy, cut and paste.** Copy or cut files in one folder and paste them in another, also
  between the phone and servers. You can also copy files out of an archive. Paste first checks
  whether the files have changed.
- **File operations.** Copy, move, delete, checksum, extract and compress run as jobs that
  you can pause, resume or cancel. **Jobs** shows up to 500 results per job, with failures and
  skipped items first. If a name is taken, you choose replace, skip or keep both. When a move has to copy a file, the copy is compared
  by SHA-256 before the original is deleted.
- **Archives.** Open ZIP, 7z, TAR, TAR.GZ, TAR.BZ2 and TAR.XZ like folders, including
  password-protected ZIP and 7z. Create ZIP (optionally with AES-256 encryption), TAR,
  TAR.GZ and TAR.XZ.
- **Text editor.** Syntax highlighting, find and replace with regular expressions, go to
  line, undo and redo. It keeps the encoding and line endings of text it can open, saves drafts,
  and notices when the file changes elsewhere. Large files can open read-only. Binary files and
  some older text encodings open in the hex viewer, where you cannot choose an encoding.
- **Search.** Find files by name, type, size, age or the UTF-8 text inside them.
- **File details.** Change permissions, create links, and see inode, device and block
  information where the storage provides it.

## Install

**With [Obtainium](https://obtainium.imranr.dev/)**, which also keeps the app up to date:
choose **Add App** and enter

```
https://github.com/muntedcrocodile/filexplorer
```

**By hand:** download `filexplorer-arm64-v8a.apk` from the
[latest release](https://github.com/muntedcrocodile/filexplorer/releases/latest) and open
it. `SHA256SUMS` in the same release lists its checksum.

To check that an APK comes from this project, use `apksigner` from the Android SDK build
tools:

```bash
apksigner verify --print-certs filexplorer-arm64-v8a.apk
```

The certificate SHA-256 digest must be:

```
344e47937316c321bf109ee69cbe22e90357ff6f541f197bb5fa0f0c64ba0ee3
```

The package name is `dev.muntedcrocodile.filexplorer`.

## Permissions

| Permission | Why, and when | Without it |
|---|---|---|
| All files access | To list and change shared storage. You grant it in Android's settings, which open only when you tap **Grant** in a shared folder, or the button for it under **Settings → Storage access**. | Shared storage may look empty or incomplete. Folders from the folder picker, servers and the app's own folder still work. |
| Notifications | To show running jobs and terminals, and jobs that need your choice or had problems. Android asks once, the first time you open **Jobs** or a local terminal. | Jobs and terminals still run. Follow jobs in the app instead. |
| Network | To reach the servers you add. Granted at install. Some systems, such as GrapheneOS, let you turn it off. | Servers, and terminal commands that use the network, do not work. Everything on the phone does. |
| Local network, on Android 17 and later | To reach servers on your own network, such as a NAS at home. Android may call it "nearby devices". FileXplorer asks when you open or test a connection that needs it in **Connections**, tap its bookmark, tap **Retry** in its tab or tap **Resume** on a job that waits for it. | Servers on your own network, and terminal commands that use it, do not work. Servers on the internet still do. To change it later, open Android's settings for FileXplorer, then **Permissions** → **Nearby devices**. |
| Foreground service, keep awake | To keep jobs and local terminals running while you use other apps, and to keep the processor awake while a job is working. Granted at install. | You cannot turn these off. |

The folder picker gives access to the folder you choose and nothing else. You can revoke it
under **Settings → Storage access**.

## Privacy

There is no telemetry, advertising or crash reporting. The app connects only to servers
you add, apart from anything you run in the terminal yourself. Passwords and keys are
saved only if you ask, encrypted with a key held in the Android Keystore.
[PRIVACY.md](PRIVACY.md) lists what is stored, where, and how to clear it.

## Known limits

**Problems that can lose files**

- If another program changes a file while FileXplorer is moving or replacing it, that change
  can be lost without an error. Don't let anything else write to those files until the job has
  ended. Where file times are only exact to one or two seconds, such as on many SD cards and
  some servers, there is one more case: another program rewrites a file with the same size, in
  the same moment in which the file was last saved. If you let FileXplorer replace that file
  just then, it may not notice, and the new contents are lost.
- If replacing a file is cancelled or interrupted, or storage runs out, the original can be
  left under a hidden name starting with `.fx-backup-`, or a copy under `.fx-stage-` or
  `.fxpart-`. Once the job has ended, its failed items name these files. Check every
  hidden file before you delete it. It may be the only copy.
- If the connection to a server is lost while a file there is being replaced, there may be no file
  with the normal name for a while. The old and the new file are then both on the server under hidden
  names. FileXplorer tries for about two minutes to reconnect and put the old file back. Then the job
  pauses, and **Resume** tries again. The new file keeps its hidden name, which the job's result tells.
- FileXplorer doesn't put the old file back if another file has taken its name, if the old file was
  changed, or if the server can replace files when it renames one, as SFTPGo does. An archive job doesn't
  put it back either. The job's result names both files and says which is the old one. Turn on **Show
  hidden entries** in **Settings**, check them, and rename the one you want to keep.
- On an SFTP server without hard links, another program that saves a file under the same name at the very
  moment the old file is put back can still lose that file.
- Some WebDAV servers give neither a file's size in the folder list nor its length when it is
  downloaded. If the connection breaks there, that can look like the end of the file. The copy is then
  too short, and a move can delete the original. If the list shows no sizes on your server, copy
  instead of moving, and compare the copies before you delete anything.
- If an archive holds a file with the archive's own name, and you extract it into the archive's folder
  and choose **Replace**, the archive is overwritten while it is being read. Everything not yet
  extracted is lost. Extract into another folder.
- An interrupted save in the text editor can leave files starting with `.fx-backup-` and
  `.fx-edit-`. To recover it, open the file again, or open **Recovery drafts** under
  **Settings → Editor**.
- A job that version 0.2.1 left interrupted twice while it replaced a file, for example because
  Android closed the app, can stay paused after the update with
  "Recovery uncertain. Check completed work before choosing Resume.", and resuming it does not
  help. Cancel it. Its failed items then name the hidden files and their folder. The original
  can be under a name starting with `.fx-backup-`, or already back under its own name, so some
  of the named files may no longer exist. Check them, then start a new job for the rest.
- Android doesn't always report read errors from a failing SD card or USB drive. A copy
  or archive can then say it completed while files are missing, so check the copy before you
  erase the card.
- If a server or storage app returns an old version of a file, a move can delete a newer
  version. Copy instead of moving when something else may be changing the files.
- After a move to a WebDAV server, or to some SFTP servers and folder-picker folders, the copy
  may not be fully written to the drive yet. Eject a USB drive or SD card before you unplug it.
- A file that changes while it is being archived can be stored with old and new parts mixed,
  without an error. The job fails only if the file's size changes.
- Without all-files access, Android can hide files in shared storage from the app. A copy then
  leaves them out, and the job still says **Completed**. Grant the access before you copy a folder
  that you mean to delete. Without it, you also can't cut, paste, delete or create an archive in
  shared storage.
- On SFTP servers without usable hard links, a file that another program saves under the same
  name at the same moment can still be overwritten. Where a rename replaces files, as on
  SFTPGo, FileXplorer first claims the name with an empty file, and another program can
  replace that file just before the rename. OpenSSH can miss a name taken between its own
  check and its rename. The same can happen when you rename or move a file within the phone's
  shared storage.

**Files**

- Delete is permanent. There is no recycle bin. Deleting a folder on a WebDAV server or
  from the folder picker can also remove files that are not listed, or that are added while
  the delete runs.
- An interrupted copy cannot carry on from the middle of a file. The app starts that file
  again or reports it as failed, and keeps the original.
- After a restart, Android can give storage and new files other internal values, although nobody
  changed them. Check unfinished jobs in **Jobs** after a restart.
  - A deletion waits for you to choose **Resume** to confirm the remaining work. If the job
    asks for a new confirmation, select the remaining files and confirm again.
  - Creating or extracting an archive can fail. What was already extracted stays. Start it again.
  - A copy or move can continue after a restart. If a source is missing when the job first
    checks its files, the job can fail. Make the source available and start a new job.
  - A file that a copy or move was to replace can stay as it was. The result says so.
  - If the restart cuts off the upload of a file to a server, or the replacement of a file, the job
    does not finish that file. The result lists names to check. Some of those files may already be gone.
  - **Do this for all conflicts in this job** still holds. The job asks again if the restart came before
    the answer was saved, if the file it had asked about has changed since, or if the job was started in
    1.0.1 or earlier.
  - The editor can say that a file has changed when you open an unsaved draft.
- If you choose **Replace** while moving a file from a server or a folder-picker folder, the
  original is kept. The job's results say so. This also happens when you cancel such a move, start it
  again and replace the files that are already there.
- If the app is stopped while it deletes files, for example because Android closes it, the file that it
  was deleting at that moment can stay after **Resume**. The result names it. Delete it again.
- Moving a folder that is on a WebDAV server or in a folder-picker folder leaves the source
  folders there. The job can still end as **Completed**, and its results say "Source folder
  kept". Files that were skipped or kept are still in those folders, so delete a folder
  yourself only after checking that it is empty.
- Copying or moving to another kind of storage can lose permissions, ownership and
  modification times. Shared storage has no Unix permissions or links.
- Files in folders from the folder picker cannot be replaced or saved in place. Keep both, or
  save a new file.
- Some SFTP servers, such as rclone's, give FileXplorer no safe way to claim a file name. It
  does not create, copy, save or rename files there, and says that no file was changed.
- Changing only upper and lower case in a name, such as `Photo` to `photo`, takes two steps on shared
  storage and SD cards. If the app is stopped in between, the item keeps the name `photo (renaming)`.
  Rename it again to the name you want. The stop can also leave an empty file or folder under `photo`
  or `photo (renaming)`, beside your item. Look which of the two is empty, delete it, then rename again.
- On some servers, such as SFTP servers, FileXplorer can't confirm after the app was
  stopped that a folder the job created or added to is still the same one. The job then
  pauses and names up to five folders. Check that they are the right ones, then choose
  **Resume**: the job uses the folders that are now at these paths. A job with many
  subfolders can need many presses.
- Android limits how long background transfers may run. A long job can pause until you
  open the app and resume it.
- Without root, the app cannot see other apps' private data or change a local file's owner.
- Search checks entries up to 64 levels below the starting folder. Start farther down to search
  deeper folders. It lists the first 5,000 matches and counts the rest.
- Content search reads the first 8 MiB of each file as UTF-8. It skips files that look binary,
  including many UTF-16 files. Search cannot read encrypted files inside an archive. Extract them
  and search the copies. If a file is small enough to open in the editor, you can use **Find** there.
- Other apps cannot open a file in FileXplorer through "Open with" or "Share".

**Servers**

- Very large server folders can fail to open or show only some entries. SFTP and SMB allow up
  to 200,000 entries or 32 MB of listing text, whichever comes first. WebDAV limits the response
  to 10,000 entries and 4 MiB. Split large folders on the server if necessary.
- SMB needs version 3 and an account, not guest access. WebDAV needs HTTPS, and some
  changes also need the server to supply strong ETags.
- If a server stops answering during an upload, **Cancel** can take about 30 seconds. The result names
  the hidden copy that may be left on the server.
- Copying many small files to an SFTP server can take several seconds per file.
- SFTP cannot rule out that another user on the server swaps part of a path between the
  app's check and its use of the file.
- If a WebDAV server lets anyone open its top folder and its password is not saved, the app can
  ask for the password twice when two of its parts open the server at the same time.
- To make thumbnails, the app reads the images, videos and PDFs you scroll past in a
  server folder, up to 25 MiB each, on mobile data too. This cannot be turned off.
- Content search checks the first 8 MiB of each file. The server can send more data if the
  connection reads ahead.

**Terminal**

- The Android terminal has fish and the commands Android itself includes. Programs can be
  installed only in the Linux terminal.
- Working with many files is slower in Linux than in the Android terminal. Folders that only
  Android can show are refused there.
- When an update of the app brings a new Linux system, files in your home folder stay. Everything else
  in Linux is replaced, including programs you added and changes in folders such as `/etc` and
  `/usr/local`. The Linux terminal tells you which programs are missing, and `restore-programs` installs
  those from `apk` again, and Bun. Keep your own scripts and programs from pip or npm in your home folder.
- git in Linux trusts repositories on shared storage, `/storage` and `/sdcard`, although Android and not
  you owns their files. Other apps with access to your files can change these repositories, and a
  repository can make git run programs. To check the owner again, delete the lines in `/etc/gitconfig`.
- SSH terminals do not follow the file list, and Android may end them while the app is
  in the background. SMB, WebDAV, folder-picker folders and archives have no terminal.
- In shells other than fish, for example bash on an SSH server, turning the phone while a command is
  typed can overwrite the last line of output or show the first line of the command twice. In fish a
  line can show twice after several quick changes.

**Archives**

- Before you extract an archive from a server, the app may ask to copy it to the phone first. If the app is
  stopped during that copy, the job cannot go on, and asks you to cancel it and start a new extraction.
  Once the copy is complete, **Resume** goes on.
- Archives are read-only once created. RAR is not supported, and new 7z archives cannot
  be created. An encrypted ZIP hides the contents of its files but not their names.
- Symbolic links are not extracted to shared storage, folder-picker folders or servers. Links
  that point outside the destination folder and special files, such as pipes, are never
  extracted. The job then ends as **Completed with problems**, and its results name what is
  missing, up to 400 items. Check them before you delete the archive.
- To extract an archive whose contents are larger than 8 GiB, raise the limit in the extract
  dialog. Such an archive can take a long time to open if it is a compressed TAR, because the app has
  to read all of it.
- How many files an archive can have depends on the phone's memory and the length of the paths. On most
  phones you can open a ZIP with about 25,000 files and a 7z or TAR with about 50,000, and extract about
  14,000 at once. Phones with little memory manage half of that. For more, open the archive and extract
  it in parts. If it can't be opened, the message is "Stopped: archive exceeds the index memory limit".
  Compress can make an archive with more files than that, and then says so. It is not damaged: extract
  it with another app or, if it is a ZIP without a password, with `unzip` in the Linux terminal.
- A hard-linked file in a TAR archive becomes a separate copy where hard links are not possible,
  so it takes up its full size again.
- Extracting an archive with many files to an SFTP server or a folder-picker folder can take
  several seconds per file.

## Build from source

You need Linux on x86_64, JDK 17, Python 3.12 or later, common build tools such as make and
GCC, and the Android SDK, NDK and CMake. Install the versions listed in the
[build guide](docs/development.md), set `ANDROID_HOME`, then run:

```bash
./gradlew :app:assembleDebug
```

## More

- [Changelog](CHANGELOG.md)
- [Contributing](CONTRIBUTING.md)
- [Reporting a security problem](SECURITY.md)
- [Specification](docs/specifications/filexplorer-v1.md), [agreed functionality](docs/functionality.md),
  [architecture decisions](docs/adr/) and [glossary](GLOSSARY.md)

## Licence

FileXplorer is free software: you can redistribute it and/or modify it under the
terms of the GNU Affero General Public License as published by the Free Software
Foundation, either version 3 of the License, or (at your option) any later version.
See [LICENSE](LICENSE).

Bundled components keep their own licences. See **About & licences** in the app, the
[editor notices](app/THIRD_PARTY.md) and the [terminal notices](terminal/THIRD_PARTY.md).
The editor is Sora Editor, and [this page](docs/adr/0017-distribute-sora-editor-with-corresponding-source.md)
links to its source and explains how to rebuild the app with a changed copy.
