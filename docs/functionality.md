# Agreed FileXplorer functionality

Status: accepted interview answers through round 3. The final functional defaults in round 4 of [the design interview](design.md) remain pending. Visual design has not started.

## Product and access

- A technical Android file explorer for official unrooted GrapheneOS, privately distributed as a signed sideloaded APK from the private `muntedcrocodile/filexplorer` repository.
- Request all-files access, respect Storage Scopes and actual filesystem permissions, and surface access limitations. Root/Shizuku support is deferred.
- Browse local/attached storage, SFTP, SMB 3, HTTPS WebDAV, and Android document providers.
- Show complete exact location identity: the absolute navigation path for local locations, resolved symlink path separately, endpoint/share-qualified server path for remote locations, clearly labeled exact document URI for providers, and archive container plus member path for archive entries. No fabricated filesystem paths.

## Tabs and listings

- Independent open directory contexts are **tabs**, each with its own location, navigation history, and selection.
- Support multiple tabs, bookmarks, explicit refresh, and more than one visible directory. Visual arrangement is deferred to the design examples.
- Use list view throughout directory browsing; hidden entries are included, `.` and `..` are omitted.
- Expose `ls -al` information: file type/mode, link count, owner/group, exact byte size, modification time, symbolic-link targets, and block totals where supplied by the backend.
- Resolve owner/group names where possible while making numeric IDs available. Identify missing and synthetic metadata rather than inventing values or implying universal POSIX support.
- Inspect inode, device, allocated blocks, and timestamps where available. Offer chmod, chown, symbolic-link creation, and hard-link creation only where supported and authorized.

## Operations and search

- Multiple selection, copy, move, rename, confirmed permanent deletion, file/directory creation, checksums, opening, and sharing.
- Queue inspectable jobs with progress, cancellation, recorded failures, and exact reporting of completed/partial work.
- Resolve conflicts explicitly with replace, skip, or keep both. Never silently replace an existing file.
- Cross-backend moves must verify successful copying before deleting source items; the precise verification default remains in round 4.
- V1 does not require trash, pause/resume guarantees, or rollback of completed job items.
- Search recursively by filename with literal/glob/regex matching, metadata filters, optional text-content search, cancellation, streamed results, and complete location addresses. Do not follow links or recursively search archive contents by default; disclose remote-content download costs.

## Archives

- Browse and extract ZIP, 7z, TAR, TAR.GZ, and TAR.XZ.
- Create ZIP and TAR variants, read/write encrypted ZIP, and extract encrypted 7z.
- Explicitly account for temporary downloads needed for remote/seek-dependent archive access.
- RAR, multipart archives, direct modification of existing archives, and encrypted 7z creation are outside the agreed v1 scope.

## Editor

- Code/config editor with line numbers, syntax highlighting, literal/regex find and replace, go-to-line, undo/redo, encoding/newline controls, and explicit Save.
- Edit local, provider-backed, and remote files; preserve encoding/newlines, retain recovery drafts, detect external changes, and never silently overwrite newer external edits.
- Stage replacement and use atomic replacement where supported. Explicitly disclose backend limitations when saving cannot be atomic.
- Binary files are read-only. Very large files use a viewer rather than unrestricted editing; specific defaults remain in round 4.

## Terminal

- Interactive Android system shell with packaged tools and multiple sessions, plus SSH sessions for remote servers.
- Local sessions start in the active accessible filesystem directory when applicable. A remote URL or document URI is not a local working directory.
- Local processes use FileXplorer's actual app identity and permissions; SSH uses the authenticated server identity.
- A full Linux distribution and package manager are deferred.

## Remote trust and privacy

- SFTP password and passphrase-protected key authentication with verified host keys.
- SMB username/password/domain with signing and encryption where supported.
- HTTPS WebDAV credentials using normal TLS validation and explicitly trusted private CAs.
- Optional encrypted credential saving. No secrets in exported location addresses or logs.
- No telemetry or unrelated background networking. Additional authentication mechanisms have not been requested.

## Next stage

Finish the outstanding functional defaults, then hand this agreement to a designer to create multiple viewable UI examples. The user will make UI decisions before the final issue specification and implementation.
