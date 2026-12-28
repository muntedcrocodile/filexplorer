# 28. Note items and paste them, instead of choosing a destination in a dialog

Date: 2026-12-26

Status: accepted.

## Context

Copy and Move opened a dialog that asked for the destination: another tab, a bookmark
or a small folder browser of its own. That browser could not reach another storage or
server, and it was a second, weaker way to do what the app already does. The dialog
also checked the destination and the items just before the job started.

## Decision

- **Copy** and **Cut** note the selected items and clear the selection. They change
  nothing and ask nothing. The user goes on browsing in any tab, folder or server.
- **Paste** starts one job into the folder on screen. It copies after Copy and moves
  after Cut. Copied items stay noted and can be pasted again. Cut items are used up when
  the job starts, and are noted again if the job fails before it changed anything.
- The noted items live in memory only. They are gone when the app's process ends, so
  an old Cut can't move files days later. They are separate from Android's clipboard,
  so other apps can't see them.
- Noting an item keeps what the listing said about it: address, type, size, times,
  and identity or version where the storage gives them. Paste compares each item with
  this. Items that are gone are left out and changed items are pasted as they are now,
  but only after one question that names both. If nothing is left, Paste says so.
- The job receives the versions that Paste accepted and compares them again when it
  makes its plan. The time between the check and the start of the job is therefore
  covered too. One difference is accepted: a chosen local file with only another change time
  is planned as it is now, because the job never read it
  ([ADR 0013](0013-publish-siblings-without-overwriting.md)). The same goes for the identity of the destination folder, where the
  storage gives one. SFTP and WebDAV don't, so a folder replaced there is accepted.
  The later checks of [ADR 0018](0018-bind-identity-where-available-and-recheck-the-chosen-address.md)
  and the conflict questions stay as they are.
- Paste refuses what can never work: a folder into itself, a read-only place, and cut
  items into the folder they are in. Copying into the same folder makes a new name.
- The dialog's three options (keep modification times, keep permissions, check copies
  by SHA-256) become settings. Holding Paste shows them for the items that wait now.

## Considered options

- **Keep the dialog and add Paste.** Two ways to do the same thing, and the disliked
  one would remain.
- **Keep the noted items across a restart.** Convenient after Copy, but a Cut that
  nobody remembers would then move files.
- **Trust the noted items and let the job find problems.** The user would learn from a
  failed job what Paste can ask first, and a changed original could be moved unseen.

## Consequences

A folder's own facts only show that entries were added to it, removed from it or renamed
in it. Paste doesn't notice an edit inside one of its files, or anything deeper. A move
still verifies every file before it deletes the original.

Storage that gives no identity can't prove that an item is the same one. There Paste
compares address, type, size and time, as jobs do.

An item noted inside an archive needs that archive's password and local copy. They
stay available until the note is dropped, even when its tab is closed.
