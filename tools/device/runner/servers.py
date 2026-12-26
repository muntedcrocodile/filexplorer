# SPDX-License-Identifier: AGPL-3.0-or-later
"""The test servers, read without the app: over ssh, through the OpenSSH server's read-only view of them all."""
import base64
import hashlib
import subprocess
import time
from dataclasses import dataclass
from pathlib import Path

from checks import Unclear, parse_tree, quote, tree_command


@dataclass(frozen=True)
class Server:
    key: str              # folder below /check
    kind: str             # the app's name of the connection type
    port: int
    folder: str           # start folder of the connection
    display: str          # what the app shows before the path
    sign_in: str = "password"

    @property
    def address(self):
        return f"{self.display}{self.folder}"


def servers(ports):
    ssh, sftp, smb, webdav, sftpgo, rclone = (ports[name] for name in ("SSH", "SFTP", "SMB", "WEBDAV", "SFTPGO", "RCLONE"))
    return {
        "sftp": Server("ssh", "SFTP (SSH)", ssh, "/data/phone-test", f"sftp://fixture@127.0.0.1:{ssh}"),
        "sftp-only": Server("sftp-only", "SFTP (SSH)", sftp, "/data/phone-test", f"sftp://fixture@127.0.0.1:{sftp}"),
        "smb": Server("smb", "SMB (Windows file share)", smb, "/phone-test", f"smb://fixture@127.0.0.1:{smb}/files"),
        "webdav": Server("webdav", "WebDAV (HTTPS)", webdav, "/phone-test", f"https://127.0.0.1:{webdav}"),
        "sftpgo": Server("sftpgo", "SFTP (SSH)", sftpgo, "/phone-test", f"sftp://fixture@127.0.0.1:{sftpgo}", "key"),
        "rclone": Server("rclone", "SFTP (SSH)", rclone, "/phone-test", f"sftp://fixture@127.0.0.1:{rclone}", "key"),
    }


class Checker:
    def __init__(self, bundle, port, via=None):
        self.bundle, self.port, self.via = Path(bundle), port, via or port

    def ssh(self, command, timeout=120, check=True, stdin=None, again=False):
        """Run a command on the SFTP server. With [again] it only reads, so it may be repeated when the network was away."""
        options = ["IdentityAgent=none", "IdentitiesOnly=yes", "StrictHostKeyChecking=yes", "BatchMode=yes",
                   f"UserKnownHostsFile={self.bundle / 'known_hosts'}", "GlobalKnownHostsFile=/dev/null",
                   f"HostKeyAlias=[127.0.0.1]:{self.port}", "ConnectTimeout=20"]
        line = ["ssh", "-F", "/dev/null", "-p", str(self.via), "-i", str(self.bundle / "client_key")]
        for option in options:
            line += ["-o", option]
        for attempt in range(3):
            try:
                done = subprocess.run([*line, "fixture@127.0.0.1", command], input=stdin or b"",
                                      capture_output=True, timeout=timeout)
            except subprocess.TimeoutExpired:
                raise Unclear(f"the server did not answer in {timeout} s") from None
            if done.returncode != 255 or attempt == 2 or not again:
                break
            time.sleep(15)        # the network between the machines was away
        if done.returncode == 255 or (check and done.returncode):
            raise Unclear(f"ssh ended with {done.returncode}: {done.stderr.decode('utf-8', 'replace').strip()[-300:]}")
        return done.stdout.decode("utf-8", "replace")

    def tree(self, server, path="", timeout=300):
        """What server [server] holds below its phone-test folder, or below [path] in it."""
        return parse_tree(self.ssh(tree_command(f"/check/{server.key}/phone-test/{path}".rstrip("/")), timeout, check=False, again=True))

    def exists(self, server, path):
        answer = self.ssh(f"if [ -e {quote(f'/check/{server.key}/phone-test/{path}')} ]; then echo yes; else echo no; fi", again=True).strip()
        if answer not in ("yes", "no"):
            raise Unclear("cannot tell whether a file exists on the server")
        return answer == "yes"

    def size(self, server, path):
        return int(self.ssh(f"stat -c %s {quote(f'/check/{server.key}/phone-test/{path}')}", again=True))

    def hash(self, server, path):
        return self.ssh(f"sha256sum {quote(f'/check/{server.key}/phone-test/{path}')}", 300, again=True).split()[0]

    def fingerprints(self, port):
        """The SHA-256 fingerprints that known_hosts has for [port]."""
        found = set()
        for line in (self.bundle / "known_hosts").read_text().splitlines():
            parts = line.split()
            if len(parts) >= 3 and f"[127.0.0.1]:{port}" in parts[0].split(","):
                digest = hashlib.sha256(base64.b64decode(parts[2])).digest()
                found.add("SHA256:" + base64.b64encode(digest).decode().rstrip("="))
        if not found:
            raise Unclear(f"known_hosts has no key for port {port}")
        return found
