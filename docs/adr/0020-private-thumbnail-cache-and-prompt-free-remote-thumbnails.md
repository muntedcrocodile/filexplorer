# Keep thumbnails private, bounded and prompt-free

Status: accepted.

Specified under Grid view, Thumbnails, Remote thumbnail sessions and Thumbnail caches in
the [v1 specification](../specifications/filexplorer-v1.md#implementation-decisions).

The grid view and list rows show content thumbnails for local,
document-provider and remote files. Thumbnails reveal file contents, can be
requested for thousands of entries, and for remote files cost bandwidth and
sessions that user jobs also need. This records how the thumbnail pipeline
stays private, bounded in memory and disk, and subordinate to user jobs.

## Cache

- **Key.** A thumbnail is keyed by its scope (the remote connection id, or
  local/document), the entry's location identity, size, modification time,
  version (WebDAV etag when known) and requested pixel size. Remote
  identities include the connection's endpoint fingerprint. A changed size,
  mtime, version or endpoint is a cache miss, never a stale hit.
- **Memory.** An LRU sized in bitmap bytes: min(maxMemory/8, 48 MiB).
- **Disk.** An LRU capped at 64 MiB (counted in 4 KiB blocks) under
  `cacheDir/thumbs/<sha256(scope)>/<sha256(key)>`. No names or paths appear on
  disk. Writes go to a temporary file, then rename. There is no fsync, so each
  file ends with a CRC-32 of its contents. Truncated or corrupt files, and
  files without a checksum (written by 0.2.1), are misses and are deleted, but
  only if they are still the file that was read. Entries with neither mtime nor
  version are memory-only. At most 32 thumbnails wait to be written, because
  each keeps its bitmap in memory; during fast scrolling the others are not
  stored and are made again when needed.
- **Privacy.** The cache is app-private cache storage: `allowBackup=false`
  stays, and the FileProvider exposes only `cache/staged/`, never
  `cache/thumbs/`. Clear cache in View wipes it. A connection's thumbnails,
  thumbnail sessions and remembered refusals are wiped when the connection is
  deleted or its endpoint fingerprint changes.

## Decoding

Except for APK icons (below), every decode targets the requested tile or row
size, with a decoded pixel budget of 8·px² (long, thin images shrink their
short edge rather than allocate more), whatever sizes a file's headers or
container metadata claim. Output is software RGB_565 for opaque images and ARGB with
alpha for icons. Hardware bitmaps are not used: the disk cache must encode
the bitmap, and a hardware bitmap would need a software copy first, so it
saves nothing. Local and document sources open only regular files
(`O_NONBLOCK|O_NOFOLLOW`, then `fstat` S_ISREG) and decode from that
descriptor. Reads are bounded (text head 4 KiB, provider streams 4 MiB with
a 10 s deadline, embedded art 16 MiB). Document-provider loads have their own limiter, so a
stalled provider cannot hold up local thumbnails.

The framework decodes an APK icon's bitmaps at their stored size, not the
tile's, so they are checked before the icon is loaded. All bitmaps of one icon
together may hold 8·px² pixels or 3 × 432² (559,872, about 2.2 MB: the three
layers of an xxxhdpi adaptive icon), whichever is larger. An icon over that
gets no preview. Neither does one that could allocate more than its headers
say: bitmaps must be PNG without a gain map, WebP or GIF (JPEG, HEIF and AVIF
can carry a gain map, a second image), and an adaptive icon is accepted only
as the root of the icon's own file. Vector drawables are outside the pixel
budget: each may cache a bitmap of its bounds, up to 2048 × 2048 (16 MiB), and
a hostile icon can enlarge those bounds. An icon may therefore hold at most 4
vectors, so they add up to 64 MiB at worst. Elements that name a drawable class
are refused, because they could hide a vector from that count. So are XML
files whose elements are nested more than 50 deep, because the framework handles
each level in a call of its own.

## Remote thumbnails

- **Scope.** Images, video and PDF only. Files over 25 MB, or of unknown size,
  are skipped. Every fetch is hard-capped at 25 MiB even when the server
  under-reports. Known gap: SFTP read-ahead already in flight when a
  whole-file read stops is not taken back, so a file reported at about 24 to
  25 MiB that is really larger can send up to about 1.1 MiB past the cap;
  WebDAV over HTTP/2 can overshoot by up to 16 MiB (OkHttp's stream window)
  for each stream closed early (not measured). Those bytes are discarded. Every fetch has an overall deadline covering connect,
  sign-in, open and reads; on expiry the connection is aborted, so a slow
  server cannot hold the fetch slots. A platform decoder stuck on hostile
  content is not covered and holds its slot until it returns. Images first try the EXIF embedded JPEG from a bounded head
  read and use it only when its short edge reaches the requested size. Video
  frames use ranged reads. A PDF is copied to a private temporary file, which
  is deleted after rendering. Remote bytes are never kept beyond the
  generated thumbnail.
- **Concurrency.** At most 2 fetches run app-wide, newest visible first. A
  fetch is cancelled when its tile leaves the screen or the folder changes.
  Sign-ins run outside these 2 fetch slots (their own cap is below), so a
  stalled sign-in on one connection does not block fetches on another.
- **Jobs first.** While any QUEUED or RUNNING user job is bound to a
  connection (`JobSnapshot.remoteBindings`), no thumbnail fetch starts on it.
  In-flight fetches on it are cancelled and re-queued when the job ends.
  PAUSED and WAITING jobs do not hold thumbnails back.
- **Separate, prompt-free sessions.** Thumbnails do not borrow browsing or job
  sessions. The shared pool cannot lend only idle sessions, and a separate
  pool guarantees a thumbnail never holds a session a job waits for. The
  thumbnail pool signs in only with secrets already held for that exact
  connection identity. It makes one attempt and never retries a rejected
  secret, never accepts a host key the user has not pinned, never changes
  saved secrets, and never raises a credential, host-key or consent prompt.
  A location whose fingerprint is missing or stale gets an icon before any
  network I/O. After a refusal (any failure once sign-in has started,
  including servers that disconnect or report a locked or expired account),
  thumbnails make no further login attempt for that connection until its
  stored credentials or endpoint fingerprint change (as captured when that
  sign-in started). There is no timer and Refresh does not retry. At most one
  thumbnail sign-in per connection is in flight at a time, and at most 2
  app-wide. A sign-in of its own that has sent the secret finishes even if its
  tile is cancelled, so its outcome is recorded. A WebDAV server with an anonymous
  base folder first asks for the password on a deeper path, so until it has
  accepted the password each sign-in also looks up the tile's own path. If the
  server closed the idle session before that lookup, and no password went out,
  the sign-in reconnects once.
  Refusals are kept in memory, so a
  new app process may make one new attempt per connection. One SSH sign-in
  can cost the server two failed logins (password and keyboard-interactive). A
  sign-in that fails before any secret goes out, for example on an untrusted
  certificate or a changed host key, is not a refusal. It is stopped
  after 20 s unless a secret is then waiting for its answer. This includes WebDAV,
  which sends its password only when asked, and its path lookup. When no session
  can be opened, or the server cannot be reached or stops answering during the
  sign-in or its path lookup, that connection's thumbnails fail without
  connecting for 30 s, or until Refresh or a credential or settings change.
  Silence on a session that was already idle is the exception: the next tile opens
  a new one. A tile that failed stays failed until Refresh; only tiles not yet
  asked for load by themselves after the 30 s. An answer about one path affects
  only that tile, unless the password went out with that request (see the accepted
  limits below). A stalled download also fails only its own tile.
  A wait for one of the 2 sign-in slots is bounded at 60 s. The disk cache is reconciled against the
  saved connections at start, so a wipe missed by a crash still happens.
  Thumbnail sessions close after 60 s idle. The cost is one extra login per
  browsed connection.
- **Accepted limits of refusals.** The thumbnail code cannot always tell a wrong
  password from a right one, and then prefers a false refusal to sending a wrong
  password again:
  - A 403 on the first path that asks for the password counts as a refusal, even
    if the password is right and only that path is forbidden.
  - A tile's own fetch may carry the password: when the server asks for it only
    on downloads, or when the session was lost and the fetch signs in again. If
    that tile is cancelled, or a job takes over, before the server answers, that
    counts as a refusal too. So does a connection lost before the answer: the
    fetch does not connect again and send the password a second time.

  After a false refusal that connection shows type icons, while browsing keeps
  working. Saving the connection again (the same password is enough) or
  restarting the app brings thumbnails back.

  The opposite case is a server that asks for a password and answers a wrong one
  with 404 or 410. It gets that password once per tile. Such an answer normally
  means the file is gone, and refusing after a few of them would block thumbnails
  whenever a folder was moved on the server. No server is known to do this.

  A password that stops working while its WebDAV session is open is another. A
  401 refuses it, as usual. Any other answer, such as 403, 429 or 503, affects only
  its own tile, because the server accepted this password before and the answer
  then normally concerns the file or the server's load. Each tile sends the
  password again until that session ends. If the server drops the connection
  instead, that tile connects again and can send the password a second time
  before it is refused.

## Consequences

Thumbnails cannot leak through backups, sharing or a changed endpoint, and
cannot starve user jobs. A user who has not saved credentials, or has not
pinned an SFTP host key, sees type icons rather than remote thumbnails.
Grid tiles fetch most remote photos whole (up to 25 MB), because typical EXIF
thumbnails are smaller than a tile.
