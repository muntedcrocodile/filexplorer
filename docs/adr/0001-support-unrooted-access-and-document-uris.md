# Support unrooted access and explicit document URIs

Status: accepted.

FileXplorer targets official unrooted GrapheneOS, requests all-files access for shared storage, and honors Storage Scopes and platform access restrictions. Root and Shizuku support are deferred. The user chose to support document providers even when they have no filesystem path, so those locations must expose clearly labeled document URIs rather than fabricated paths. Together with SFTP, SMB 3, and HTTPS WebDAV support, this means filesystem paths and POSIX metadata cannot be assumed for every supported location; detailed listings must expose unavailable or synthesized metadata honestly.
