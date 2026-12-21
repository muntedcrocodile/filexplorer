<img src="assets/icon.svg" width="64" height="64" alt="">

# FileXplorer

A technical Android file explorer for people who want exact locations, `ls -al`-level
metadata and a real shell, built for unrooted GrapheneOS / Android 15+ on ARM64.

- **Locations.** Below the toolbar, tap an ancestor in the path or use `..` to
  go up where a parent is available. For document providers, archives and
  remote locations, the address appears below the breadcrumbs.
- **Dense listings.** File type and mode, link count, owner/group (names and ids),
  size, modification time, symlink targets and block totals, wrapping to fit a phone
  without horizontal scrolling. Sort by supported fields using raw values.
  Show directories first, files first or both together. Size, timezone and
  strftime time formats, per-tab overrides and named presets.
- **Storage.** Local and shared storage (with all-files access), Android document
  providers (SAF), SFTP, SMB 3 and HTTPS WebDAV, archives (ZIP, 7z, TAR, TAR.GZ,
  TAR.XZ) browsed as folders.
- **Operations as jobs.** Copy, move, delete, checksums, extract and compress run as
  inspectable jobs with progress, pause/resume/cancel, explicit replace / skip /
  keep-both conflict choices, per-item results and recovery after restarts.
  When moving a regular file by copying and deleting it, FileXplorer checks
  the copy by SHA-256 read-back before deleting the source if the two locations
  use different `FileSystem` instances or the job explicitly requests verification.
  Moves between local mounts or between document providers can skip this check
  because each pair shares an instance.
- **Real terminal.** Each local tab can start zsh on a real PTY in its
  directory, typed into directly, with a two-row extra-key strip (ESC, /, -, HOME,
  ↑, END, PGUP / TAB, CTRL, ALT, ←, ↓, →, PGDN). Local zsh and the explorer follow
  each other's directory changes at safe points. SSH terminals for SFTP connections
  use a remote PTY without ongoing directory synchronization.
- **Editor.** Code/config editor with highlighting, find/replace (regex),
  go-to-line, undo/redo, encoding/BOM/newline preservation, recovery drafts and
  external-change detection; streamed and hex viewers for large or binary files.
- **Private by design.** No telemetry, no analytics, no network access except to
  servers you configure. Saved credentials are optional and encrypted with the
  Android Keystore.

Implementation and device acceptance are still in progress. See the
[known differences from the agreed scope](docs/specifications/filexplorer-v1.md#implementation-status).

## Install

New releases are on hold until the repository is public. `main` is still
built and tested on every push, but CI does not publish it. The latest
release, `main-103801`, remains available to collaborators:
<https://github.com/muntedcrocodile/filexplorer/releases>. Obtainium stays
on that release until publishing resumes. See the
[release hold](docs/development.md#release-hold).

Until the corresponding source is public, the project distributes APKs only
to private repository collaborators. This applies to manual downloads and
Obtainium updates. See [ADR-0017](docs/adr/0017-distribute-sora-editor-with-corresponding-source.md)
for the Sora Editor source and rebuild instructions.

For a manual download, sign in to GitHub with an account that has access
and open the releases link above.

To track updates in [Obtainium](https://wiki.obtainium.imranr.dev/sources/#github), configure GitHub access first.

1. In GitHub's [fine-grained personal access tokens](https://github.com/settings/personal-access-tokens),
   generate a token with an expiry date. Under **Only select repositories**, choose
   only `muntedcrocodile/filexplorer`. Set [**Contents** to **Read-only**](https://docs.github.com/en/rest/releases/assets#get-a-release-asset)
   and leave **Metadata** at **Read-only**. No other permissions are needed.
   If GitHub doesn't offer this repository for your account, use the manual download.
2. In Obtainium **Settings**, paste the token into **GitHub access token**.
   Keep it out of URLs, logs and screenshots. Replace it there when it expires.
3. Open **Add App** and use
   `https://github.com/muntedcrocodile/filexplorer` as the source URL.

The package id is `dev.muntedcrocodile.filexplorer`; the signing certificate
SHA-256 is recorded in [`distribution-signing.json`](distribution-signing.json).

## Build

See [docs/development.md](docs/development.md).

## Documentation

- [Specification](docs/specifications/filexplorer-v1.md) and [agreed functionality](docs/functionality.md)
- [Design interview](docs/design.md), [UI examples](docs/ui-examples/index.html) and the selected [Wrap terminal prototype](docs/ui-examples/wrap-terminal/index.html)
- [Architecture decisions](docs/adr/) and [glossary](GLOSSARY.md)
- [Reviewed device reports](docs/acceptance/) and [remaining acceptance requirements](AGENTS.md)

## Licence

FileXplorer is free software: you can redistribute it and/or modify it under the
terms of the GNU Affero General Public License as published by the Free Software
Foundation, either version 3 of the License, or (at your option) any later version.
See [LICENSE](LICENSE). Bundled third-party components keep their own licences
(see the app's About screen, [editor notices](app/THIRD_PARTY.md) and
[terminal notices](terminal/THIRD_PARTY.md)).
