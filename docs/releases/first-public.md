# FileXplorer TODO(owner): version

The first public version of FileXplorer, a file manager for Android 15 and later on ARM64
phones. It shows exact paths and full file details, runs file operations as jobs you can
inspect, and has a real terminal. It is free software under the AGPL, version 3 or later.

## Highlights

- **Detailed lists and a grid.** Permissions, owner, size, time and link targets in the
  list, or a four-column grid with thumbnails. Tabs, two folders side by side, bookmarks
  and saved view settings.
- **Many kinds of storage.** Shared storage, folders from other storage apps, SFTP, SMB 3
  and WebDAV over HTTPS.
- **Archives as folders.** Browse and extract ZIP, 7z and TAR (plain, GZ, XZ or BZ2).
  Create ZIP, with a password if you want one, and TAR (plain, GZ or XZ).
- **Jobs you can follow.** Pause, resume or cancel copies, moves, deletions, checksums and
  archive work. Replacing a file is always your choice. When a move copies a file, the copy
  is checked with SHA-256 before the original is deleted.
- **A real terminal.** zsh runs in the current folder, and the file list follows its `cd`.
  SFTP connections can open an SSH terminal.
- **A text editor.** Highlighting, find and replace, encodings and recovery drafts, with
  viewers for large and binary files.
- **Private.** No telemetry. The app connects only to servers you set up. Saving passwords
  is optional, and they are encrypted on the device.

## Known limits

- This is an early version. Keep backups of files that matter.
- Checks on a real phone have used one device and are
  not complete. FileXplorer is designed for GrapheneOS but has not been tested on it.
  TODO(release): update after the final test build is checked.
- Server support is tested against OpenSSH, Samba and Apache on computers. The last full
  phone check did not cover servers. TODO(release): update as above.
- There is no trash. Deleting is permanent.
- Without root, Android hides other apps' private files and some system folders.
- Files in folders from other storage apps cannot be replaced safely, so the app offers to
  keep both or save under a new name.
- Moving folders that are in those apps or on WebDAV leaves the empty source folders.
- Moving files within one server, or within one of those apps, copies them through the
  phone. It is slower than a rename and uses more data.
- You can open in, or share with, other apps up to 512 MiB of files in an hour. Files in
  folders from other storage apps do not count.
- Saving needs strong ETags on WebDAV servers and the OpenSSH `posix-rename` extension on
  SFTP servers. SMB 1 and 2, WebDAV over plain HTTP, and SSH sign-in with a second factor
  are not supported.
- SSH terminals do not follow the file list, and the shell does not save its history.
- Thumbnails for server files up to 25 MB cannot be turned off. They download part or all
  of each visible image, video or PDF, on mobile data too.
- RAR and multi-part archives, editing an archive in place, and creating 7z files are not
  supported.

## Install

You need Android 15 or later and an ARM64 device.

1. Download `filexplorer-arm64-v8a.apk` and `SHA256SUMS` from this release.
2. Check the download (see below).
3. Open the APK and allow the installation.
4. Grant all-files access when the app offers it, or browse only the folders you choose.

To get updates, add `https://github.com/muntedcrocodile/filexplorer` to
[Obtainium](https://obtainium.imranr.dev/).

### Check the download

With both files in one folder, run:

```bash
sha256sum -c SHA256SUMS
```

To check who signed the APK, use `apksigner` from the Android SDK build tools:

```bash
apksigner verify --print-certs filexplorer-arm64-v8a.apk
```

The certificate SHA-256 must be:

```text
6b99993721bdba85d6e850b692e3126337f26ea438c487cba677d96d4d5b1f2f
```

The same value is in
[`distribution-signing.json`](https://github.com/muntedcrocodile/filexplorer/blob/main/distribution-signing.json).

## Upgrading from a collaborator build

Install over `main-103801`; do not uninstall it first, or you lose the app's settings and
drafts. Afterwards, each remote tab and bookmark asks you to confirm its server address
once.

Let jobs that are running normally finish first. If a move was interrupted or paused, update
before you open the old build again, and do not resume the move there. The old build restarts
interrupted moves when it opens, and can then delete originals that were not copied. The new
build keeps them. After the update, compare the source and the destination before you delete
anything.

Some actions that `main-103801` allowed now stop with a message. The
[changelog](https://github.com/muntedcrocodile/filexplorer/blob/main/CHANGELOG.md) lists
them, and explains what happens to unfinished jobs and drafts.

## Report a problem

- Security problems: follow
  [SECURITY.md](https://github.com/muntedcrocodile/filexplorer/blob/main/SECURITY.md). Do
  not open a public issue.
- Everything else: open an
  [issue](https://github.com/muntedcrocodile/filexplorer/issues). Include the version from
  **View → About & licences**, your Android version and the steps. Remove private names,
  paths and server addresses from screenshots.
