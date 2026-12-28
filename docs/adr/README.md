# Architecture decisions

Each record states one decision that would be costly to reverse, and why it was made.
A superseded record is kept to show what changed.

| Number | Decision | Status |
|---|---|---|
| [0001](0001-support-unrooted-access-and-document-uris.md) | Support unrooted access and explicit document URIs | Accepted |
| [0002](0002-separate-file-jobs-from-terminal-sessions.md) | Separate inspectable file jobs from terminal sessions | Accepted |
| [0003](0003-synchronize-tab-location-across-shell-capabilities.md) | Synchronize a shared tab location across shell capabilities | Superseded by 0005 |
| [0004](0004-recover-jobs-from-validated-durable-checkpoints.md) | Recover jobs from validated durable checkpoints | Accepted; partly implemented |
| [0005](0005-require-genuine-live-shells.md) | Require genuine live shells and disable unavailable terminals | Accepted |
| [0006](0006-bind-output-to-chosen-directory-identity.md) | Bind output to the chosen directory identity | Accepted; partly superseded by 0018 |
| [0007](0007-package-foss-zsh-for-native-synchronization.md) | Package FOSS zsh for native synchronization | Accepted |
| [0008](0008-offer-explicit-observed-path-operations.md) | Offer explicit observed-path operations alongside strong defaults | Superseded by 0012 |
| [0009](0009-permit-explicit-sftp-path-resolution-risk.md) | Permit explicitly disclosed SFTP path resolution for regular-file IO | Superseded by 0012 |
| [0010](0010-use-an-explicit-ssh-helper-with-a-real-inner-pty.md) | Use an explicit SSH helper with a real inner PTY | Accepted; not implemented |
| [0011](0011-confirm-operation-scoped-webdav-parent-creation-time-risk.md) | Confirm operation-scoped WebDAV parent creation-time risk | Superseded by 0012 |
| [0012](0012-rebuild-the-application-layer.md) | Rebuild the application layer around direct backends | Accepted |
| [0013](0013-publish-siblings-without-overwriting.md) | Publish staged siblings without overwriting unapproved entries | Accepted |
| [0014](0014-incremental-job-journal.md) | Persist job changes in a framed, append-only journal | Accepted |
| [0017](0017-distribute-sora-editor-with-corresponding-source.md) | Distribute Sora Editor with corresponding source | Accepted |
| [0018](0018-bind-identity-where-available-and-recheck-the-chosen-address.md) | Bind identity where available and re-check the chosen address | Accepted |
| [0020](0020-private-thumbnail-cache-and-prompt-free-remote-thumbnails.md) | Keep thumbnails private, bounded and prompt-free | Accepted |
| [0024](0024-commit-the-release-version.md) | Commit the release version | Proposed |
| [0025](0025-let-a-cancelled-worker-roll-back.md) | Let a cancelled worker roll back before the job ends | Accepted |
| [0028](0028-note-items-and-paste-instead-of-choosing-a-destination.md) | Note items and paste them, instead of choosing a destination in a dialog | Accepted |
| [0029](0029-package-fish-atuin-and-a-small-linux.md) | Package fish, atuin and a small Linux for the local terminal | Proposed |
| [0030](0030-bound-archives-by-measured-memory.md) | Bound archives by measured memory | Proposed |

Numbers 0015, 0016 and 0019 were never used. No records are missing.
