<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A technical file manager for Android, for people who want exact locations,
`ls -al`-level detail and a real shell on their phone. It needs Android 15 or later
on an ARM64 device, and does not need root. It is designed for GrapheneOS.

FileXplorer is young. So far it has only been tested on one phone, and not yet on GrapheneOS. Keep a
backup of files that matter, and read the [known limits](#known-limits) first.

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

- **Exact locations.** The full path is shown above every file list. Tap any part of
  it, or `..`, to go up. Use tabs, two folders side by side, bookmarks and "go to path" to
  get around.
- **Detailed lists.** Each row can show type and permissions, link count, owner and
  group, size, modification time and link target, wrapped to fit a phone. Sort by
  any of them, choose the size and time formats, and save view settings as presets.
- **Grid view.** Thumbnails for images, videos, PDFs, text files, APKs and album art,
  switched on per tab.
- **Many kinds of storage.** Shared storage, folders from other apps' document
  providers, SFTP, SMB 3 and WebDAV over HTTPS.
- **Archives as folders.** Browse and extract ZIP, 7z, TAR, TAR.GZ, TAR.BZ2 and
  TAR.XZ, including password-protected ZIP and 7z. Create ZIP (optionally with
  AES-256 encryption), TAR, TAR.GZ and TAR.XZ.
- **Operations you can follow.** Copy, move, delete, checksum, extract and compress
  run as jobs with progress, pause, cancel and a result for each item. Nothing is
  replaced without asking: you choose replace, skip or keep both. Unfinished jobs are
  kept if the app stops. When a move has to copy a file, the copy is read back and
  compared by SHA-256 before the original is deleted.
- **A real terminal.** Each local tab can run zsh in its own folder. The shell and the
  file list follow each other's folder changes. SFTP connections can open an SSH
  terminal, optionally attached to tmux. Two rows of extra keys supply ESC, TAB, CTRL,
  ALT, arrows and more.
- **A text editor.** Syntax highlighting, find and replace with regular expressions,
  go to line, undo and redo. It keeps the file's encoding and line endings, saves
  drafts of unsaved work and notices when the file changes elsewhere. Very large and
  binary files open in read-only text and hex viewers.
- **Search.** Look through folders by name, type, size, age and text content.
- **File details.** Change permissions, create links, compute SHA-256 and SHA-512,
  and see inode, device and block information where the storage provides it.

## Install

Releases start when this repository becomes public.

**With [Obtainium](https://obtainium.imranr.dev/)**, which also keeps the app up to date:
choose **Add App** and enter

```
https://github.com/muntedcrocodile/filexplorer
```

You do not need an access token or an APK filter. If you installed the APK by hand
first, Obtainium may offer the same version once more.

**By hand:** download `filexplorer-arm64-v8a.apk` from the
[latest release](https://github.com/muntedcrocodile/filexplorer/releases/latest) and
open it. `SHA256SUMS` in the same release lists its checksum.

To check that an APK comes from this project, run `apksigner` from the Android SDK
build tools:

```bash
apksigner verify --print-certs filexplorer-arm64-v8a.apk
```

The certificate SHA-256 digest must be:

```
6b99993721bdba85d6e850b692e3126337f26ea438c487cba677d96d4d5b1f2f
```

The same value is in [distribution-signing.json](distribution-signing.json). The
package name is `dev.muntedcrocodile.filexplorer`. Android only accepts updates signed
with the same certificate.

## Permissions

| Permission | Why, and when | Without it |
|---|---|---|
| All files access | To list and change shared storage. You grant it in Android's settings, which open only when you tap **Grant** in a shared folder or in **Locations & access**. | Shared storage may look empty or incomplete. Folders you add from document providers, servers and the app's own folder still work. |
| Notifications | To show running jobs and terminals. Android asks once, the first time you open **Jobs** or a local terminal. | Jobs and terminals still run. Follow jobs in the app instead. |
| Network | To reach the servers you add. Android grants it at install. GrapheneOS lets you turn it off. | Servers, and terminal commands that use the network, do not work. Everything on the phone does. |
| Foreground service | To keep jobs and local terminals running while you use other apps. Granted at install. | Not something you can turn off. |
| Keep awake | Requested at install, but the app does not use it at present. | Nothing changes. |

Adding a folder from a document provider uses Android's folder picker and gives access
to that folder only. You can revoke it in **Locations & access**.

## Privacy

There is no telemetry, advertising or crash reporting. The app connects only to servers
you add, apart from anything you run in the terminal yourself. Passwords and keys are
saved only if you ask, encrypted with a key held in the Android Keystore. See
[PRIVACY.md](PRIVACY.md) for what is stored, where, and how to clear it.

## Known limits

**Files**

- Delete is permanent. There is no recycle bin. Deleting a folder on a WebDAV server or
  from a document provider can also remove files that the server does not list, or that
  are added while the delete runs.
- An interrupted copy cannot carry on from the middle of a file. The app starts that file
  again or reports it as failed, and keeps the original.
- Copying or moving to another kind of storage can lose permissions, ownership and
  modification times. Shared storage has no Unix permissions or links.
- Android hides other apps' private data, and changing a local file's owner needs root.
- Files from document providers, and on some SFTP servers, cannot be saved in place.
  The editor offers to save a new file instead.
- Saving replaces the original in steps, not in one atomic step. If a save is
  interrupted, a backup or temporary file can be left beside the original.
- Android limits how long background transfers may run. A long job can pause until you
  open the app and resume it.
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
  in the background. SMB, WebDAV, document providers and archives have no terminal.

**Archives**

- Archives are read-only once created. RAR is not supported, and new 7z archives cannot
  be created. An encrypted ZIP hides the contents of its files but not their names.

## Build from source

You need Linux on x86_64, JDK 17, Python 3.12 or later, common build tools such as make and
GCC, and the Android SDK, NDK and CMake. Install the versions listed in
[docs/development.md](docs/development.md), set `ANDROID_HOME`, then run:

```bash
./gradlew :app:assembleDebug
```

The same guide describes the modules and the tests.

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
See [LICENSE](LICENSE). Bundled third-party components keep their own licences
(see the app's About screen, [editor notices](app/THIRD_PARTY.md) and
[terminal notices](terminal/THIRD_PARTY.md)).
