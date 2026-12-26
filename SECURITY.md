# Security policy

## Supported versions

Only the latest [release](https://github.com/muntedcrocodile/filexplorer/releases) gets
security fixes. There are no fixes for older versions, so please update first and check
that the problem is still there.

## Report a vulnerability

Please do not open a public issue, pull request or discussion.

Use GitHub's private form:
**[Report a vulnerability](https://github.com/muntedcrocodile/filexplorer/security/advisories/new)**.
You need a GitHub account. Only you, the maintainer and people the maintainer adds can
read the report.

Please include:

- the app version, from **Settings → About → About & licences** (**View → About & licences** in
  0.2.1);
- the Android version, the ROM and the device;
- what an attacker needs, and what they gain;
- steps, or a small file or server set-up, that show the problem.

Use test files and test servers. Leave out real passwords, private keys and other
people's data.

One person maintains FileXplorer, in their own time, so there is no promised response
time and no bounty. Please agree a publication date with the maintainer before you share
the details, and say whether you want to be credited.

## What counts

Examples of problems to report privately:

- another app, a web page or a file reads or changes files through FileXplorer without
  the user asking for it;
- an archive writes outside the folder chosen for extraction, or a crafted archive,
  document, picture or server reply runs code in the app;
- a saved password, private key or passphrase leaks, for example into a log, a backup
  or another app;
- the app signs in to an SSH server whose host key has changed, or to an HTTPS server
  whose certificate is not trusted;
- a server or another app sends input to a terminal, other than the terminal's standard
  replies to queries, or starts a command on the phone;
- the app contacts any address the user did not set up;
- an operation deletes or replaces files it said it would keep, where someone else can
  cause that to happen.

SMB has no check like the SSH host key or the HTTPS certificate: by default its traffic
must be signed, and it is encrypted if the server supports that, but a server without
encryption is refused only if **Require encryption** is on.

## What does not

Please use a normal [bug report](https://github.com/muntedcrocodile/filexplorer/issues/new/choose)
for these, or no report at all:

- crashes, wrong listings and failed jobs that no one else can cause on purpose. Data
  loss of this kind is still urgent, so please do report it;
- what the user can do on purpose. With all-files access, the app and its terminal can
  read, change and delete files in shared storage. Commands in the terminal run as the
  app, so they can also read and change the app's own private storage. Android still
  protects some places, such as other apps' folders under `Android/data`. Please report a
  way into those privately;
- another app or user who can already write to the same folder or server, and who swaps a
  file or folder between the app's check and its use of it, or swaps in one that passes
  every check. This can redirect a write or an extraction, or replace or delete the wrong file.
  The app narrows this gap but cannot always close it. See
  [ADR-0013](docs/adr/0013-publish-siblings-without-overwriting.md) and
  [ADR-0018](docs/adr/0018-bind-identity-where-available-and-recheck-the-chosen-address.md);
- attacks that need root, an unlocked phone in someone else's hands, or a modified
  system or app;
- a user who accepts an unknown SSH host key without checking it, or who adds a
  certificate authority they should not trust;
- file names and contents being visible to a server the user connected to, or to an app
  the user shared a file with;
- weak settings on the user's own server;
- a problem in a library that cannot be reached through FileXplorer. Please report it to
  that library. If it can be reached, report it here.

If you are not sure, report it privately.
