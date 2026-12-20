# 12. Rebuild the application layer around direct backends

Date: 2026-11-14

## Context

The first implementation grew a large "custody/evidence" architecture in which every
read and mutation had to be admitted through identity and durability proofs. Device
testing on 2026-11-14 (`docs/acceptance/device-triage-103601-old-app.md`) showed the
result was unusable: local paths were refused outright, copy/rename/delete/create/
save/checksum all failed behind unmet evidence gates, archives failed to open, the
terminal was never connected, and the interface exposed internal jargon.

## Decision

Replace the application layer with a direct implementation: one `FileSystem`
interface with local (POSIX via `android.system.Os`), document-provider, archive and
remote backends; a durable JSON job journal for copy/move/delete/checksum/archive jobs;
and a Compose UI that follows the selected Wrap design. Reuse only the parts that
worked: the vendored Termux emulator, the PTY approach and the authored terminfo
entry. The packaged shell is now unmodified upstream zsh; directory synchronisation
uses standard zsh features (a `chpwd` hook and `zle -F` on a private side channel)
instead of zsh patches.

Safety properties from the specification are kept where they protect the user's data:
no silent overwrite (explicit replace/skip/keep-both), SHA-256 read-back before a
cross-storage move deletes its source, sources that change during a copy are kept,
symlinks are copied as links, deletes are confirmed, archive extraction cannot escape
its destination, and the terminal never injects commands. ADR-0008/0009/0011's
explicit observed-path choices are no longer needed as separate modes: backends
report what they can do and operations act on the address the user chose.

## Consequences

Large parts of the previous code and its research evidence were removed (they remain
in Git history). Behaviour is validated by unit tests and by device acceptance on the
shared Android phone rather than by proof records.
