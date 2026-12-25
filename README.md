<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A file manager and terminal for Android. Browse the files on your phone, on your servers
and inside archives, and open a real zsh shell in any local folder.

It is free software, has no ads or tracking, and does not need root. It runs on Android 15
or later, on 64-bit ARM phones and tablets. Get it with [Obtainium or as an APK](#install).

This is an early version that has been tried on few devices. Keep a backup of files that
matter, and read the [known limits](#known-limits) first.

<!--
Screenshots: remove this comment's markers once the files exist.

<p>
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/01-list.png" width="200" alt="A folder in the list view, with permissions, owner, size and time for each item">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/02-grid.png" width="200" alt="A folder of photos in the grid view">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/03-terminal.png" width="200" alt="The terminal running zsh, with two rows of extra keys">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/04-job.png" width="200" alt="A copy job showing its progress">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/05-editor.png" width="200" alt="A source file open in the editor">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/06-archive.png" width="200" alt="The contents of an archive shown as a folder">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/07-connections.png" width="200" alt="The list of saved server connections">
  <img src="fastlane/metadata/android/en-US/images/phoneScreenshots/08-search.png" width="200" alt="Search results">
</p>
-->

## Features

- **Terminal.** Each tab in a local folder can run zsh there, and the shell and the file
  list follow each other when you change directory. Extra keys give you Esc, Tab, Ctrl, Alt, the
  arrows and more. SFTP connections can open an SSH terminal on the server, optionally in
  tmux.
- **Browsing.** Tabs, a split view of two folders, bookmarks, and a path bar where you can
  tap any parent folder. Lists can show permissions, owner, size, time and link target. Sort
  by name, size, time, type and more, and save your view settings as presets.
- **Grid and thumbnails.** Switch any tab to a grid. Images, videos, PDFs, APKs, text files
  and album art get thumbnails, in lists too. On servers, only images, videos and PDFs do.
- **Servers and other storage.** SFTP, SMB 3 and WebDAV over HTTPS, and folders from other
  apps through Android's folder picker.
- **File operations.** Copy, move, delete, checksum, extract and compress run as jobs that
  you can pause, resume or cancel, with a result for each item. If a name is taken, you
  choose replace, skip or keep both. When a move has to copy a file, the copy is compared
  by SHA-256 before the original is deleted.
- **Archives.** Open ZIP, 7z, TAR, TAR.GZ, TAR.BZ2 and TAR.XZ like folders, including
  password-protected ZIP and 7z. Create ZIP (optionally with AES-256 encryption), TAR,
  TAR.GZ and TAR.XZ.
- **Text editor.** Syntax highlighting, find and replace with regular expressions, go to
  line, undo and redo. It keeps the file's encoding and line endings, saves drafts, and
  notices when the file changes elsewhere. Very large and binary files open in read-only
  text and hex viewers.
- **Search.** Find files by name, type, size, age or the text inside them.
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
| All files access | To list and change shared storage. You grant it in Android's settings, which open only when you tap **Grant** in a shared folder or in **Locations & access**. | Shared storage may look empty or incomplete. Folders from the folder picker, servers and the app's own folder still work. |
| Notifications | To show running jobs and terminals, and jobs that need your choice or had problems. Android asks once, the first time you open **Jobs** or a local terminal. | Jobs and terminals still run. Follow jobs in the app instead. |
| Network | To reach the servers you add. Granted at install. Some systems, such as GrapheneOS, let you turn it off. | Servers, and terminal commands that use the network, do not work. Everything on the phone does. |
| Foreground service, keep awake | To keep jobs and local terminals running while you use other apps, and to keep the processor awake while a job is working. Granted at install. | You cannot turn these off. |

The folder picker gives access to the folder you choose and nothing else. You can revoke it
in **Locations & access**.

## Privacy

There is no telemetry, advertising or crash reporting. The app connects only to servers
you add, apart from anything you run in the terminal yourself. Passwords and keys are
saved only if you ask, encrypted with a key held in the Android Keystore.
[PRIVACY.md](PRIVACY.md) lists what is stored, where, and how to clear it.

## Known limits

**Problems that can lose files**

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
- After a move to a WebDAV server, or to some SFTP servers and folder-picker folders, the copy
  may not be fully written to the drive yet. Eject a USB drive or SD card before you unplug it.
- A file that changes while it is being archived can be stored with old and new parts mixed,
  without an error. The job fails only if the file's size changes.
- On some SFTP servers, including rclone's, copying, moving, saving or renaming a file can
  overwrite an existing file with the same name, even one that FileXplorer didn't show. Check
  the destination folder in another program first, and keep a backup of important files. On
  other servers, such as SFTPGo, renaming a file can overwrite one that another program
  creates at the same moment.
- Hard-linked files in TAR archives are not extracted to shared storage, folder-picker folders or
  servers. The job can still say **Completed**. Open its results and look for skipped items
  before you delete the archive.

**Files**

- Delete is permanent. There is no recycle bin. Deleting a folder on a WebDAV server or
  from the folder picker can also remove files that are not listed, or that are added while
  the delete runs.
- An interrupted copy cannot carry on from the middle of a file. The app starts that file
  again or reports it as failed, and keeps the original.
- If you choose **Replace** while moving a file from a server or a folder-picker folder, the
  original is kept. The job's results say so.
- Copying or moving to another kind of storage can lose permissions, ownership and
  modification times. Shared storage has no Unix permissions or links.
- Files in folders from the folder picker cannot be replaced or saved in place. Keep both, or
  save a new file. Some SFTP servers do not allow copying to them or saving on them at all.
- Android limits how long background transfers may run. A long job can pause until you
  open the app and resume it.
- Without root, the app cannot see other apps' private data or change a local file's owner.
- In the text editor, **Find** can hang on a regular expression with a very wide character
  range, such as `[À-힣]`, unless **Match case** is on.
- With very large text (2x) and the phone held sideways, the question about a file that
  already exists shows only its title and buttons. The details of the two files, the path and
  **Do this for all conflicts in this job** cannot be scrolled into view. Turn the phone
  upright before you answer.
- Other apps cannot open a file in FileXplorer through "Open with" or "Share".

**Servers**

- SMB needs version 3 and an account, not guest access. WebDAV needs HTTPS, and some
  changes also need the server to supply strong ETags.
- SFTP cannot rule out that another user on the server swaps part of a path between the
  app's check and its use of the file.
- To make thumbnails, the app reads the images, videos and PDFs you scroll past in a
  server folder, up to 25 MiB each, on mobile data too. This cannot be turned off.
- Searching file contents on a server downloads up to 8 MiB of each file it checks.

**Terminal**

- It offers zsh and the commands Android itself includes, with no package manager. Command
  history is lost when the shell closes.
- SSH terminals do not follow the file list, and Android may end them while the app is
  in the background. SMB, WebDAV, folder-picker folders and archives have no terminal.

**Archives**

- Archives are read-only once created. RAR is not supported, and new 7z archives cannot
  be created. An encrypted ZIP hides the contents of its files but not their names.
- Items cannot be copied out of an archive that has a password, is on a server, or is in a
  folder-picker folder. The copy fails with "… is password protected" or "Copy … to app storage
  before opening it", and **Retry** does not help. Use **Extract** instead. It writes into the
  folder that holds the archive, by default into a new folder. If the archive has no password,
  you can also copy it to the phone and open it there. Archives without a password on WebDAV
  servers that supply strong ETags are not affected.
- Extracting an archive is slow on an SFTP server or in a folder-picker folder. In tests it took
  about 10 seconds per file, so 400 files took more than an hour. All files were complete.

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
