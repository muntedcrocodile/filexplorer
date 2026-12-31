# Privacy

FileXplorer has no accounts, telemetry, analytics, advertising or crash reporting, and it
sends nothing to its developers. What it stores stays on your phone unless you send it
somewhere.

This page describes what the app stores, what it sends, and what it does not protect.

## What the app stores

Everything below is in the app's private storage, which Android keeps other apps out of.
The app is excluded from Android's cloud backup and device-to-device transfer.

| What | How long it is kept | How to clear it |
|---|---|---|
| **Connections:** name, address, user name, share or path, the server's accepted key fingerprint, and any certificate authority you add | Until you delete the connection | **Connections** → Delete |
| **Saved passwords and keys** | Only with **Remember**, until you turn it off, delete the connection or change servers. A sign-in error clears only the field it is about: a password the server refuses, a key the app cannot read, or a passphrase that does not fit the key. A server refusing an SSH key leaves that key on your phone. | Untick **Remember** and save, or delete the connection |
| **Tabs, folder history, bookmarks and view presets**, including the addresses of files and servers | History: up to 50 steps back and forward per tab. The rest until you remove it. Up to three older copies may be kept if the file could not be read | Close the tab, delete the preset, or hold the bookmark in the tabs list and choose Remove bookmark. For older copies, clear the app's storage |
| **Job records:** file names, addresses and results | Until you clear them | **Jobs** → Clear finished, or Remove on one job |
| **Editor drafts:** the full text of unsaved work | Until you save or discard it. A draft you chose not to restore stays until you discard it | **Settings** → Editor → Recovery drafts. For damaged drafts, clear the app's storage |
| **Editor save records:** details needed to recover an interrupted save | Until the save is finished, restored or discarded | **Settings** → Editor → Recovery drafts → Discard, on the interrupted save |
| **Copies made for other apps.** Sharing a file, or opening it in another app, makes a full copy first. Only files from document providers are passed on directly | FileXplorer waits an hour after opening the chooser before it can remove a copy during a later share, open or cache cleanup. Android controls temporary read access. At most 512 MiB | **Settings** → Cache → Clear cache, after that hour |
| **Thumbnails:** small pictures made from your files | Up to 64 MiB on disk. FileXplorer removes the least recently used thumbnails first | **Settings** → Cache → Clear cache |
| **Copies of archives** from servers and document providers, and of archives inside other archives, made so they can be read. An archive taken out of an encrypted archive is stored without that encryption | Oldest removed first, at most 4 GiB. The app removes a decrypted browsing copy when no tab, viewer, job or noted item needs it, and one left behind at the next start of the app at the latest. Only a copy that an unfinished job needs stays longer. Deleting a connection removes its archive copies once jobs and noted items release them. | **Settings** → Cache → Clear, beside archive copies. Finish or cancel unfinished jobs first |
| **Terminal history:** the commands you type in a local terminal, with the time, the folder, how long they ran and whether they worked. Commands that start with a space are not saved | Until you delete it | In the terminal: `rm -rf ~/.atuin ~/.local/share/fish/fish_history`, then close the terminal |
| **Shell home folder:** anything you or your commands put there, such as settings | Until you delete it | Delete the files |
| **The Linux system:** its programs, and those you install in it | Until a new version of the app replaces the system | **Settings** → Cache → Remove. Your home folder and the history stay |
| **Temporary files** from terminal commands, thumbnails and archive jobs, and a list of which connections have thumbnails | Usually removed after use. The temporary folders of the terminal, also `/tmp` and `/dev/shm` of the Linux terminal, are cleared when the last local shell and its programs have ended, or at the next start of the app. Files that commands of version 0.2.1 or earlier left stay | **Clear cache** in Android's settings |
| **Settings:** view, editor, copy and move, and terminal settings, and whether notifications were requested | Until you change them | Clear the app's storage |

If you share a file from an encrypted archive or open it in another app, FileXplorer makes a
separate copy without the archive’s encryption. The rules for **Copies made for other apps** apply.

Deleting a connection also deletes its saved password or key, its thumbnails and the copies
of its archives. A copy that an unfinished job or copied or cut items still use goes when they
end. Everything else from that server stays until it expires or you clear it as shown above:
copies made for other apps, drafts, save records, tabs, bookmarks and job records.

**Clear storage** in Android's settings, or uninstalling the app, removes all of it.
Files in shared storage and on servers stay where they are.

A cancelled or interrupted job, or an interrupted save, can also leave hidden files, with names starting `.fx-` or
`.fxpart-`, beside the file it was working on or in the destination folder. They can hold
full file contents, including files from an encrypted archive, in shared storage or on a
server. Check them before you delete them: one may be the only copy. Deleting a folder on a
WebDAV server first renames it. If that is interrupted, a hidden folder can stay on the
server, with the start of the old name and `.filexplorer-delete-` in its name.

### Passwords and keys

Saved passwords and private keys are encrypted with AES-256-GCM. The encryption key is
held in the Android Keystore and cannot be exported. The app does not ask for your
fingerprint or screen lock before using it.

If you do not tick **Remember**, the password or key is held in memory only, until the app
stops. Archive passwords are never saved. Those used for browsing are forgotten after five
minutes or when the tab closes, and those used by a job when the job ends.

The rest of the list above, including connection details, drafts and job records, is not
encrypted by the app. It relies on Android's own storage encryption.

### Terminal

The commands you type in a local terminal are saved on the phone, so that you can find them
again. The Android and the Linux terminal share this history. The app does not encrypt it, and
it never leaves the phone: the history search is built without sync. Don't type a password as part
of a command, or start that line with a space. The app does not record what appears in the terminal. Programs you run can write files of their own.

## What the app sends, and to whom

The app connects only to the SFTP, SMB and WebDAV servers you add. A server sees your
network address, the sign-in data its protocol requires, and the requests and file contents
needed for your actions. When you use an SSH key, the private key and its passphrase stay
on your phone. These features can also use the network.

- **Thumbnails.** While you look at a server folder, the app reads the images, videos and
  PDFs on screen, up to 25 MiB each, on any network. You cannot turn this off.
- **Searching file contents on a server.** The app checks the first 8 MiB of each file.
  It can download more if the connection reads ahead.
- **Open folders.** If a tab on screen shows a server folder, the app reconnects and
  reloads it when you open the app or return to it.
- **Jobs.** Unfinished jobs may reconnect when the app starts again.

Finding a server by name uses your phone's normal DNS service.

On Android 17 and later, the app needs your permission to connect to devices on your own
network. Android calls this "nearby devices". It asks only right after you tap something that
needs it: opening or testing a connection in **Connections**, its bookmark, **Retry** in its tab, or
**Resume** on a job that waits for it. The app does not search your network for devices.

How each connection is protected:

- **SFTP and SSH** are always encrypted. The app shows you the server's key fingerprint the
  first time, and refuses to connect if the key later changes.
- **WebDAV** is always HTTPS, with certificates checked against Android's built-in
  authorities and any you add for that connection. Authorities you installed in Android's
  settings are not used.
- **SMB** is signed by default, and encrypted when the server supports it. If the server
  does not, file contents travel unencrypted unless you tick **Require encryption**, which
  refuses such servers.

Three things reach the network outside those connections:

- **The terminal.** Commands you run have the app's network access and go wherever you
  send them. If you allow access to your own network, they can use that too. In the Linux
  terminal, `apk` downloads programs from the servers of Alpine Linux,
  as do `restore-programs` and `recommended-install`, which can also download Bun from GitHub. They
  do so only when you start them. These servers
  see your network address. The app itself downloads nothing for the terminal.
- **Document providers.** If you add a folder from a cloud storage app, that app does its
  own networking under its own privacy policy. Looking at such a folder can make it
  download files for thumbnails.
- **One help link.** **Format reference**, beside the time format, opens a public website
  in your browser.

## What other apps can receive

- When you share a file or open it in another app, that app gets temporary, read-only
  access to that file and nothing else. It can keep its own copy.
- Text you copy goes to Android's clipboard. Programs in the terminal can write to it, also
  programs on an SSH server, but only while their terminal is on screen, and the app tells you
  when they do. The terminal ignores requests to read it, so programs on an SSH server cannot.
  Commands you run on the phone have the app's own access, which may include the clipboard.
- Job notifications show job titles, and can show file names and error messages. Android's
  settings decide whether they appear on the lock screen.

No other app can start file operations in FileXplorer or read its private storage.

## Logs

The app writes a few error messages to Android's system log. They hold the type of error,
and sometimes a job's random identifier or a path inside the app's own storage. They hold
no passwords, file contents or names of your files. If the app crashes,
Android logs the error itself, which can include a file path or server name. The app does
not send logs anywhere.

## What is not protected

- **A rooted or compromised phone.** Anything with root access can read the app's storage
  and memory.
- **An unlocked phone in someone else's hands.** The app has no lock of its own. Its
  screens can appear in screenshots and in the recent apps list.
- **Files in shared storage.** Any app with access to shared storage can read them. That
  includes a file you copy there from a server or an encrypted archive.
- **Passwords in memory.** They are in the app's memory while in use.
- **Commands you run in the local terminal.** They run as the app, so they can read
  everything the app can, including its private storage.
- **Names inside an encrypted ZIP.** Only file contents are encrypted.

## Permissions

The [README](README.md#permissions) explains each permission and what stops working without
it.

## Questions

Ask in a [public issue](https://github.com/muntedcrocodile/filexplorer/issues), without
personal details. For a privacy problem that should not be public, or a security problem,
use the private form in [SECURITY.md](SECURITY.md).
