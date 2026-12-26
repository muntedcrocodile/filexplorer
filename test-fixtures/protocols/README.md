# Controlled protocol fixtures

This directory supplies real, disposable remote services for testing FileXplorer.
It does not implement a remote backend, application recovery journal, or Android
terminal. Read the repository specification and development notes before using
these fixtures as acceptance evidence. Everything this setup changes is confined
to this directory's ignored `.state/`, a local Docker image/build cache, and its
own containers/network. It never uses a host SSH account, SSH agent, personal
keys, system service, phone, or global trust store.

## Requirements and bounded startup

Use Bash on a Linux Docker host as a normal user with non-root UID/GID, Docker
Engine **28+**, and Docker Compose v2 or newer. Host checks also require OpenSSH
client (`ssh`, `sftp`, `ssh-keygen`), OpenSSL, curl, GNU coreutils (`timeout`,
`stat`, `sha256sum`) and ordinary Unix utilities. Docker 28+ is required because
older Docker versions have a documented localhost publication isolation caveat.
No Python scripts or host dependency installs are needed. Samba pulls in its own
distribution Python runtime; this setup never invokes Python or pip.

```bash
cd test-fixtures/protocols
./fixture.sh doctor
./fixture.sh init           # one image build, then generate data/credentials/trust
./fixture.sh up             # start services; status alone is not authentication proof
./fixture.sh smoke          # actual protocol/auth/TLS/shell checks
./fixture.sh recovery-smoke # real SFTP + HTTPS interruption and validated-offset resume
./fixture.sh status
./fixture.sh endpoints      # endpoints, PUBLIC fingerprints, credential FILE PATHS
./fixture.sh stop           # remove containers/network, keep state and local image
./fixture.sh up             # restart with the same identities, data and credentials
./fixture.sh cleanup        # remove containers/network AND all .state contents
```

`cleanup` invalidates all prior host-key/CA trust. `init` generates fresh material;
it never silently overwrites an existing initialized environment. If generation
fails partway, use `cleanup` before retrying. State made before the Go servers
were added has no keys for them, so commands ask for `cleanup` and `init`. `build` rebuilds source changes;
`up` deliberately uses `--no-build` and does not silently fetch a new image.
After editing scripts/config, run `build`, `stop`, then `up`.
When reusing state copied from another machine, commands restore `.state` and secret-directory
modes to 0700; OpenSSH also requires secret directories not be group-writable.
Preserve private-file modes and ownership when copying it.

Builds are bounded to ten minutes, APT network requests have a 30-second timeout
and zero retries, and smoke operations have per-request timeouts. Missing tools,
an unavailable Docker daemon, or a failed image pull/build stop the command; no
install/retry loop is performed. The initial build needs Docker Hub and Debian
Snapshot access. A cached image needs neither for subsequent runs.

A project name derived from the absolute checkout path prevents one checkout's
`stop` from removing another's containers. Fixed ports intentionally fail on a
collision. Do not stop unrelated services. The internal bridge uses explicit
`10.254.246.0/28` so that it still starts when Docker's default address pools are
used up. If that subnet overlaps another network, choose an unused private
subnet, and retain the same environment for **all** commands, for example:

```bash
export FIXTURE_SUBNET=10.254.247.0/28
```

The published loopback ports can be moved the same way with `FIXTURE_PORT_SSH`,
`FIXTURE_PORT_SFTP`, `FIXTURE_PORT_SFTPGO`, `FIXTURE_PORT_RCLONE`, `FIXTURE_PORT_SMB`
and `FIXTURE_PORT_WEBDAV`, for example when another checkout is using them. Set them
for **all** commands: `up`, `endpoints` and `smoke` read them. The generated
`known_hosts` names the default ports, and `recovery-smoke` works only with the
defaults.

The subnet only configures this project's bridge; it changes no daemon pools or VPN
configuration. Docker installs the usual rules for this project's bridge/ports;
the scripts edit no host firewall policy. Setup has no network;
runtime services share a private bridge. All six host port publications
explicitly bind **127.0.0.1**. No HTTP listener or NetBIOS ports are published.
The daemons listen inside their isolated containers; Docker maps only the stated
loopback host sockets. Other containers on the fixture network can reach them.
The bridge permits outbound connections. Docker's `internal: true` was tested
but suppressed the host port mappings on the tested Engine, so it is deliberately not
used here; no host forwarding or public listener is added as a workaround.
Host-network mode is used only for the short-lived Linux SMB **client** smoke
check, which creates no listener.

## Pins and provenance

The Dockerfile uses the official Debian `12.9-slim` image with multi-architecture
manifest digest
`sha256:12c396bd585df7ec21d5679bb6a83d4878bc4415ce926c9e5ea6426d23c60bdc`.
The two Go SFTP servers are copied from their official images, also pinned by
multi-architecture digest: SFTPGo `v2.6.6-distroless-slim` at
`sha256:a4812161a2a9c3335cc5c7a181156048820bfe92b9d436628aa82cf0632b17b9` and
rclone `1.71.2` at
`sha256:3103526c506266a9ecdf064efe99bf3677d92ef6407af124d8c56b4f49cbaa51`.
Both Debian repositories are fixed at **20250224T000000Z**. This pins the package
set, including transitive dependencies, rather than resolving against a moving
mirror. APT still verifies repository signatures/package hashes; only historical
Release expiry is disabled. The generated `.state/results/packages.txt` records
the installed versions. Host UID/GID are build arguments for container file
ownership; rebuilding for another UID/GID produces another local image tag.
These deliberately fixed historical packages are isolated test infrastructure,
not a production service deployment or a promise of current security patches.

Primary references used to choose the configuration and test boundaries:

- [Docker official Debian image](https://hub.docker.com/_/debian) and
  [Debian Snapshot usage](https://snapshot.debian.org/).
- [Docker localhost port publishing and pre-28 caveat](https://docs.docker.com/engine/network/port-publishing/)
  and [Compose networks](https://docs.docker.com/reference/compose-file/networks/).
- [OpenSSH sshd configuration](https://man.openbsd.org/sshd_config): `PermitTTY`,
  `ForceCommand internal-sftp`, subsystem start directory and host/authorized keys.
  [ssh](https://man.openbsd.org/ssh) distinguishes shell/exec/PTY requests;
  [sftp](https://man.openbsd.org/sftp) documents `reget` and its changed-prefix risk.
- [Samba smb.conf](https://www.samba.org/samba/docs/current/man-html/smb.conf.5.html)
  and [smbclient](https://www.samba.org/samba/docs/current/man-html/smbclient.1.html):
  SMB3 protocol bounds, required signing/encryption and durable-handle settings.
- [Apache mod_dav](https://httpd.apache.org/docs/2.4/mod/mod_dav.html) and
  [mod_ssl](https://httpd.apache.org/docs/2.4/mod/mod_ssl.html): authenticated filesystem
  DAV, writable lock database, certificate/key and TLS configuration.
- [OpenSSL req](https://docs.openssl.org/3.0/man1/openssl-req/): local certificate
  generation and explicit X.509 extensions.

## Accounts, endpoints and trust

The generated `fixture` account exists **inside containers only**. Its random
password is `.state/secrets/password`, shared across the test protocols for
convenience. Retrieve it locally for a manual profile; never paste it into issue
reports or diagnostics. `endpoints` prints paths rather than password contents.
Use only these generated credentials; clients explicitly ignore personal SSH
configuration/agents. Host listeners are IPv4 loopback; use `127.0.0.1` for SSH
and SMB. HTTPS accepts either `localhost` or `127.0.0.1`.

- **SFTP + interactive SSH:** host `127.0.0.1`, port `22222`, user `fixture`,
  initial SFTP directory and shell home `/data`. A genuine shell and PTY are
  available. Verify the mapping rather than assuming every SFTP server has it.
- **Exec with PTY denied:** same endpoint, user `nopty`, same password. An SSH
  command succeeds, while an explicit PTY request is denied. This user has no
  fixture key access; use password authentication. Its shell home differs, so
  this is not a location mapping profile.
- **SFTP only:** host `127.0.0.1`, port `22223`, user `fixture`, initial `/data`.
  Forced `internal-sftp` and denied PTY. Successful SFTP authentication must not
  enable the app's Terminal action; command-shell access also fails.
- **SFTPGo:** host `127.0.0.1`, port `22224`, user `fixture`, client key only,
  files at `/`. Its RENAME replaces an existing file, and it offers no hard links.
- **rclone `serve sftp`:** host `127.0.0.1`, port `22225`, user `fixture`, client
  key only, files at `/`. Its RENAME and its exclusive OPEN replace an existing
  file. It advertises hard links that it cannot make, and hides files made in
  `.state/data/rclone` from clients until its directory cache expires. The app
  must refuse to write files here.
- **SMB3:** host `127.0.0.1`, port `24445`, share `files`, user `fixture`,
  workgroup/domain `FIXTURE`. SMB 3.0–3.1.1, authenticated access, signing and
  encryption are required. No guest/SMB1/SMB2 fallback. The app must support a
  custom test port. Share-relative paths start at `/`; Terminal is unavailable.
- **HTTPS WebDAV:** `https://localhost:24443/`, user `fixture`, Basic auth over
  verified TLS 1.2/1.3. Trust **only** `.state/trust/ca.crt` for this profile.
  Certificate SANs are `localhost`, `127.0.0.1`, emulator alias `10.0.2.2`, and
  internal Docker DNS `webdav`.
  Without that CA the connection must fail; a wrong hostname must still fail
  after CA trust. Terminal is unavailable.

The 0700 `.state` directory is excluded from both Git and the Docker build
context. Private CA key, server keys, SSH host keys, client keys, passwords,
htpasswd database, logs, and mutable data are never source artifacts. The CA
private key is not mounted into any server. Each server mounts only its own
secrets and data. Public artifacts are `.state/trust/ca.crt`, `server.crt`,
the four `*-host.pub` keys and `known_hosts`. Compare the SHA-256
fingerprints printed by `endpoints` before adding a profile. SSH trust comes
from the generated host public keys, not unauthenticated `ssh-keyscan` output.

For key authentication, the generated `.state/secrets/client_key_encrypted` is
an Ed25519 private key protected by `.state/secrets/key-passphrase`. The separate
unprotected `client_key` is for automation. Both are fixture-only keys. Do not
import either into a personal SSH agent. `cleanup` removes them both.

Example host clients (run here after `up`; no passwords in command arguments):

```bash
sftp -F /dev/null -P 22222 -i .state/secrets/client_key \
  -o IdentityAgent=none -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes \
  -o UserKnownHostsFile="$PWD/.state/trust/known_hosts" \
  -o GlobalKnownHostsFile=/dev/null fixture@127.0.0.1
ssh -F /dev/null -tt -p 22222 -i .state/secrets/client_key \
  -o IdentityAgent=none -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes \
  -o UserKnownHostsFile="$PWD/.state/trust/known_hosts" \
  -o GlobalKnownHostsFile=/dev/null fixture@127.0.0.1
curl --noproxy '*' --cacert .state/trust/ca.crt \
  --config .state/secrets/curl.conf -X PROPFIND -H 'Depth: 1' https://localhost:24443/
```

Later app testing needs a path to the host loopback endpoints. A client on this
host can connect directly. A standard Android emulator on this host can route
through its [host-loopback alias `10.0.2.2`](https://developer.android.com/studio/run/emulator-networking-address);
use the same ports and `https://10.0.2.2:24443/` with the generated CA trusted
for that profile. The generated certificate includes that exact IP SAN;
never disable hostname validation. The emulator route has not been tested.
A physical phone cannot reach this host's `127.0.0.1`
directly. Testing from a phone needs a separate route, which these scripts do not
set up; see the
[device testing procedure](../../docs/device-testing/procedure.md#remote-fixture-route).
They use no ADB or port forwarding and change no network
policy. Treat the host and emulator address/port as a profile
setting, never as the operation's identity or credential evidence.

## Deterministic data and controlled changes

Every protocol has a separate copy under `.state/data/{ssh,sftp-only,smb,webdav}`.
Baseline bytes and modification times (`2025-01-01T00:00:00Z`) are deterministic;
keys, passwords, certificates, filesystem inodes and protocol IDs are generated.
Baseline file SHA-256 manifests are `.state/results/baseline-*.sha256`.

The tree contains `hello.txt`, `.hidden`, an empty directory, the UTF-8 file
`space dir/café 雪 🦎.txt`, `conflicts/source.txt` and an already-existing
`conflicts/destination.txt` with different bytes, `changes/object.txt`, and a
16 MiB non-sparse `transfers/payload.bin` with deterministic prefix/tail markers.
SFTP can expose `link-file`, `broken-link` and the directory loop `cycle -> .`.
SMB deliberately disables symlink following; DAV disables symlink traversal and
does not offer a POSIX link-creation/metadata contract. Do not treat a refused
link traversal as a missing ordinary file or recurse into `cycle`.

`Shared files/` holds a few neutral everyday files for screenshots, plus a folder
whose name has spaces and quotes. Take remote screenshots inside `Shared files/`;
the other names at the root are test cases.

```bash
./fixture.sh scenario mutate ssh       # in-place source bytes/size/mtime change
./fixture.sh scenario replace ssh      # atomic same-name replacement, new inode
./fixture.sh scenario sparse           # all services: optional 4 GiB + 17 bytes
./fixture.sh scenario large-directory sftp-only # 10,000 deterministic entries
./fixture.sh scenario reset            # all services: destructively restore baseline
```

Omit the service to apply to all four. Mutation changes `changes/object.txt` and
the payload's first bytes, invalidating saved source evidence/partial hashes.
Replacement changes the pathname's object identity, size, content and mtime.
Commands print only fixture inode/size/mtime and SHA-256 evidence. `reset`
removes all client-created files in those fixture trees, including sparse/large
directory additions; it preserves mount directories, credentials and trust.
Avoid running it during a transfer except as an intentional change scenario.
Sparse creation is optional and fails visibly on an unsupported filesystem;
reading/copying it can still transfer over 4 GiB. Inspect allocated blocks as
well as logical length; the server's sparse allocation is not a client promise.

## Recovery and conflict exercises

`recovery-smoke` starts real rate-limited SFTP and HTTPS downloads, stops the
respective service after an actual partial file exists, checks the failure and
partial prefix, restarts the same service, resumes with SFTP `reget` or HTTP
range, and compares the full destination bytes. It then externally mutates the
DAV object, checks a captured ETag yields HTTP 412, and verifies that the old
payload prefix no longer matches. It resets DAV afterward. It retains bounded
evidence under `.state/results/recovery/` and attempts to restore both services
on failure. Run after `smoke` on baseline data, with no other fixture clients.
The rate-limited HTTPS client accepts an incomplete-transfer/receive error or
its bounded 15-second timeout after server shutdown; buffered localhost bytes
can postpone EOF. It records the actual exit code and partial byte count.

For app acceptance, drive the actual job engine against these endpoints:

1. Queue the 16 MiB payload (or optional large file); rate-limit the client if
   necessary. `disconnect <service>` stops the server, terminating live sessions.
   Observe a retained failed/disconnected item, then `reconnect <service>` and
   resume. Compare actual destination bytes/SHA-256 and source evidence, rather
   than only progress counters. `stop`/`up` removes/recreates containers while
   retaining the same data/trust; no server process survives it.
2. Pause after a partial copy or read-back verification, then `scenario mutate`
   or `replace` for the source service. The changed source must be retained;
   an old checkpoint cannot authorize resume or source deletion. For HTTPS,
   capture ETag/Last-Modified before the change and issue `If-Match` afterward.
   For SFTP/SMB, re-stat and compare bytes/object evidence supported by the client;
   pathname or size/mtime alone is not proof of unchanged content.
3. Copy `conflicts/source.txt` to `conflicts/destination.txt`. Run separate
   replace/skip/keep-both decisions and inspect the actual resulting names/bytes.
   Interrupt before and after publication and source deletion. Restart the app
   with its real persisted journal; inspect receipts and reconcile ambiguity.
   These scripts do not simulate or assert the application's journal phases.
4. For SMB durable-handle acceptance, use an SMB3 client that actually requests
   a durable handle, retain the open handle, and interrupt/reconnect the client
   transport within the negotiated timeout while **keeping smbd alive**. Verify
   the actual granted context/reconnect response and open-file reads/writes.
   `disconnect smb` and `stop` kill smbd and are reconnect/restart failure tests,
   not proof of durable handle recovery. The fixtures enable server durable
   handles, disable conflicting kernel locking/oplocks, and persist file data;
   smbclient's one-shot checks do not prove durable/persistent handles.
5. Attempt offset-upload resume on DAV only after discovering real support.
   Apache's download ranges do not imply resumable PUT. A backend with no upload
   offset support must restart the unfinished item and retain completed items.

`smoke` tests real SFTP password/key/encrypted-key auth and CRUD, strict host-key
mismatch, password denial, an interactive shell with real PTY and persistent
variable/cwd, exec-only/PTY-denied and forced-SFTP cases, encrypted SMB3 CRUD and
bad-auth/SMB2 rejection, and DAV TLS/hostname failures, 401/207/206, Unicode,
MKCOL/PUT/COPY/MOVE/DELETE and stale If-Match 412. It checks the host-published
SFTP/HTTPS endpoints too, plus SMB on Linux via a short-lived host-network client.
Logs/package inventory are in `.state/results`; `logs [service]` shows bounded
server logs. Avoid adding request authorization headers or secrets to logs.

`smoke` and `recovery-smoke` have passed on Linux x86_64 with Docker Engine 29.6.0
and Compose v5.1.4. In the same run an SFTP listing returned all 10,000 entries of
the large directory, and an authenticated HTTPS range request read past 4 GiB in a
sparse file. No complete transfer over 4 GiB was attempted. SMB durable-handle
reconnect was not tested.

Native terminal control characters, resize, echo-disabled input, mapping handshakes,
app UI/recovery, SMB durable reconnect and GrapheneOS remain separate acceptance
work. An SSH PTY/shell smoke pass is not a full terminal emulator validation.
