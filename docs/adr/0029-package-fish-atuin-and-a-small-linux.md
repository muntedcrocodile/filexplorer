# 29. Package fish, atuin and a small Linux for the local terminal

Date: 2026-12-27

Status: proposed. Replaces [ADR-0007](0007-package-foss-zsh-for-native-synchronization.md) and
changes the paragraph about the shell in [ADR-0012](0012-rebuild-the-application-layer.md).

## Context

The local terminal ran zsh with the few commands that Android brings. Three things were missing:
suggestions and completion without setting anything up, a history that is still there the next day,
and a way to install programs such as git or Python. ADR-0007 excluded a Linux system and a package
manager. This record allows them, within the limits below.

## Decision

### fish and atuin

- fish 4.10.0 is the local shell. atuin 18.29.0 is its history search, on Up and Ctrl-R. They
  replace zsh. If fish cannot start, the app starts Android's own `sh`, without folder sync.
- fish is changed. An app request for another folder must wait until the user's line is empty and
  no key sequence is half typed, and fish has no hook for that. The two patches say what they
  change: one lets fish start on Android, the other adds the test for an idle prompt. ADR-0012
  chose standard features instead of patches. For fish that is not possible.
- The folder still travels over a private channel beside the terminal. The app never types a command.
- The history is saved in atuin's database, unencrypted, in the app's private storage. fish keeps
  its own history file beside it. A command that starts with a space is not saved. Sync, and with
  it all network code that atuin would use, is not in the build.
- Enter in the history search puts the command on the line and does not run it.

### Linux

- A tab can show a second kind of local terminal: a small Linux with the packages of Alpine Linux's
  base system. It runs under PRoot, which needs no root access, and has the app's own access and no more.
- fish, atuin, their settings, the history and the home folder are the same as in the Android
  terminal. The folder follows in both directions. A folder that Linux cannot see is refused.
- A second tap on **Terminal** in the bottom bar opens a menu with Android and Linux. A swipe on the line
  with the folder does the same: right is Android, left is Linux. The terminal itself takes no such swipe,
  and one that starts in the area of the system's back gesture is left to the system. A picture, a thin
  marker and the colour of **Terminal** show which kind runs: green for Android, red for Linux. SSH terminals
  have none of this.
- The system comes with the app. It is unpacked into the app's private storage, beside its final
  place, and renamed when it is complete. A new version replaces the system and never the home folder.
- Linux gets the phone's time zone and name servers from the app, new for each shell. git in it
  trusts repositories on shared storage, whose files belong to Android, and there only.
- The app downloads nothing for it. `apk add` and the script `recommended-install` download programs
  when the user starts them. The script first says what it downloads, from where and how much.
- PRoot is changed: a program stopped with Ctrl+Z stays stopped, and all programs end if PRoot ends.

### Where the programs come from

- Everything is compiled from source by the scripts in `shell-runtime/tools`: fish, atuin, PRoot and
  the Linux system. Archives, the Rust compiler and Alpine's package recipes are pinned by SHA-256.
  Rust crates are pinned by the lock files of fish and atuin.
- No built program is in the repository, and no program from Alpine's servers is in the app. From
  Alpine come texts only: patches, settings, base files and public keys.

### Licences

- fish, BusyBox and apk-tools contain code under GPL-2.0 only. PRoot is under GPL-2.0 or later.
  FileXplorer is under AGPL-3.0 or later, which cannot be combined with GPL-2.0-only code in one
  program. They are separate programs: the app starts them as processes and talks to them through a
  terminal, pipes and files. We therefore treat the APK as a collection of separate works.
- Each release offers the complete source of these programs next to the APK: the original archives,
  the Rust crates and standard library, our patches and the build scripts, in one file that
  `shell-runtime/tools/collect_sources.py` makes. The release workflow attaches it. A link to other sites is not enough, because an
  archive can disappear there.
- **Licences** in the app lists the programs, their versions, their licences and what we changed.

## Consequences

- The APK grows by about 14 MB, and the unpacked Linux takes about 9 MB more.
- A clean build takes much longer. [The development guide](../development.md#the-packaged-shell) has times.
- We must follow security fixes for OpenSSL, BusyBox, musl, apk-tools, fish, atuin and PRoot, and
  release a new version of the app for them. `apk upgrade` brings Alpine's fixes earlier, and
  replaces our copies with Alpine's.
- Everything the user changes in Linux outside the home folder is lost when a new version of the app
  replaces the system: programs from `apk`, pip or npm, and files in `/etc` or `/usr/local`. Version 1.0.0
  brings the first system, so there is nothing to replace yet. The first version with another system
  has to ask before it deletes the old one.
- Programs that the user installs with `apk` are removed when a new version of the app replaces the
  system. The app keeps their names. Each new Linux shell says what is missing, and `restore-programs`
  installs them again after it has asked. A name leaves the list when the program is back, when Alpine
  no longer has it, or with `restore-programs --forget`.
- Programs in Linux use musl's memory allocator, also on systems that harden Android's.
- A user's `~/.zshrc` stays where it is and has no effect any more.
- The emulator build has fish only, without atuin and Linux.

## Not yet shown

Acceptance on a phone, including GrapheneOS, is recorded under the
[device testing rules](../../AGENTS.md#device-testing). Until then this record is a proposal.
